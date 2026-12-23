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
import android.net.Uri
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
import vn.unlimit.routing.SessionEventIdentity
import vn.unlimit.routing.UserInitiatedDisconnectRegistry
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale


/** Public contract for every caller that starts or stops the SSTP service. */
const val ACTION_VPN_CONNECT = "kittoku.osc.connect"
const val ACTION_VPN_DISCONNECT = "kittoku.osc.disconnect"
const val ACTION_VPN_TEARDOWN_COMPLETE = "kittoku.osc.teardown_complete"
const val EXTRA_TEARDOWN_COMPLETED_OWNER_TOKEN = "kittoku.osc.EXTRA_TEARDOWN_COMPLETED_OWNER_TOKEN"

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
    enum class SessionState { CONNECTING, CONNECTED, DISCONNECTED, ERROR }

    interface SessionStateListener {
        fun onSstpSessionStateChanged(state: SessionState, assignedIp: String, identity: SessionEventIdentity)
    }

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
    @Volatile
    private var sessionTeardownJob: Job? = null

    /** A failed SSTP terminal cleanup must never be mistaken for an idle service. */
    @Volatile
    private var sessionTeardownFailed: Boolean = false
    private var mWasConnected = false
    private var currentConnectedIp = ""
    @Volatile
    private var currentSessionEventIdentity: SessionEventIdentity? = null
    @Volatile
    private var currentSessionIdentitySessionGeneration: Int = 0
    private var totalInBytes = 0L
    private var totalOutBytes = 0L
    private var lastPublishedInBytes = 0L
    private var lastPublishedOutBytes = 0L
    private var lastPublishedAtMs = 0L

    private var jobReconnect: Job? = null
    private val ownerLock = Any()
    private val connectCommandMutex = Mutex()
    private val ownerPolicy by lazy {
        SstpSessionOwnerPolicy(prefs.getString(SESSION_OWNER_KEY, null))
    }

    private fun admitSessionOwner(token: String, onAdmitted: () -> Unit): Boolean = synchronized(ownerLock) {
        if (token.isBlank()) return@synchronized false
        if (!prefs.edit().putString(SESSION_OWNER_KEY, token).commit()) {
            Log.e("SstpVpnService", "Could not persist SSTP session owner; refusing connect")
            return@synchronized false
        }
        if (!ownerPolicy.admit(token, admissionAccepted = true)) {
            prefs.edit().remove(SESSION_OWNER_KEY).commit()
            return@synchronized false
        }
        currentSessionOwnerToken = token
        // Session-generation invalidation is part of the same linearized admission,
        // so an old closeIfCurrent cannot clear this newly admitted owner.
        onAdmitted()
        true
    }

    private fun clearSessionOwnerIfCurrent(token: String?) = synchronized(ownerLock) {
        if (!ownerPolicy.owns(token)) return@synchronized
        if (!prefs.edit().remove(SESSION_OWNER_KEY).commit()) {
            Log.e("SstpVpnService", "Could not durably clear SSTP session owner")
            return@synchronized
        }
        if (ownerPolicy.clearIfOwner(token)) currentSessionOwnerToken = null
    }

    companion object {
        private const val STATS_INTERVAL_MS = 1000L
        private const val SESSION_REPLACEMENT_TEARDOWN_TIMEOUT_MS = 15_000L
        private const val TRAFFIC_PREFS_SUFFIX = "_vpnm_non_openvpn_traffic"
        const val PREF_LAST_CONNECTION_ERROR = "vpnm.sstp.last_connection_error"
        const val EXTRA_SESSION_OWNER_TOKEN = "vpnm.sstp.EXTRA_SESSION_OWNER_TOKEN"
        const val EXTRA_AUTO_MODE_ATTEMPT_KEY = "vn.unlimit.vpngate.extra.AUTO_MODE_ATTEMPT_KEY"
        const val EXTRA_AUTO_MODE_PROTOCOL = "vn.unlimit.vpngate.extra.AUTO_MODE_PROTOCOL"
        const val ACTION_AUTO_MODE_ENGINE_ADMITTED = "vn.unlimit.vpngate.action.AUTO_MODE_ENGINE_ADMITTED"
        const val EXTRA_AUTO_MODE_SERVICE_OWNER = "vn.unlimit.vpngate.extra.AUTO_MODE_SERVICE_OWNER"
        const val EXTRA_EXPECTED_SESSION_OWNER_TOKEN = "vpnm.sstp.EXTRA_EXPECTED_SESSION_OWNER_TOKEN"
        private val sessionStateListeners = java.util.concurrent.CopyOnWriteArrayList<SessionStateListener>()
        private val sessionStateLock = Any()
        @Volatile private var lastSessionState: SessionState? = null
        @Volatile private var lastSessionAssignedIp: String = ""
        @Volatile private var lastSessionIdentity: SessionEventIdentity? = null

        @JvmStatic
        fun addSessionStateListener(listener: SessionStateListener) {
            val replay = synchronized(sessionStateLock) {
                if (!sessionStateListeners.contains(listener)) sessionStateListeners.add(listener)
                val state = lastSessionState
                val identity = lastSessionIdentity
                if (state != null && identity != null) Triple(state, lastSessionAssignedIp, identity) else null
            }
            replay?.let { (state, assignedIp, identity) ->
                runCatching { listener.onSstpSessionStateChanged(state, assignedIp, identity) }
            }
        }

        @JvmStatic
        fun removeSessionStateListener(listener: SessionStateListener) {
            sessionStateListeners.remove(listener)
        }
        private const val SESSION_OWNER_KEY = "vpnm.sstp.current_session_owner"

        @Volatile
        var currentSessionOwnerToken: String? = null
            private set

        fun getPersistedSessionOwnerToken(context: Context): String? =
            PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
                .getString(SESSION_OWNER_KEY, null)?.takeIf { it.isNotBlank() }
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

    internal fun setRootState(
        state: Boolean,
        expectedGeneration: Int,
        publishTerminal: Boolean = false,
    ) {
        val accepted = synchronized(ownerLock) {
            if (sessionGeneration.get() != expectedGeneration) {
                false
            } else {
                // Serialize the preference write with generation admission. A
                // stale controller must not race a replacement and flip its UI
                // state after the replacement has already published CONNECTING.
                setBooleanPrefValue(state, OscPrefKey.ROOT_STATE, prefs)
                if (state) mWasConnected = true
                true
            }
        }
        if (!accepted) {
            Log.d("SstpVpnService", "Ignoring stale ROOT_STATE=$state from generation=$expectedGeneration")
            return
        }
        if (state) {
            publishSessionState(SessionState.CONNECTED, expectedGeneration, currentConnectedIp)
        } else if (publishTerminal) {
            publishSessionState(SessionState.DISCONNECTED, expectedGeneration, "")
        }
    }

    private fun publishSessionState(
        state: SessionState,
        expectedGeneration: Int,
        assignedIp: String,
    ): Boolean {
        val identity = synchronized(ownerLock) {
            if (sessionGeneration.get() != expectedGeneration) return@synchronized null
            currentSessionEventIdentity?.takeIf { currentSessionIdentitySessionGeneration == expectedGeneration }
        } ?: return false
        val listeners = synchronized(sessionStateLock) {
            lastSessionState = state
            lastSessionAssignedIp = assignedIp
            lastSessionIdentity = identity
            sessionStateListeners.toList()
        }
        listeners.forEach { listener ->
            runCatching { listener.onSstpSessionStateChanged(state, assignedIp, identity) }
                .onFailure { Log.w("SstpVpnService", "SSTP session-state listener failed", it) }
        }
        return true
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
        currentSessionOwnerToken = ownerPolicy.currentOwner()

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
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_VPN_DISCONNECT) {
            val expectedOwner = intent.getStringExtra(EXTRA_EXPECTED_SESSION_OWNER_TOKEN)
            if (!ownerPolicy.owns(expectedOwner)) {
                Log.w("SstpVpnService", "Ignoring stale/missing SSTP disconnect owner")
                if (ownerPolicy.currentOwner() == null && controller == null) stopSelf(startId)
                return Service.START_NOT_STICKY
            }
            if (intent.getBooleanExtra(UserInitiatedDisconnectRegistry.EXTRA_USER_INITIATED_DISCONNECT, false)) {
                UserInitiatedDisconnectRegistry.mark(expectedOwner)
            }
        }
        if (action == ACTION_VPN_CONNECT) {
            val requestedOwner = intent.getStringExtra(EXTRA_SESSION_OWNER_TOKEN)
            if (requestedOwner.isNullOrBlank()) {
                Log.e("SstpVpnService", "Rejecting SSTP connect without a session owner token")
                // A CONNECT may arrive through startForegroundService(). Satisfy
                // its deadline without changing or stopping an existing owner.
                beForegrounded()
                if (ownerPolicy.currentOwner() == null && controller == null) close()
                return Service.START_NOT_STICKY
            }
        }

        // Always promote before accepted service work. Null-intent sticky restarts
        // are not external disconnect authority and must not kill a live owner.
        beForegrounded()
        return when (action) {
            ACTION_VPN_CONNECT -> {
                val requestedOwner = requireNotNull(intent?.getStringExtra(EXTRA_SESSION_OWNER_TOKEN))
                val autoModeAttemptKey = intent?.getLongExtra(EXTRA_AUTO_MODE_ATTEMPT_KEY, 0L) ?: 0L
                val autoModeProtocol = intent?.getStringExtra(EXTRA_AUTO_MODE_PROTOCOL).orEmpty()
                // onStartCommand runs on the main thread. Session replacement can
                // legitimately wait for native/TUN teardown, so perform it on the
                // service IO scope rather than blocking the main looper.
                scope.launch {
                    connectAfterPreviousTeardown(requestedOwner, autoModeAttemptKey, autoModeProtocol)
                }
                Service.START_STICKY
            }

            ACTION_VPN_DISCONNECT -> {
                val expectedOwner = requireNotNull(intent?.getStringExtra(EXTRA_EXPECTED_SESSION_OWNER_TOKEN))
                val serviceContext = this@SstpVpnService
                // Notification actions are delivered on the main thread. Never wait there
                // for a reconnect coroutine or native/TUN teardown: a blocked main looper
                // makes the notification's Disconnect action appear unresponsive.
                scope.launch(Dispatchers.IO) {
                    jobReconnect?.cancelAndJoin()
                    jobReconnect = null
                    val generation = sessionGeneration.get()
                    val stoppingController = controller
                    controller = null
                    val teardownJob = stoppingController?.disconnect()
                    if (teardownJob != null) sessionTeardownJob = teardownJob
                    val pendingTeardown = teardownJob ?: sessionTeardownJob?.takeIf { it.isActive }

                    setStringPrefValue("", OscPrefKey.HOME_CONNECTED_IP, prefs)
                    currentConnectedIp = ""
                    notifyTrafficListeners(SstpTrafficSnapshot.EMPTY)

                    when {
                        pendingTeardown != null -> {
                            pendingTeardown.invokeOnCompletion { cause ->
                                if (cause == null) {
                                    // A direct CONNECT may invalidate this generation
                                    // while waiting for the same teardown. Owner retirement
                                    // and its completion signal must still happen; only the
                                    // old generation's authority to stop the service is stale.
                                    sessionTeardownFailed = false
                                    if (sessionTeardownJob === pendingTeardown) sessionTeardownJob = null
                                    clearSessionOwnerIfCurrent(expectedOwner)
                                    if (sessionGeneration.get() == generation) {
                                        closeIfCurrent(generation)
                                    }
                                    if (ownerPolicy.currentOwner() == null &&
                                        getPersistedSessionOwnerToken(serviceContext) == null
                                    ) {
                                        publishTeardownComplete(expectedOwner)
                                    } else {
                                        Log.e("SstpVpnService", "SSTP owner retirement not durable; completion withheld")
                                    }
                                } else {
                                    // A failed/cancelled cleanup is not terminal proof.
                                    // Retain ownership so Auto Mode cannot admit a new engine.
                                    sessionTeardownFailed = true
                                    Log.e("SstpVpnService", "SSTP teardown failed; owner retained", cause)
                                }
                            }
                        }
                        stoppingController == null && !sessionTeardownFailed -> {
                            // Process/service recreation or an already-completed teardown:
                            // there is no controller or pending cleanup left in this process.
                            clearSessionOwnerIfCurrent(expectedOwner)
                            closeIfCurrent(generation)
                            if (ownerPolicy.currentOwner() == null &&
                                getPersistedSessionOwnerToken(serviceContext) == null
                            ) {
                                publishTeardownComplete(expectedOwner)
                            } else {
                                Log.e("SstpVpnService", "SSTP owner retirement not durable; completion withheld")
                            }
                        }
                        stoppingController == null -> {
                            // A prior cleanup failed. The persisted owner is deliberately
                            // retained; there is no proof that the TUN/terminals were released.
                            Log.e("SstpVpnService", "SSTP teardown remains UNCONFIRMED; retaining owner")
                        }
                        else -> {
                            // kill() returned no job while another cleanup owns its mutex.
                            // Keep the token until that cleanup's closeIfCurrent runs.
                            Log.d("SstpVpnService", "SSTP teardown already in progress; retaining owner")
                        }
                    }
                }
                Service.START_NOT_STICKY
            }

            else -> {
                Log.w("SstpVpnService", "Ignoring unrecognized/null SSTP service action: $action")
                if (action == null && controller == null) {
                    // START_STICKY process recreation has no controller to restore.
                    // Retire the durable token for the dead in-process session rather
                    // than leaving a foreground service with an unowned phantom tunnel.
                    clearSessionOwnerIfCurrent(ownerPolicy.currentOwner())
                    close()
                } else if (controller == null && ownerPolicy.currentOwner() == null) {
                    stopSelf(startId)
                }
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
    internal fun beginSessionGeneration(): Int = synchronized(ownerLock) {
        val generation = sessionGeneration.incrementAndGet()
        val ownerToken = currentSessionOwnerToken ?: ownerPolicy.currentOwner()
        if (!ownerToken.isNullOrBlank()) {
            currentSessionEventIdentity = SessionEventIdentity(
                "sstp",
                ownerToken,
                SessionEventIdentity.nextGeneration("sstp"),
            )
            currentSessionIdentitySessionGeneration = generation
        } else {
            currentSessionEventIdentity = null
            currentSessionIdentitySessionGeneration = 0
        }
        generation
    }

    /** Stops the service only if [generation] is still the live session. */
    internal fun closeIfCurrent(generation: Int) {
        val current = synchronized(ownerLock) {
            sessionGeneration.get() == generation &&
                currentSessionIdentitySessionGeneration == generation
        }
        if (!current) {
            Log.d(
                "SstpVpnService",
                "closeIfCurrent: session $generation is stale, service kept alive",
            )
            return
        }

        // Deliver listeners outside ownerLock: callbacks may enter Auto Mode
        // lifecycle locks, whose callers can in turn request service teardown.
        setRootState(false, generation, publishTerminal = true)

        synchronized(ownerLock) {
            if (sessionGeneration.get() != generation) {
                Log.d("SstpVpnService", "closeIfCurrent: session $generation was replaced during terminal delivery")
                return
            }
            clearSessionOwnerIfCurrent(ownerPolicy.currentOwner())
            close()
        }
    }

    private suspend fun connectAfterPreviousTeardown(requestedOwner: String, autoModeAttemptKey: Long, autoModeProtocol: String) {
        // Preserve attempt identity across the asynchronous replacement wait.
        connectCommandMutex.withLock {
        if (sessionTeardownFailed) {
            Log.e("SstpVpnService", "Rejecting SSTP connect: previous teardown failed and ownership is retained")
            return@withLock
        }

        try {
            // Fence off stale reconnect/cleanup callbacks before waiting for
            // them; they must not close the service or start another controller.
            beginSessionGeneration()

            // SEC-F14: a scheduled reconnect must not survive an explicit
            // user CONNECT. Reconnects within this logical session retain owner.
            jobReconnect?.cancelAndJoin()
            jobReconnect = null

            // A direct CONNECT can replace an existing SSTP session without
            // passing through the DISCONNECT action. Wait for its terminal job
            // before admitting a new owner or launching another controller.
            val previousController = controller
            val pendingSessionTeardown = sessionTeardownJob?.takeIf { it.isActive }
            controller = null
            val replacementTeardownJobs = buildList {
                previousController?.kill(false, null)?.let(::add)
                pendingSessionTeardown?.let { pending ->
                    if (none { it === pending }) add(pending)
                }
            }
            if (previousController != null && replacementTeardownJobs.isEmpty()) {
                sessionTeardownFailed = true
                Log.e("SstpVpnService", "SSTP replacement refused: previous controller teardown was not trackable")
                return@withLock
            }
            if (replacementTeardownJobs.isNotEmpty()) {
                val teardownFinished = withTimeoutOrNull(SESSION_REPLACEMENT_TEARDOWN_TIMEOUT_MS) {
                    replacementTeardownJobs.forEach { it.join() }
                    true
                } ?: false
                if (!teardownFinished || replacementTeardownJobs.any { it.isCancelled }) {
                    sessionTeardownFailed = true
                    Log.e("SstpVpnService", "SSTP replacement refused: previous controller teardown was not confirmed")
                    return@withLock
                }
                if (pendingSessionTeardown != null &&
                    replacementTeardownJobs.any { it === pendingSessionTeardown }
                ) {
                    sessionTeardownJob = null
                }
            }

            var generation = 0
            if (!admitSessionOwner(requestedOwner) {
                generation = beginSessionGeneration()
            }) {
                Log.e("SstpVpnService", "SSTP connect refused: owner token could not be committed")
                return@withLock
            }
            if (autoModeAttemptKey > 0L && autoModeProtocol.isNotBlank()) {
                sendBroadcast(Intent(ACTION_AUTO_MODE_ENGINE_ADMITTED).setPackage(packageName)
                    .putExtra(EXTRA_AUTO_MODE_ATTEMPT_KEY, autoModeAttemptKey)
                    .putExtra(EXTRA_AUTO_MODE_PROTOCOL, autoModeProtocol)
                    .putExtra(EXTRA_AUTO_MODE_SERVICE_OWNER, requestedOwner))
            }
            mWasConnected = false
            currentConnectedIp = ""
            prefs.edit().putString(PREF_LAST_CONNECTION_ERROR, "").apply()
            resetTrafficTracking()

            cancelNotification(NOTIFICATION_ERROR_ID)
            resetReconnectionLife(prefs)
            if (getBooleanPrefValue(OscPrefKey.LOG_DO_SAVE_LOG, prefs)) {
                prepareLogWriter(generation)
            }

            logWriter?.write("Establish VPN connection")
            setRootState(false, generation)
            publishSessionState(SessionState.CONNECTING, generation, "")
            // Refresh the notification after owner admission so its action
            // captures this session rather than the replaced session.
            beForegrounded()
            initializeClient(generation)
        } catch (e: Exception) {
            sessionTeardownFailed = true
            Log.e("SstpVpnService", "SSTP connect/replacement failed closed", e)
            Unit
        }
        }
    }

    private fun publishTeardownComplete(ownerToken: String) {
        sendBroadcast(
            Intent(ACTION_VPN_TEARDOWN_COMPLETE)
                .setPackage(packageName)
                .putExtra(EXTRA_TEARDOWN_COMPLETED_OWNER_TOKEN, ownerToken),
        )
    }

    private fun initializeClient(generation: Int = beginSessionGeneration()) {
        controller = Controller(SharedBridge(this), generation).also {
            it.launchJobMain()
        }
    }

    private fun prepareLogWriter(generation: Int) {
        val currentDateTime = SimpleDateFormat("yyyyMMddHHmmss", Locale.getDefault()).format(Date())
        val filename = "log_osc_${currentDateTime}.txt"

        val prefURI = getURIPrefValue(OscPrefKey.LOG_DIR, prefs)
        if (prefURI == null) {
            notifyError("LOG: ERR_NULL_PREFERENCE", generation)
            return
        }

        val dirURI = DocumentFile.fromTreeUri(this, prefURI)
        if (dirURI == null) {
            notifyError("LOG: ERR_NULL_DIRECTORY", generation)
            return
        }

        val fileURI = dirURI.createFile("text/plain", filename)
        if (fileURI == null) {
            notifyError("LOG: ERR_NULL_FILE", generation)
            return
        }

        val stream = contentResolver.openOutputStream(fileURI.uri, "wa")
        if (stream == null) {
            notifyError("LOG: ERR_NULL_STREAM", generation)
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

        val notificationOwner = ownerPolicy.currentOwner()
        val disconnectIntent = Intent(this, SstpVpnService::class.java).apply {
            action = ACTION_VPN_DISCONNECT
            if (!notificationOwner.isNullOrBlank()) {
                putExtra(EXTRA_EXPECTED_SESSION_OWNER_TOKEN, notificationOwner)
                putExtra(UserInitiatedDisconnectRegistry.EXTRA_USER_INITIATED_DISCONNECT, true)
                data = Uri.parse("vpnm://sstp/disconnect/$notificationOwner")
            }
        }
        val disconnectPendingIntent = PendingIntent.getService(
            this,
            notificationOwner?.hashCode() ?: 0,
            disconnectIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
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
            if (!notificationOwner.isNullOrBlank()) {
                it.addAction(R.drawable.ic_baseline_close_24, getString(R.string.disconnect), disconnectPendingIntent)
            }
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
        val notificationOwner = ownerPolicy.currentOwner()
        val disconnectIntent = Intent(this, SstpVpnService::class.java).apply {
            action = ACTION_VPN_DISCONNECT
            if (!notificationOwner.isNullOrBlank()) {
                putExtra(EXTRA_EXPECTED_SESSION_OWNER_TOKEN, notificationOwner)
                putExtra(UserInitiatedDisconnectRegistry.EXTRA_USER_INITIATED_DISCONNECT, true)
                data = Uri.parse("vpnm://sstp/disconnect/$notificationOwner")
            }
        }
        val disconnectPendingIntent = PendingIntent.getService(
            this,
            notificationOwner?.hashCode() ?: 0,
            disconnectIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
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
            if (!notificationOwner.isNullOrBlank()) {
                it.addAction(R.drawable.ic_baseline_close_24, getString(R.string.disconnect), disconnectPendingIntent)
            }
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

    internal fun notifyError(message: String, expectedGeneration: Int) {
        if (!publishSessionState(SessionState.ERROR, expectedGeneration, "")) {
            Log.d("SstpVpnService", "Ignoring stale SSTP error from generation=$expectedGeneration")
            return
        }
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    override fun onDestroy() {
        logWriter?.write("Terminate VPN connection")
        logWriter?.close()
        logWriter = null

        // Do not cancel the service scope while Controller.kill() is still
        // running in it. onDestroy() can be reached outside the normal
        // disconnect path; cancelling immediately here used to cancel the
        // very coroutine responsible for closing SSTP clients and terminals.
        val stoppingController = controller
        controller = null
        // ACTION_VPN_DISCONNECT clears [controller] before its asynchronous
        // Controller.kill() job finishes. That job calls closeIfCurrent(), which
        // can trigger onDestroy() from inside the teardown coroutine itself.
        // Prefer the already-published teardown job so we never cancel the
        // service scope while that child is still closing terminals/retiring
        // its owner. Cancelling the parent from onDestroy at that point turns
        // a successful cleanup into JobCancellationException and withholds the
        // owner-correlated completion signal.
        val pendingTeardown = sessionTeardownJob?.takeIf { it.isActive }
        val teardownJob = pendingTeardown ?: stoppingController?.kill(false, null)
        if (teardownJob != null) {
            teardownJob.invokeOnCompletion {
                scope.cancel()
            }
        } else {
            scope.cancel()
        }

        setRootState(false, sessionGeneration.get(), publishTerminal = true)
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
