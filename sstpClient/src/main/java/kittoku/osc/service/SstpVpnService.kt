package kittoku.osc.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Network
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.TileService
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.documentfile.provider.DocumentFile
import androidx.preference.PreferenceManager
import kittoku.osc.R
import vn.unlimit.routing.IpCidr
import kittoku.osc.SharedBridge
import kittoku.osc.control.Controller
import kittoku.osc.control.LogWriter
import kittoku.osc.control.isCurrentSstpNetworkEvent
import kittoku.osc.control.shouldRecoverSstpAfterNetworkChange
import kittoku.osc.preference.OscPrefKey
import kittoku.osc.preference.accessor.getBooleanPrefValue
import kittoku.osc.preference.accessor.getIntPrefValue
import kittoku.osc.preference.accessor.getStringPrefValue
import kittoku.osc.preference.accessor.getURIPrefValue
import kittoku.osc.preference.accessor.resetReconnectionLife
import kittoku.osc.preference.accessor.setBooleanPrefValue
import kittoku.osc.preference.accessor.setIntPrefValue
import kittoku.osc.preference.accessor.setStringPrefValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale


/** Public contract for every caller that starts or stops the SSTP service. */
const val ACTION_VPN_CONNECT = "kittoku.osc.connect"
const val ACTION_VPN_DISCONNECT = "kittoku.osc.disconnect"

internal const val NOTIFICATION_ERROR_CHANNEL = "ERROR"
internal const val NOTIFICATION_CRITICAL_CHANNEL = "CRITICAL"
internal const val NOTIFICATION_RECONNECT_CHANNEL = "RECONNECT"
internal const val NOTIFICATION_DISCONNECT_CHANNEL = "DISCONNECT"
internal const val NOTIFICATION_CERTIFICATE_CHANNEL = "CERTIFICATE"

internal const val NOTIFICATION_ERROR_ID = 1
internal const val NOTIFICATION_CRITICAL_ID = 5
internal const val NOTIFICATION_RECONNECT_ID = 2
internal const val NOTIFICATION_DISCONNECT_ID = 3
internal const val NOTIFICATION_CERTIFICATE_ID = 4


class SstpVpnService : VpnService() {
    interface TrafficListener {
        fun onSstpTrafficUpdated(snapshot: SstpTrafficSnapshot)
    }

    internal fun getSplitRoutingBypassCidrs(): List<String> = splitRoutingBypassCidrs

    private lateinit var prefs: SharedPreferences
    private lateinit var listener: SharedPreferences.OnSharedPreferenceChangeListener
    private lateinit var notificationManager: NotificationManagerCompat
    internal lateinit var scope: CoroutineScope

    internal var logWriter: LogWriter? = null
    private var controller: Controller?  = null

    /** Short-lived socket dial target for the current SSTP attempt; TLS always uses HOME_HOSTNAME. */
    @Volatile
    internal var bootstrapResolvedIp: String = ""

    /** Physical network used for both bootstrap resolution and the SSTP transport socket. */
    @Volatile
    internal var bootstrapNetwork: Network? = null

    @Volatile
    internal var bootstrapProxyResolvedIp: String = ""
    private var mWasConnected = false
    private var currentConnectedIp = ""
    private var totalInBytes = 0L
    private var totalOutBytes = 0L
    private var lastPublishedInBytes = 0L
    private var lastPublishedOutBytes = 0L
    private var lastPublishedAtMs = 0L

    private var jobReconnect: Job? = null
    private var bootstrapJob: Job? = null
    private val networkRecoveryPending = java.util.concurrent.atomic.AtomicBoolean(false)
    private var networkCallbackRegistered = false

    /**
     * Each registration is permanently bound to the session generation that
     * created it. Android may deliver already-queued callbacks after unregister;
     * those callbacks must never be relabelled as belonging to a newer session.
     */
    @Volatile
    private var underlyingNetworkCallback: ConnectivityManager.NetworkCallback? = null

    companion object {
        private const val STATS_INTERVAL_MS = 1000L
        private const val TRAFFIC_PREFS_SUFFIX = "_vpnm_non_openvpn_traffic"
        const val PREF_LAST_CONNECTION_ERROR = "vpnm.sstp.last_connection_error"
        const val PREF_LAST_CONNECTION_FAILURE_GENERATION = "vpnm.sstp.last_connection_error_generation"
        const val PREF_SESSION_GENERATION = "vpnm.sstp.session_generation"
        private const val DOWNLOADED_DATA_KEY = "downloaded_data"
        private const val UPLOADED_DATA_KEY = "uploaded_data"

        @Volatile
        private var splitRoutingBypassCidrs: List<String> = emptyList()

        /** Replace the immutable CIDR snapshot used by the next SSTP tunnel setup. */
        @JvmStatic
        fun setSplitRoutingBypassCidrs(cidrs: Collection<String>?) {
            val parsed = cidrs.orEmpty().mapNotNull { IpCidr.parse(it)?.toString() }.distinct()
            splitRoutingBypassCidrs = if (parsed.size <= 4096) parsed else emptyList()
        }

        var notificationTargetActivity: Class<*>? = null
        var currentTrafficSnapshot: SstpTrafficSnapshot = SstpTrafficSnapshot.EMPTY
            private set
        var lastTrafficSnapshot: SstpTrafficSnapshot = SstpTrafficSnapshot.EMPTY
            private set
        var mDisplaySpeed: Boolean = true
        var mShowDisconnectNotifications: Boolean = false

        fun cancelOptionalNotifications(context: Context) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(NOTIFICATION_CRITICAL_ID)
            manager.cancel(NOTIFICATION_ERROR_ID)
            manager.cancel(NOTIFICATION_RECONNECT_ID)
            manager.cancel(NOTIFICATION_DISCONNECT_ID)
        }

        private val trafficListeners = mutableListOf<TrafficListener>()
        private val mainHandler = Handler(Looper.getMainLooper())

        fun addTrafficListener(listener: TrafficListener) {
            if (!trafficListeners.contains(listener)) {
                trafficListeners.add(listener)
                listener.onSstpTrafficUpdated(currentTrafficSnapshot)
            }
        }

        fun removeTrafficListener(listener: TrafficListener) {
            trafficListeners.remove(listener)
        }

        /**
         * Zeroes the persisted lifetime totals. Called by the Status screen's
         * "clear statistics" action: these counters are written by this service
         * independently of de.blinkt.openvpn's TotalTraffic, so the app has to
         * clear them explicitly or they get re-read and re-displayed after the
         * clear.
         *
         * Takes a [Context] rather than reading the running service, because the
         * service instance is not guaranteed to exist while the user is on the
         * Status screen.
         */
        /** Returns persisted lifetime traffic as (downloaded, uploaded) bytes. */
        fun getPersistedTraffic(context: Context): Pair<Long, Long> {
            val prefs = context.applicationContext.getSharedPreferences(
                context.packageName + TRAFFIC_PREFS_SUFFIX,
                Context.MODE_PRIVATE
            )
            return prefs.getLong(DOWNLOADED_DATA_KEY, 0L).coerceAtLeast(0L) to
                prefs.getLong(UPLOADED_DATA_KEY, 0L).coerceAtLeast(0L)
        }

        fun clearPersistedTraffic(context: Context) {
            context.applicationContext.getSharedPreferences(
                context.packageName + TRAFFIC_PREFS_SUFFIX,
                Context.MODE_PRIVATE
            ).edit()
                .putLong(DOWNLOADED_DATA_KEY, 0L)
                .putLong(UPLOADED_DATA_KEY, 0L)
                .apply()
        }

        private fun notifyTrafficListeners(snapshot: SstpTrafficSnapshot) {
            currentTrafficSnapshot = snapshot
            if (snapshot.inBytes > 0L || snapshot.outBytes > 0L || snapshot.diffInBytes > 0L || snapshot.diffOutBytes > 0L) {
                lastTrafficSnapshot = snapshot
            }
            mainHandler.post {
                trafficListeners.forEach { it.onSstpTrafficUpdated(snapshot) }
            }
        }
    }

    private fun triggerDisconnectNotification() {
        if (!mShowDisconnectNotifications) {
            getSystemService(Context.NOTIFICATION_SERVICE)?.let { service ->
                (service as NotificationManager).cancel(NOTIFICATION_CRITICAL_ID)
            }
            return
        }
        val channelId = NOTIFICATION_CRITICAL_CHANNEL
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                getString(R.string.sstp_channel_name_critical),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = getString(R.string.sstp_channel_description_critical)
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 250, 250, 250)
                
                // Set sound
                val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                setSound(soundUri, AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .build())
            }
            notificationManager.createNotificationChannel(channel)
        }

        var contentPendingIntent: PendingIntent? = null
        if (notificationTargetActivity != null) {
            val intent = Intent(this, notificationTargetActivity!!)
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP

            try {
                val startKeyField = notificationTargetActivity!!.getField("TYPE_START")
                val startValueField = notificationTargetActivity!!.getField("TYPE_FROM_NOTIFY")

                val startKey = startKeyField.get(null).toString()
                val startValue = startValueField.get(null).toString().toInt()

                intent.putExtra(startKey, startValue)
            } catch (_: NoSuchFieldException) {
                // MainActivity is also a valid notification target but does not
                // define DetailActivity's TYPE_START extras; opening it directly
                // is intentional, not a notification failure.
            } catch (e: Exception) {
                Log.w("SstpVpnService", "Unable to add optional notification launch extras", e)
            }

            contentPendingIntent = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val builder = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notification_title_disconnected))
            .setContentText(getString(R.string.sstp_notification_disconnected_error))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setDefaults(Notification.DEFAULT_ALL)
            .setVibrate(longArrayOf(0, 250, 250, 250))
            .setAutoCancel(true)
        
        if (contentPendingIntent != null) {
            builder.setContentIntent(contentPendingIntent)
        }

        tryNotify(builder.build(), NOTIFICATION_CRITICAL_ID)
    }

    internal fun setRootState(state: Boolean) {
        setBooleanPrefValue(state, OscPrefKey.ROOT_STATE, prefs)
    }

    /** True only when this SSTP service session had reached an established tunnel. */
    internal fun wasConnectedInCurrentSession(): Boolean =
        mWasConnected || getBooleanPrefValue(OscPrefKey.ROOT_STATE, prefs)

    private fun requestTileListening() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            TileService.requestListeningState(this,
                ComponentName(this, SstpTileService::class.java)
            )
        }
    }

    override fun onCreate() {
        notificationManager = NotificationManagerCompat.from(this)

        prefs = PreferenceManager.getDefaultSharedPreferences(this)
        sessionGeneration.set(prefs.getInt(PREF_SESSION_GENERATION, 0))

        listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == OscPrefKey.ROOT_STATE.name) {
                val newState = getBooleanPrefValue(OscPrefKey.ROOT_STATE, prefs)

                setBooleanPrefValue(newState, OscPrefKey.HOME_CONNECTOR, prefs)
                requestTileListening()
            }
            if (key == OscPrefKey.HOME_CONNECTED_IP.name) {
                val connectedIp = getStringPrefValue(OscPrefKey.HOME_CONNECTED_IP, prefs)
                if (connectedIp != "") {
                    mWasConnected = true
                    currentConnectedIp = connectedIp
                    beForegrounded(connectedIp)
                } else {
                    currentConnectedIp = ""
                }
            }
        }

        prefs.registerOnSharedPreferenceChangeListener(listener)

        scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        registerUnderlyingNetworkCallback()
    }

    @Synchronized
    private fun registerUnderlyingNetworkCallback(callbackGeneration: Int = sessionGeneration.get()) {
        unregisterUnderlyingNetworkCallback()
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                handleUnderlyingNetworkUnavailable(network, "lost", callbackGeneration)
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                if (!networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                    !networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                ) {
                    handleUnderlyingNetworkUnavailable(network, "capabilities changed", callbackGeneration)
                }
            }
        }
        try {
            connectivity.registerNetworkCallback(request, callback)
            underlyingNetworkCallback = callback
            networkCallbackRegistered = true
        } catch (error: RuntimeException) {
            underlyingNetworkCallback = null
            networkCallbackRegistered = false
            Log.w("SstpVpnService", "Unable to register physical-network callback", error)
        }
    }

    @Synchronized
    private fun unregisterUnderlyingNetworkCallback() {
        val callback = underlyingNetworkCallback
        if (callback != null && networkCallbackRegistered) {
            val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            runCatching { connectivity.unregisterNetworkCallback(callback) }
                .onFailure { Log.w("SstpVpnService", "Unable to unregister physical-network callback", it) }
        }
        underlyingNetworkCallback = null
        networkCallbackRegistered = false
    }

    private fun handleUnderlyingNetworkUnavailable(
        network: Network,
        reason: String,
        callbackGeneration: Int,
    ) {
        if (callbackGeneration != sessionGeneration.get() || bootstrapNetwork != network) return

        scope.launch {
            val activeController = synchronized(this@SstpVpnService) {
                if (!isCurrentSstpNetworkEvent(callbackGeneration, sessionGeneration.get())) {
                    Log.d(
                        "SstpVpnService",
                        "Ignoring delayed network event from stale session $callbackGeneration",
                    )
                    return@synchronized null
                }
                if (!shouldRecoverSstpAfterNetworkChange(
                        matchesSelectedNetwork = bootstrapNetwork == network,
                        wasConnected = wasConnectedInCurrentSession(),
                        recoveryAlreadyPending = networkRecoveryPending.get(),
                    )
                ) return@synchronized null
                if (!networkRecoveryPending.compareAndSet(false, true)) return@synchronized null

                controller.also {
                    if (it == null) networkRecoveryPending.set(false)
                }
            } ?: return@launch

            Log.w("SstpVpnService", "Selected SSTP underlying network $reason; requesting controlled reconnect")
            activeController.kill(true, null)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always promote to the foreground first. This service is started via
        // startForegroundService(), and the CONNECT branch returns START_STICKY.
        // If the system kills and restarts it, onStartCommand is re-delivered
        // with a null intent, which would fall through to the else branch below
        // WITHOUT calling startForeground(), throwing
        // ForegroundServiceDidNotStartInTimeException. Calling beForegrounded()
        // up front guarantees startForeground() is invoked within the timeout on
        // every delivery (connect, disconnect, or null-intent restart).
        beForegrounded()
        return when (intent?.action) {
            ACTION_VPN_CONNECT -> {
                // Invalidate the previous session BEFORE waiting for its
                // reconnect job. Otherwise a teardown can schedule a new retry
                // in the gap between cancelAndJoin() and the generation bump.
                // The synchronized generation transition also prevents a
                // delayed retry from racing the new user-requested connection.
                val generation = beginSessionGeneration()
                registerUnderlyingNetworkCallback(generation)
                runBlocking { jobReconnect?.cancelAndJoin() }
                jobReconnect = null
                cancelNotification(NOTIFICATION_RECONNECT_ID)
                val previousController = controller
                controller = null
                val previousTeardown = previousController?.kill(false, null)
                bootstrapResolvedIp = ""
                bootstrapNetwork = null
                bootstrapProxyResolvedIp = ""
                networkRecoveryPending.set(false)
                bootstrapJob?.cancel()
                bootstrapJob = null
                mWasConnected = false
                currentConnectedIp = ""
                prefs.edit()
                    .putString(PREF_LAST_CONNECTION_ERROR, "")
                    .putInt(PREF_LAST_CONNECTION_FAILURE_GENERATION, -1)
                    .apply()
                resetTrafficTracking()

                cancelNotification(NOTIFICATION_ERROR_ID)
                resetReconnectionLife(prefs)
                // A new session must not inherit the previous session's log
                // stream. Close it even when logging has just been disabled.
                resetLogWriterForNewSession()

                logWriter?.write("Establish VPN connection")

                // CONNECTED is published only after IPTerminal.establish()
                // succeeds. Until then the tracker must remain CONNECTING.
                setRootState(false)

                // Bootstrap DNS belongs to the service boundary. Wait for the
                // previous SSTP controller's sockets/TUN to be released before
                // selecting a physical network and resolving the next hostname.
                bootstrapJob = scope.launch {
                    runCatching { previousTeardown?.join() }
                    if (sessionGeneration.get() != generation) return@launch
                    val resolver = SstpNetworkResolver(this@SstpVpnService)
                    val proxyEnabled = getBooleanPrefValue(OscPrefKey.PROXY_DO_USE_PROXY, prefs)
                    val hostname = getStringPrefValue(OscPrefKey.HOME_HOSTNAME, prefs)
                    val (resolvedIp, proxyResolvedIp, selectedNetwork) =
                        resolveBootstrapTarget(resolver, hostname, proxyEnabled)
                    initializeClientIfCurrentAfterBootstrap(
                        generation, resolvedIp, proxyResolvedIp, selectedNetwork
                    )
                }

                Service.START_STICKY
            }

            else -> {
                // Invalidate queued network callbacks and bootstrap results before
                // requesting asynchronous controller teardown.
                beginSessionGeneration()
                unregisterUnderlyingNetworkCallback()
                // ensure that reconnection/bootstrap work has been canceled or done
                bootstrapJob?.cancel()
                bootstrapJob = null
                runBlocking { jobReconnect?.cancelAndJoin() }

                controller?.disconnect()
                controller = null

                setStringPrefValue("", OscPrefKey.HOME_CONNECTED_IP, prefs)
                currentConnectedIp = ""
                notifyTrafficListeners(SstpTrafficSnapshot.EMPTY)

                close()

                Service.START_NOT_STICKY
            }
        }
    }

    /**
     * BLOCK v1.0.78 (deep-review fix) — which session owns the service.
     *
     * `Controller.kill()` runs its cleanup asynchronously. A reconnect used to
     * call `controller?.kill(false, null)` and immediately build a new
     * controller, so the OLD cleanup could reach `bridge.service.close()`
     * (`stopForeground` + `stopSelf`) AFTER the new session had started and tear
     * it down. Every session now carries the generation it was created in, and
     * only the current generation may stop the service.
     */
    private val sessionGeneration = java.util.concurrent.atomic.AtomicInteger(0)

    /** Starts a new session generation; every older one becomes stale. */
    @Synchronized
    internal fun beginSessionGeneration(): Int {
        val generation = sessionGeneration.incrementAndGet()
        if (::prefs.isInitialized) {
            prefs.edit().putInt(PREF_SESSION_GENERATION, generation).apply()
        }
        return generation
    }

    /** Stops the service only if [generation] is still the live session. */
    @Synchronized
    internal fun closeIfCurrent(generation: Int) {
        if (sessionGeneration.get() != generation) {
            Log.d(
                "SstpVpnService",
                "closeIfCurrent: session $generation is stale, service kept alive",
            )
            return
        }
        close()
    }

    private fun initializeClient(generation: Int = beginSessionGeneration()) {
        controller = Controller(SharedBridge(this), generation).also {
            it.launchJobMain()
        }
    }

    /**
     * Resolve on one explicitly selected physical network. If that network is
     * lost or ceases to be eligible during bootstrap, discard its result and
     * make one bounded retry on the newly selected network.
     */
    private suspend fun resolveBootstrapTarget(
        resolver: SstpNetworkResolver,
        hostname: String,
        proxyEnabled: Boolean,
    ): Triple<String, String, Network?> {
        val target = if (proxyEnabled) {
            getStringPrefValue(OscPrefKey.PROXY_HOSTNAME, prefs)
        } else {
            hostname
        }
        repeat(2) { attempt ->
            val network = resolver.selectUnderlyingNetwork() ?: return Triple("", "", null)
            val endpoint = try {
                resolver.resolve(target, network)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("SstpVpnService", "Bootstrap resolution failed on selected network", error)
                null
            }
            if (resolver.isEligibleNetwork(network)) {
                return if (proxyEnabled) {
                    Triple("", endpoint?.address.orEmpty(), network)
                } else {
                    Triple(endpoint?.address.orEmpty(), "", network)
                }
            }
            val retryMessage = if (attempt == 0) "retrying once" else "retry exhausted"
            Log.i("SstpVpnService", "Underlying network changed during bootstrap; $retryMessage")
        }
        return Triple("", "", null)
    }

    /**
     * Atomically validates a delayed reconnect and installs its controller.
     * The generation check and increment must share the same monitor as
     * beginSessionGeneration(); otherwise an explicit CONNECT can slip between
     * the check and initializeClient(), letting an obsolete reconnect replace
     * the user's newer session.
     */
    @Synchronized
    private fun initializeClientIfCurrent(expectedGeneration: Int) {
        if (sessionGeneration.get() != expectedGeneration) {
            Log.d(
                "SstpVpnService",
                "Skipping reconnect initialization for stale session $expectedGeneration",
            )
            return
        }

        val generation = beginSessionGeneration()
        registerUnderlyingNetworkCallback(generation)
        bootstrapResolvedIp = ""
        bootstrapNetwork = null
        bootstrapProxyResolvedIp = ""
        bootstrapJob?.cancel()
        bootstrapJob = scope.launch {
            val resolver = SstpNetworkResolver(this@SstpVpnService)
            val proxyEnabled = getBooleanPrefValue(OscPrefKey.PROXY_DO_USE_PROXY, prefs)
            val hostname = getStringPrefValue(OscPrefKey.HOME_HOSTNAME, prefs)
            val (resolvedIp, proxyResolvedIp, selectedNetwork) =
                resolveBootstrapTarget(resolver, hostname, proxyEnabled)
            initializeClientIfCurrentAfterBootstrap(
                generation, resolvedIp, proxyResolvedIp, selectedNetwork
            )
        }
    }

    @Synchronized
    private fun initializeClientIfCurrentAfterBootstrap(
        expectedGeneration: Int,
        resolvedIp: String,
        proxyResolvedIp: String,
        network: Network?,
    ) {
        if (sessionGeneration.get() != expectedGeneration) return
        bootstrapResolvedIp = resolvedIp
        bootstrapProxyResolvedIp = proxyResolvedIp
        bootstrapNetwork = network
        networkRecoveryPending.set(false)
        initializeClient(expectedGeneration)
    }

    private fun resetLogWriterForNewSession() {
        val previous = logWriter
        logWriter = null
        runCatching { previous?.close() }

        if (getBooleanPrefValue(OscPrefKey.LOG_DO_SAVE_LOG, prefs)) {
            prepareLogWriter()
        }
    }

    private fun prepareLogWriter() {
        try {
            val currentDateTime = SimpleDateFormat("yyyyMMddHHmmss", Locale.getDefault()).format(Date())
            val filename = "log_osc_${currentDateTime}.txt"

            val prefURI = getURIPrefValue(OscPrefKey.LOG_DIR, prefs)
            if (prefURI == null) {
                notifyError("LOG: ERR_NULL_PREFERENCE")
                return
            }

            val dirURI = DocumentFile.fromTreeUri(this, prefURI)
            if (dirURI == null || !dirURI.isDirectory) {
                notifyError("LOG: ERR_NULL_DIRECTORY")
                return
            }

            val fileURI = dirURI.createFile("text/plain", filename)
            if (fileURI == null) {
                notifyError("LOG: ERR_NULL_FILE")
                return
            }

            val stream = contentResolver.openOutputStream(fileURI.uri, "wa")
            if (stream == null) {
                notifyError("LOG: ERR_NULL_STREAM")
                return
            }

            logWriter = LogWriter(stream)
        } catch (e: Exception) {
            logWriter = null
            Log.w("SstpVpnService", "Unable to initialize SSTP diagnostic log", e)
            notifyError("LOG: ERR_IO")
        }
    }

    @Synchronized
    internal fun launchJobReconnect(expectedGeneration: Int) {
        // A teardown from an older Controller may finish after a user has
        // already started a new session. Never let that stale teardown schedule
        // a reconnect on behalf of the new session.
        if (sessionGeneration.get() != expectedGeneration) {
            Log.d(
                "SstpVpnService",
                "Skipping reconnect request from stale session $expectedGeneration",
            )
            return
        }

        // Bind the job to the exact session that requested it. Even if
        // cancellation is missed, a stale job must never initialise a client.
        val scheduledGeneration = expectedGeneration
        jobReconnect = scope.launch {
            try {
                // Recheck before touching retry counters or notifications: a
                // CONNECT may have advanced the generation just after this
                // request was accepted.
                if (sessionGeneration.get() != scheduledGeneration) return@launch

                getIntPrefValue(OscPrefKey.RECONNECTION_LIFE, prefs).also {
                    val life = it - 1
                    setIntPrefValue(life, OscPrefKey.RECONNECTION_LIFE, prefs)

                    val message = getString(R.string.reconnecting, life)
                    notifyMessage(message, NOTIFICATION_RECONNECT_ID, NOTIFICATION_RECONNECT_CHANNEL)
                    logWriter?.report(message)
                }

                delay(getIntPrefValue(OscPrefKey.RECONNECTION_INTERVAL, prefs) * 1000L)

                if (sessionGeneration.get() != scheduledGeneration) {
                    logWriter?.report("Skipping stale reconnect from session $scheduledGeneration")
                    return@launch
                }
                initializeClientIfCurrent(scheduledGeneration)
            } catch (_: CancellationException) { }
            finally {
                // A stale reconnect must not dismiss the notification owned
                // by a newer session's reconnect attempt.
                if (sessionGeneration.get() == scheduledGeneration) {
                    cancelNotification(NOTIFICATION_RECONNECT_ID)
                }
            }
        }
    }

    private fun beForegrounded(connectedIp: String = "") {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            arrayOf(
                NOTIFICATION_ERROR_CHANNEL,
                NOTIFICATION_RECONNECT_CHANNEL,
                NOTIFICATION_DISCONNECT_CHANNEL,
                NOTIFICATION_CERTIFICATE_CHANNEL,
            ).map {
                NotificationChannel(it, it, NotificationManager.IMPORTANCE_NONE)
            }.also {
                notificationManager.createNotificationChannels(it)
            }
        }

        val disconnectPendingIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, SstpVpnService::class.java).setAction(ACTION_VPN_DISCONNECT),
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
        )

        var contentPendingIntent: PendingIntent? = null
        if (notificationTargetActivity != null) {
            val intent = Intent(this, notificationTargetActivity!!)
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP

            try {
                val startKeyField = notificationTargetActivity!!.getField("TYPE_START")
                val startValueField = notificationTargetActivity!!.getField("TYPE_FROM_NOTIFY")

                val startKey = startKeyField.get(null).toString()
                val startValue = startValueField.get(null).toString().toInt()
                intent.putExtra(startKey, startValue)
            } catch (_: NoSuchFieldException) {
                // MainActivity is also a valid notification target but does not
                // define DetailActivity's TYPE_START extras; opening it directly
                // is intentional, not a notification failure.
            } catch (e: Exception) {
                Log.w("SstpVpnService", "Unable to add optional notification launch extras", e)
            }

            contentPendingIntent = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val builder = NotificationCompat.Builder(this, NOTIFICATION_DISCONNECT_CHANNEL).also {
            it.priority = NotificationCompat.PRIORITY_DEFAULT
            it.setAutoCancel(true)
            val serverName = getStringPrefValue(OscPrefKey.HOME_SERVER_NAME, prefs)
                .ifEmpty { getStringPrefValue(OscPrefKey.HOME_HOSTNAME, prefs) }
            it.setContentTitle(getString(R.string.notification_title, serverName))
            if (connectedIp != "") {
                val contentText = if (mDisplaySpeed && currentTrafficSnapshot != SstpTrafficSnapshot.EMPTY) {
                    formatTrafficSnapshot(currentTrafficSnapshot)
                } else {
                    getString(R.string.connected_notification_content, connectedIp)
                }
                it.setContentText(contentText)
            } else {
                it.setContentText(getString(R.string.connecting_notification_content))
            }
            if (contentPendingIntent != null) {
                it.setContentIntent(contentPendingIntent)
            }
            it.setSmallIcon(R.drawable.ic_notification)
            it.addAction(R.drawable.ic_baseline_close_24, getString(R.string.disconnect), disconnectPendingIntent)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_DISCONNECT_ID, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_DISCONNECT_ID, builder.build())
        }
    }

    private fun updateForegroundNotification() {
        if (currentConnectedIp.isEmpty()) return
        tryNotify(buildForegroundNotification(currentConnectedIp), NOTIFICATION_DISCONNECT_ID)
    }

    private fun buildForegroundNotification(connectedIp: String): Notification {
        val disconnectPendingIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, SstpVpnService::class.java).setAction(ACTION_VPN_DISCONNECT),
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
        )

        var contentPendingIntent: PendingIntent? = null
        if (notificationTargetActivity != null) {
            val intent = Intent(this, notificationTargetActivity!!)
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP

            try {
                val startKeyField = notificationTargetActivity!!.getField("TYPE_START")
                val startValueField = notificationTargetActivity!!.getField("TYPE_FROM_NOTIFY")

                val startKey = startKeyField.get(null).toString()
                val startValue = startValueField.get(null).toString().toInt()

                intent.putExtra(startKey, startValue)
            } catch (_: NoSuchFieldException) {
                // MainActivity is also a valid notification target but does not
                // define DetailActivity's TYPE_START extras; opening it directly
                // is intentional, not a notification failure.
            } catch (e: Exception) {
                Log.w("SstpVpnService", "Unable to add optional notification launch extras", e)
            }

            contentPendingIntent = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        return NotificationCompat.Builder(this, NOTIFICATION_DISCONNECT_CHANNEL).also {
            it.priority = NotificationCompat.PRIORITY_DEFAULT
            it.setAutoCancel(true)
            val serverName = getStringPrefValue(OscPrefKey.HOME_SERVER_NAME, prefs)
                .ifEmpty { getStringPrefValue(OscPrefKey.HOME_HOSTNAME, prefs) }
            it.setContentTitle(getString(R.string.notification_title, serverName))
            it.setContentText(
                if (mDisplaySpeed && currentTrafficSnapshot != SstpTrafficSnapshot.EMPTY) {
                    formatTrafficSnapshot(currentTrafficSnapshot)
                } else {
                    getString(R.string.connected_notification_content, connectedIp)
                }
            )
            if (contentPendingIntent != null) {
                it.setContentIntent(contentPendingIntent)
            }
            it.setSmallIcon(R.drawable.ic_notification)
            it.addAction(R.drawable.ic_baseline_close_24, getString(R.string.disconnect), disconnectPendingIntent)
        }.build()
    }

    internal fun notifyMessage(message: String, id: Int, channel: String) {
        if (!mShowDisconnectNotifications &&
            (id == NOTIFICATION_ERROR_ID || id == NOTIFICATION_RECONNECT_ID || id == NOTIFICATION_DISCONNECT_ID)
        ) {
            notificationManager.cancel(id)
            return
        }
        NotificationCompat.Builder(this, channel).also {
            it.setSmallIcon(R.drawable.ic_notification)
            it.setContentText(message)
            it.priority = NotificationCompat.PRIORITY_DEFAULT
            it.setAutoCancel(true)

            tryNotify(it.build(), id)
        }
    }

    @Synchronized
    internal fun notifyError(message: String, expectedGeneration: Int? = null) {
        // A late Controller callback must not publish an old session's error into
        // the SharedPreferences channel observed by a newer Auto Mode attempt.
        if (expectedGeneration != null && sessionGeneration.get() != expectedGeneration) {
            Log.d("SstpVpnService", "Ignoring error from stale session $expectedGeneration")
            return
        }
        // SharedPreferences is the UI-facing failure channel: ROOT_STATE may
        // already be false before an attempt starts, so writing false again
        // does not notify observers when a connection fails before TUN setup.
        prefs.edit()
            .putString(PREF_LAST_CONNECTION_ERROR, message)
            // Only controller failures terminate a protocol attempt. Logging
            // setup errors also use notifyError(), but must not fail SSTP.
            .putInt(
                PREF_LAST_CONNECTION_FAILURE_GENERATION,
                if (expectedGeneration != null) sessionGeneration.get() else -1,
            )
            .apply()
        if (!mShowDisconnectNotifications) {
            notificationManager.cancel(NOTIFICATION_ERROR_ID)
            notificationManager.cancel(NOTIFICATION_CRITICAL_ID)
            mWasConnected = false
            return
        }
        if (mWasConnected) {
            // The critical disconnect alert is the single notification for a
            // lost established tunnel; the detailed error notification is
            // reserved for failures before a tunnel was established.
            triggerDisconnectNotification()
            mWasConnected = false
        } else {
            notifyMessage(message, NOTIFICATION_ERROR_ID, NOTIFICATION_ERROR_CHANNEL)
        }
    }

    internal fun tryNotify(notification: Notification, id: Int) {
        if (ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            notificationManager.notify(id, notification)
        }
    }

    private fun cancelNotification(id: Int) {
        notificationManager.cancel(id)
    }

    internal fun close() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    override fun onDestroy() {
        // Invalidate the current generation before teardown is requested. Any
        // late callback from this Controller must not schedule a reconnect or
        // stop a subsequently recreated service session.
        beginSessionGeneration()
        unregisterUnderlyingNetworkCallback()
        networkRecoveryPending.set(false)
        bootstrapJob?.cancel()
        bootstrapJob = null

        controller?.kill(false, null)
        controller = null

        logWriter?.write("Terminate VPN connection")
        logWriter?.close()
        logWriter = null

        // Controller teardown runs in its own root IO job, not this scope.
        // Cancel only the service's connection/reconnect workers here.
        scope.cancel()

        setRootState(false)
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    @Synchronized
    internal fun recordTraffic(inDeltaBytes: Long = 0L, outDeltaBytes: Long = 0L) {
        if (inDeltaBytes <= 0L && outDeltaBytes <= 0L) return

        val now = System.currentTimeMillis()
        if (lastPublishedAtMs == 0L) {
            lastPublishedAtMs = now
        }

        totalInBytes += inDeltaBytes
        totalOutBytes += outDeltaBytes
        accumulatePersistedTraffic(inDeltaBytes, outDeltaBytes)

        if (currentTrafficSnapshot == SstpTrafficSnapshot.EMPTY || now - lastPublishedAtMs >= STATS_INTERVAL_MS) {
            publishTrafficSnapshot(now)
        }
    }

    @Synchronized
    private fun resetTrafficTracking() {
        totalInBytes = 0L
        totalOutBytes = 0L
        lastPublishedInBytes = 0L
        lastPublishedOutBytes = 0L
        lastPublishedAtMs = 0L
        lastTrafficSnapshot = SstpTrafficSnapshot.EMPTY
        notifyTrafficListeners(SstpTrafficSnapshot.EMPTY)
    }

    @Synchronized
    private fun publishTrafficSnapshot(now: Long = System.currentTimeMillis()) {
        val interval = (now - lastPublishedAtMs).coerceAtLeast(1L)
        val snapshot = SstpTrafficSnapshot(
            inBytes = totalInBytes,
            outBytes = totalOutBytes,
            diffInBytes = (totalInBytes - lastPublishedInBytes).coerceAtLeast(0L),
            diffOutBytes = (totalOutBytes - lastPublishedOutBytes).coerceAtLeast(0L),
            intervalMs = interval,
            timestampMs = now
        )

        lastPublishedInBytes = totalInBytes
        lastPublishedOutBytes = totalOutBytes
        lastPublishedAtMs = now
        notifyTrafficListeners(snapshot)

        if (mDisplaySpeed && currentConnectedIp.isNotEmpty()) {
            updateForegroundNotification()
        }
    }

    private fun formatTrafficSnapshot(snapshot: SstpTrafficSnapshot): String {
        return getString(
            R.string.sstp_statusline_bytecount,
            humanReadableByteCount(snapshot.inBytes, false),
            humanReadableByteCount(snapshot.inBytesPerSecond(), true),
            humanReadableByteCount(snapshot.outBytes, false),
            humanReadableByteCount(snapshot.outBytesPerSecond(), true)
        )
    }

    private fun accumulatePersistedTraffic(downloadedDelta: Long, uploadedDelta: Long) {
        if (downloadedDelta <= 0L && uploadedDelta <= 0L) return
        val prefs = getTrafficPrefs()
        // SharedPreferences read-modify-write must be serialized: otherwise two
        // callbacks can both read the same old total and one increment is lost.
        synchronized(prefs) {
            val downloaded = saturatedAdd(
                prefs.getLong(DOWNLOADED_DATA_KEY, 0L),
                downloadedDelta.coerceAtLeast(0L)
            )
            val uploaded = saturatedAdd(
                prefs.getLong(UPLOADED_DATA_KEY, 0L),
                uploadedDelta.coerceAtLeast(0L)
            )
            prefs.edit()
                .putLong(DOWNLOADED_DATA_KEY, downloaded)
                .putLong(UPLOADED_DATA_KEY, uploaded)
                .apply()
        }
    }

    private fun saturatedAdd(current: Long, delta: Long): Long {
        val left = current.coerceAtLeast(0L)
        val right = delta.coerceAtLeast(0L)
        return if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right
    }

    private fun getTrafficPrefs(): SharedPreferences {
        return applicationContext.getSharedPreferences(
            applicationContext.packageName + TRAFFIC_PREFS_SUFFIX,
            Context.MODE_PRIVATE
        )
    }

    private fun humanReadableByteCount(bytes: Long, speed: Boolean): String {
        val value = if (speed) bytes * 8.0 else bytes.toDouble()
        val unit = if (speed) 1000.0 else 1024.0
        val units = if (speed) {
            arrayOf("bit/s", "kbit/s", "Mbit/s", "Gbit/s")
        } else {
            arrayOf("B", "KB", "MB", "GB")
        }
        if (value <= 0.0) {
            return if (speed) "0 bit/s" else "0 B"
        }
        val exp = kotlin.math.min((kotlin.math.ln(value) / kotlin.math.ln(unit)).toInt(), units.lastIndex)
        val scaled = value / Math.pow(unit, exp.toDouble())
        return String.format(java.util.Locale.US, "%.1f %s", scaled, units[exp])
    }
}
