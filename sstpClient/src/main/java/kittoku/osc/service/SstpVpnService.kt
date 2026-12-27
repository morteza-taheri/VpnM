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
    private var mWasConnected = false
    private var currentConnectedIp = ""
    @Volatile
    private var connectedSinceMs = 0L
    private var totalInBytes = 0L
    private var totalOutBytes = 0L
    private var lastPublishedInBytes = 0L
    private var lastPublishedOutBytes = 0L
    private var lastPublishedAtMs = 0L

    private var jobReconnect: Job? = null

    companion object {
        private const val STATS_INTERVAL_MS = 1000L
        private const val TRAFFIC_PREFS_SUFFIX = "_vpnm_non_openvpn_traffic"
        const val PREF_LAST_CONNECTION_ERROR = "vpnm.sstp.last_connection_error"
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

        @Volatile
        var isSessionActive: Boolean = false
            private set

        fun cancelOptionalNotifications(context: Context) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(NOTIFICATION_CRITICAL_ID)
            manager.cancel(NOTIFICATION_ERROR_ID)
            manager.cancel(NOTIFICATION_RECONNECT_ID)
            manager.cancel(NOTIFICATION_DISCONNECT_ID)
        }

        fun cancelActiveNotifications(context: Context) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            manager.cancel(NOTIFICATION_DISCONNECT_ID)
            manager.cancel(NOTIFICATION_RECONNECT_ID)
            manager.cancel(NOTIFICATION_ERROR_ID)
            manager.cancel(NOTIFICATION_CRITICAL_ID)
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
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE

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

                val startKey = startKeyField.get(null)?.toString()
                val startValue = startValueField.get(null)?.toString()?.toIntOrNull()

                if (startKey != null && startValue != null) {
                    intent.putExtra(startKey, startValue)
                }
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

        val errorText = getString(R.string.sstp_notification_disconnected_error)
        val builder = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setSubText("MS-SSTP")
            .setContentTitle(getString(R.string.notification_title_disconnected))
            .setContentText(errorText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(errorText))
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setColor(0xFFD32F2F.toInt())
            .setDefaults(Notification.DEFAULT_ALL)
            .setVibrate(longArrayOf(0, 250, 250, 250))
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)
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

    @Volatile
    private var isServiceActive = false

    override fun onCreate() {
        super.onCreate()
        isServiceActive = true
        notificationManager = NotificationManagerCompat.from(this)

        prefs = PreferenceManager.getDefaultSharedPreferences(this)

        listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == OscPrefKey.ROOT_STATE.name) {
                val newState = getBooleanPrefValue(OscPrefKey.ROOT_STATE, prefs)

                setBooleanPrefValue(newState, OscPrefKey.HOME_CONNECTOR, prefs)
                requestTileListening()
            }
            if (key == OscPrefKey.HOME_CONNECTED_IP.name) {
                val connectedIp = getStringPrefValue(OscPrefKey.HOME_CONNECTED_IP, prefs)
                if (connectedIp != "") {
                    // Ignore late preference broadcasts after the SSTP service/controller
                    // has already been torn down; otherwise a stale IP can resurrect UI state.
                    if (!isServiceActive || controller == null) {
                        return@OnSharedPreferenceChangeListener
                    }
                    mWasConnected = true
                    if (connectedSinceMs == 0L) connectedSinceMs = System.currentTimeMillis()
                    currentConnectedIp = connectedIp
                    beForegrounded(connectedIp)
                } else {
                    currentConnectedIp = ""
                    connectedSinceMs = 0L
                }
            }
        }

        prefs.registerOnSharedPreferenceChangeListener(listener)

        scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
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
                isServiceActive = true
                isSessionActive = true
                // SEC-F14: a scheduled reconnect must not survive an explicit
                // user CONNECT. Without this, its delay elapses and calls
                // initializeClient() with a fresh generation, replacing the
                // controller this connect is about to install.
                runBlocking { jobReconnect?.cancelAndJoin() }
                jobReconnect = null
                // BLOCK v1.0.78: bump FIRST, so the teardown started on the next
                // line is already stale and can never stop the service we are
                // about to use for this connect.
                val generation = beginSessionGeneration()
                controller?.kill(false, null)
                mWasConnected = false
                currentConnectedIp = ""
                connectedSinceMs = 0L
                prefs.edit().putString(PREF_LAST_CONNECTION_ERROR, "").apply()
                resetTrafficTracking()

                cancelNotification(NOTIFICATION_ERROR_ID)
                resetReconnectionLife(prefs)
                if (getBooleanPrefValue(OscPrefKey.LOG_DO_SAVE_LOG, prefs)) {
                    prepareLogWriter()
                }

                logWriter?.write("Establish VPN connection")

                // CONNECTED is published only after IPTerminal.establish()
                // succeeds. Until then the tracker must remain CONNECTING.
                setRootState(false)
                initializeClient(generation)

                Service.START_STICKY
            }

            else -> {
                isServiceActive = false
                isSessionActive = false
                // ensure that reconnection has been completely canceled or done
                runBlocking { jobReconnect?.cancelAndJoin() }

                controller?.disconnect()
                controller = null

                setStringPrefValue("", OscPrefKey.HOME_CONNECTED_IP, prefs)
                currentConnectedIp = ""
                connectedSinceMs = 0L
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
    internal fun beginSessionGeneration(): Int = sessionGeneration.incrementAndGet()

    /** Stops the service only if [generation] is still the live session. */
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

    private fun prepareLogWriter() {
        val currentDateTime = SimpleDateFormat("yyyyMMddHHmmss", Locale.getDefault()).format(Date())
        val filename = "log_osc_${currentDateTime}.txt"

        val prefURI = getURIPrefValue(OscPrefKey.LOG_DIR, prefs)
        if (prefURI == null) {
            notifyError("LOG: ERR_NULL_PREFERENCE")
            return
        }

        val dirURI = DocumentFile.fromTreeUri(this, prefURI)
        if (dirURI == null) {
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
    }

    internal fun launchJobReconnect() {
        // SEC-F14: bind this job to the session that scheduled it. Even if a
        // cancellation is missed, a stale job must never initialise a client.
        val scheduledGeneration = sessionGeneration.get()
        jobReconnect = scope.launch {
            try {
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
                initializeClient()
            } catch (_: CancellationException) { }
            finally {
                cancelNotification(NOTIFICATION_RECONNECT_ID)
            }
        }
    }

    private fun ensureNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channels = listOf(
            NotificationChannel(
                NOTIFICATION_DISCONNECT_CHANNEL,
                getString(R.string.sstp_channel_name_status),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.sstp_channel_description_status)
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
            NotificationChannel(
                NOTIFICATION_ERROR_CHANNEL,
                getString(R.string.sstp_channel_name_error),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = getString(R.string.sstp_channel_description_error)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
            NotificationChannel(
                NOTIFICATION_RECONNECT_CHANNEL,
                getString(R.string.sstp_channel_name_reconnect),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.sstp_channel_description_reconnect)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
            NotificationChannel(
                NOTIFICATION_CERTIFICATE_CHANNEL,
                getString(R.string.sstp_channel_name_certificate),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = getString(R.string.sstp_channel_description_certificate)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
        notificationManager.createNotificationChannels(channels)
    }

    private fun buildContentPendingIntent(): PendingIntent? {
        val target = notificationTargetActivity ?: return null
        val intent = Intent(this, target).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            try {
                val startKey = target.getField("TYPE_START").get(null)?.toString()
                val startValue = target.getField("TYPE_FROM_NOTIFY").get(null)?.toString()?.toIntOrNull()
                if (startKey != null && startValue != null) {
                    putExtra(startKey, startValue)
                }
            } catch (_: NoSuchFieldException) {
                // MainActivity is also a valid notification target without TYPE_START extras.
            } catch (e: Exception) {
                Log.w("SstpVpnService", "Unable to add optional notification launch extras", e)
            }
        }
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildForegroundNotification(connectedIp: String): Notification {
        val disconnectPendingIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SstpVpnService::class.java).setAction(ACTION_VPN_DISCONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val contentPendingIntent = buildContentPendingIntent()
        val serverName = getStringPrefValue(OscPrefKey.HOME_SERVER_NAME, prefs)
            .ifEmpty { getStringPrefValue(OscPrefKey.HOME_HOSTNAME, prefs) }
        val contentText = if (connectedIp.isNotEmpty()) {
            if (mDisplaySpeed && currentTrafficSnapshot != SstpTrafficSnapshot.EMPTY) {
                formatTrafficSnapshot(currentTrafficSnapshot)
            } else {
                getString(R.string.connected_notification_content, connectedIp)
            }
        } else {
            getString(R.string.connecting_notification_content)
        }
        val showTimer = connectedIp.isNotEmpty() && connectedSinceMs > 0L

        return NotificationCompat.Builder(this, NOTIFICATION_DISCONNECT_CHANNEL).also {
            it.setSmallIcon(R.drawable.ic_notification)
            it.setSubText("MS-SSTP")
            it.setContentTitle(getString(R.string.sstp_notification_title, serverName))
            it.setContentText(contentText)
            it.setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            it.setCategory(NotificationCompat.CATEGORY_SERVICE)
            it.setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            it.priority = NotificationCompat.PRIORITY_LOW
            it.color = 0xFF1565C0.toInt()
            it.setOngoing(true)
            it.setAutoCancel(false)
            it.setOnlyAlertOnce(true)
            it.setSilent(true)
            it.setLocalOnly(true)
            it.setShowWhen(showTimer)
            it.setUsesChronometer(showTimer)
            if (showTimer) {
                it.setWhen(connectedSinceMs)
            }
            if (contentPendingIntent != null) {
                it.setContentIntent(contentPendingIntent)
            }
            it.addAction(R.drawable.ic_baseline_close_24, getString(R.string.disconnect), disconnectPendingIntent)
        }.build()
    }

    private fun beForegrounded(connectedIp: String = "") {
        ensureNotificationChannels()
        val notification = buildForegroundNotification(connectedIp)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_DISCONNECT_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_DISCONNECT_ID, notification)
        }
    }

    private fun updateForegroundNotification() {
        if (!isServiceActive || controller == null || currentConnectedIp.isEmpty()) return
        tryNotify(buildForegroundNotification(currentConnectedIp), NOTIFICATION_DISCONNECT_ID)
    }

    internal fun notifyMessage(message: String, id: Int, channel: String) {
        if (!mShowDisconnectNotifications &&
            (id == NOTIFICATION_ERROR_ID || id == NOTIFICATION_RECONNECT_ID || id == NOTIFICATION_DISCONNECT_ID)
        ) {
            notificationManager.cancel(id)
            return
        }
        ensureNotificationChannels()
        val titleRes = when (channel) {
            NOTIFICATION_ERROR_CHANNEL -> R.string.sstp_channel_name_error
            NOTIFICATION_RECONNECT_CHANNEL -> R.string.sstp_channel_name_reconnect
            NOTIFICATION_CERTIFICATE_CHANNEL -> R.string.sstp_channel_name_certificate
            else -> R.string.sstp_channel_name_status
        }
        val isError = channel == NOTIFICATION_ERROR_CHANNEL
        NotificationCompat.Builder(this, channel).also {
            it.setSmallIcon(R.drawable.ic_notification)
            it.setSubText("MS-SSTP")
            it.setContentTitle(getString(titleRes))
            it.setContentText(message)
            it.setStyle(NotificationCompat.BigTextStyle().bigText(message))
            it.setCategory(if (isError) NotificationCompat.CATEGORY_ERROR else NotificationCompat.CATEGORY_STATUS)
            it.setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            it.priority = if (isError) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT
            it.color = if (isError) 0xFFD32F2F.toInt() else 0xFF1565C0.toInt()
            it.setLocalOnly(true)
            it.setOnlyAlertOnce(true)
            it.setAutoCancel(true)
            buildContentPendingIntent()?.let(it::setContentIntent)

            tryNotify(it.build(), id)
        }
    }

    internal fun notifyError(message: String) {
        // SharedPreferences is the UI-facing failure channel: ROOT_STATE may
        // already be false before an attempt starts, so writing false again
        // does not notify observers when a connection fails before TUN setup.
        prefs.edit().putString(PREF_LAST_CONNECTION_ERROR, message).apply()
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
        isServiceActive = false
        isSessionActive = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    override fun onRevoke() {
        Log.w("SstpVpnService", "VPN permission revoked; stopping SSTP service and clearing notification")
        isServiceActive = false
        isSessionActive = false
        jobReconnect?.cancel()
        jobReconnect = null
        controller?.kill(false, null)
        controller = null
        mWasConnected = false
        currentConnectedIp = ""
        connectedSinceMs = 0L
        if (::prefs.isInitialized) {
            setStringPrefValue("", OscPrefKey.HOME_CONNECTED_IP, prefs)
            setRootState(false)
        }
        resetTrafficTracking()
        close()
    }

    override fun onDestroy() {
        isServiceActive = false
        isSessionActive = false
        logWriter?.write("Terminate VPN connection")
        logWriter?.close()
        logWriter = null

        controller?.kill(false, null)
        controller = null

        scope.cancel()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        if (::notificationManager.isInitialized) {
            cancelNotification(NOTIFICATION_DISCONNECT_ID)
            cancelNotification(NOTIFICATION_RECONNECT_ID)
        } else {
            (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.let {
                it.cancel(NOTIFICATION_DISCONNECT_ID)
                it.cancel(NOTIFICATION_RECONNECT_ID)
            }
        }
        if (::prefs.isInitialized) {
            setStringPrefValue("", OscPrefKey.HOME_CONNECTED_IP, prefs)
            setRootState(false)
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
        super.onDestroy()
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

        if (isServiceActive && controller != null && mDisplaySpeed && currentConnectedIp.isNotEmpty()) {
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
