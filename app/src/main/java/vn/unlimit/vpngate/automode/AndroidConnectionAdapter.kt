package vn.unlimit.vpngate.automode

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Build
import android.util.Log
import androidx.preference.PreferenceManager
import de.blinkt.openvpn.core.ConfigParser
import de.blinkt.openvpn.core.OpenVPNService
import de.blinkt.openvpn.core.ProfileManager
import de.blinkt.openvpn.core.VPNLaunchHelper
import kittoku.osc.preference.OscPrefKey
import kittoku.osc.service.ACTION_VPN_CONNECT
import kittoku.osc.service.ACTION_VPN_DISCONNECT
import kittoku.osc.service.ACTION_VPN_TEARDOWN_COMPLETE
import kittoku.osc.service.EXTRA_TEARDOWN_COMPLETED_OWNER_TOKEN
import kittoku.osc.service.SstpVpnService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import vn.unlimit.softether.NativeLifetimeRegistry
import vn.unlimit.softether.SoftEtherVpnService
import vn.unlimit.softether.TeardownCompletion
import vn.unlimit.softether.model.ConnectionConfig
import vn.unlimit.softether.model.Route
import vn.unlimit.vpngate.App
import vn.unlimit.vpngate.BuildConfig
import vn.unlimit.vpngate.models.VPNGateConnection
import vn.unlimit.vpngate.models.ExcludedApp
import vn.unlimit.vpngate.network.SstpHostResolver
import vn.unlimit.vpngate.state.GlobalVpnTracker
import vn.unlimit.vpngate.utils.AppConfig
import vn.unlimit.vpngate.utils.DataUtil
import vn.unlimit.vpngate.utils.NotificationPolicy
import vn.unlimit.vpngate.utils.VpnDnsConfig
import vn.unlimit.vpngate.utils.OpenVpnAuthDefaults
import vn.unlimit.vpngate.utils.SplitRoutingSettings
import java.io.ByteArrayInputStream
import java.io.InputStreamReader

private const val ACTION_AUTO_MODE_ENGINE_ADMITTED = "vn.unlimit.vpngate.action.AUTO_MODE_ENGINE_ADMITTED"
private const val EXTRA_AUTO_MODE_ATTEMPT_KEY = "vn.unlimit.vpngate.extra.AUTO_MODE_ATTEMPT_KEY"
private const val EXTRA_AUTO_MODE_PROTOCOL = "vn.unlimit.vpngate.extra.AUTO_MODE_PROTOCOL"
private const val EXTRA_AUTO_MODE_SERVICE_OWNER = "vn.unlimit.vpngate.extra.AUTO_MODE_SERVICE_OWNER"


/**
 * Enqueue one Auto Mode teardown and release its admission gate on every terminal path.
 *
 * Handler.post() may reject work, and dispatch itself may throw (for example when Android
 * refuses a service start). Neither case may leave the adapter permanently gated.
 */
internal fun postAutoModeTeardown(
    post: (Runnable) -> Boolean,
    dispatch: () -> Unit,
    releaseGate: () -> Unit,
) {
    val released = java.util.concurrent.atomic.AtomicBoolean(false)
    val releaseOnce = {
        if (released.compareAndSet(false, true)) releaseGate()
    }
    val accepted = try {
        post(Runnable {
            try {
                dispatch()
            } finally {
                releaseOnce()
            }
        })
    } catch (failure: Throwable) {
        releaseOnce()
        throw failure
    }
    if (!accepted) releaseOnce()
}

/**
 * Immutable identity for one queued Auto Mode disconnect. Owner tokens are captured together
 * with the protocol so a later attempt cannot retarget an already-enqueued teardown.
 */
internal class TeardownObservationEpoch {
    private val sequence = java.util.concurrent.atomic.AtomicLong(0L)
    fun begin(): Long = sequence.incrementAndGet()
    fun isCurrent(token: Long): Boolean = sequence.get() == token
}

/**
 * Whether a waiter's deferred verdict still belongs to the currently armed watcher.
 * Null identities fail closed: an unowned waiter must never publish attempt-global flags.
 */
internal fun armedAttemptOwnsVerdict(waiterAttemptId: Long?, currentAttemptId: Long?): Boolean =
    waiterAttemptId != null && waiterAttemptId == currentAttemptId

/** A missing completion signal is unresolved, never permission to start another engine. */
internal fun teardownOutcomeOrUnresolved(
    result: TeardownCompletion?,
): TeardownCompletion.Outcome =
    result?.outcome ?: TeardownCompletion.Outcome.NATIVE_UNRESOLVED

internal data class AutoModeDisconnectSnapshot(
    val protocol: AutoModeProtocol,
    val softEtherOwnerToken: String?,
    val sstpOwnerToken: String?,
    val openVpnOwnerToken: String?,
)

internal fun captureAutoModeDisconnectSnapshot(
    protocol: AutoModeProtocol?,
    softEtherOwnerToken: String?,
    sstpOwnerToken: String?,
    openVpnOwnerToken: String?,
): AutoModeDisconnectSnapshot? = protocol?.let {
    AutoModeDisconnectSnapshot(it, softEtherOwnerToken, sstpOwnerToken, openVpnOwnerToken)
}

/**
 * A delayed teardown may finish after a replacement attempt has started with the same
 * protocol. Protocol equality alone is not ownership: compare the engine-specific token
 * captured by the teardown before clearing adapter state.
 */
internal fun disconnectSnapshotStillOwnsCurrentAttempt(
    snapshot: AutoModeDisconnectSnapshot,
    currentProtocol: AutoModeProtocol?,
    softEtherOwnerToken: String?,
    sstpOwnerToken: String?,
    openVpnOwnerToken: String?,
): Boolean {
    if (currentProtocol != snapshot.protocol) return false
    return when (snapshot.protocol) {
        AutoModeProtocol.SOFTETHER_TCP, AutoModeProtocol.SOFTETHER_UDP ->
            softEtherOwnerToken == snapshot.softEtherOwnerToken
        AutoModeProtocol.MS_SSTP ->
            sstpOwnerToken == snapshot.sstpOwnerToken
        AutoModeProtocol.OPENVPN_TCP, AutoModeProtocol.OPENVPN_UDP ->
            openVpnOwnerToken == snapshot.openVpnOwnerToken
        AutoModeProtocol.L2TP_IPSEC -> false
    }
}

/** The only service family an Auto Mode attempt is allowed to tear down. */
internal enum class AutoModeDisconnectTarget { SOFTETHER, OPENVPN, SSTP }

/**
 * Resolve teardown ownership from the protocol that this adapter actually dialled.
 * Unknown/non-automatable protocols fail closed: an absent owner must never become
 * a broadcast disconnect of every VPN engine.
 */
internal fun disconnectTargetsFor(protocol: AutoModeProtocol?): Set<AutoModeDisconnectTarget> =
    when (protocol) {
        AutoModeProtocol.SOFTETHER_TCP, AutoModeProtocol.SOFTETHER_UDP ->
            setOf(AutoModeDisconnectTarget.SOFTETHER)
        AutoModeProtocol.OPENVPN_TCP, AutoModeProtocol.OPENVPN_UDP ->
            setOf(AutoModeDisconnectTarget.OPENVPN)
        AutoModeProtocol.MS_SSTP -> setOf(AutoModeDisconnectTarget.SSTP)
        AutoModeProtocol.L2TP_IPSEC, null -> emptySet()
    }

/** Do not let stale cleanup publish DISCONNECTING over a different live engine. */
internal fun shouldPublishDisconnectingFor(
    protocol: AutoModeProtocol,
    trackedProtocol: String?,
): Boolean = trackedProtocol == protocol.displayName

/**
 * Real [AutoModeController.ConnectionAdapter] driving the app's
 * existing VPN services (Â§27): SoftEtherVpnService, SstpVpnService
 * and the ics-openvpn stack. Tunnel-up detection is delegated to
 * [TunnelStateWatcher]; the wait is fully suspend/non-blocking (Â§11).
 */
/**
 * Controller keys are monotonically increasing for the lifetime of an adapter.
 * Retaining the high-water mark across stop invalidation prevents a delayed arm call
 * from an older controller attempt from reactivating itself after a newer attempt or stop.
 */
internal fun isNewerAutoModeAttemptKey(highestAcceptedKey: Long, incomingKey: Long): Boolean =
    incomingKey > 0L && incomingKey > highestAcceptedKey

class AndroidConnectionAdapter(
    private val context: Context,
    private val dataUtil: DataUtil,
) : AutoModeController.ConnectionAdapter {

    private data class PreparedSoftEtherOptions(
        val excludedAppPackages: List<String>,
        val splitRoutingEnabled: Boolean,
        val bypassRoutes: List<Route>,
    )

    companion object {
        private const val TAG = "AutoMode"

        /** Polling bound for detecting a physical internet drop during a dial. */
        private const val NETWORK_AVAILABILITY_POLL_MS = 250L

        /**
         * Stage 2F-F.28 Fix G: bounded safety net for teardown observation.
         *
         * This is NOT the synchronisation mechanism — [disconnect] waits on the
         * real DISCONNECTED/ERROR callback and only falls back to this bound so a
         * stack that never reports cannot wedge Auto Connect indefinitely.
         */
        private const val TEARDOWN_TIMEOUT_MS = 5_000L

        /**
         * AUTOCONNECT-AUDIT D-2: how often [awaitNativeSlotRelease] re-reads the registry.
         *
         * 100 ms is well below the granularity that matters here (the observed release
         * arrives ~300 ms after the native exit) and cheap: the check is a read of a
         * process-wide object with no I/O.
         */
        private const val NATIVE_SLOT_POLL_MS = 100L

        /**
         * AUTOCONNECT-AUDIT D-1: the native connect budget, as a fraction of the
         * per-attempt budget the controller waits on.
         *
         * 4/5 = 80 %: see the derivation in [connectSoftEther]. Expressed as a
         * numerator/denominator pair so the arithmetic stays integer and exact.
         */
        private const val NATIVE_TIMEOUT_FRACTION_NUM = 4L
        private const val NATIVE_TIMEOUT_FRACTION_DEN = 5L

        /**
         * AUTOCONNECT-AUDIT D-1: floor for the native connect budget.
         *
         * A very short per-attempt setting must still allow a TCP connect, a TLS
         * handshake and the VPNCONNECT watermark exchange to complete, so the
         * fraction above is never allowed to shrink the native budget below this.
         */
        private const val MIN_NATIVE_CONNECT_TIMEOUT_MS = 1_500L
    }

    private val attemptIdentityLock = Any()
    // Never reset on disconnect: this tombstone rejects delayed arms from older attempts.
    private var highestControllerAttemptKey: Long = 0L
    private val attemptOwnershipLedger = AttemptOwnershipLedger()
    @Volatile private var activeControllerAttemptKey: Long? = null

    @Volatile
    private var currentProtocol: AutoModeProtocol? = null

    /** Exact SoftEther logical-session owner allocated for the active Auto Mode attempt. */
    @Volatile
    private var softEtherSessionOwnerToken: String? = null

    /** Exact SSTP logical-session owner allocated for the active Auto Mode attempt. */
    @Volatile
    private var sstpSessionOwnerToken: String? = null
    @Volatile
    private var openVpnSessionOwnerToken: String? = null

    /**
     * AUTOCONNECT-FIX-5 (v1.0.35): the outcome of the most recent [disconnect] teardown.
     *
     * [disconnect] already computes this value to decide which line to log; it was
     * simply never retained, so the controller could not distinguish "the teardown
     * released the native structures" from "ownership was retained and the next start
     * will be refused". Keeping the enum — rather than a boolean — leaves the exact
     * reason available for diagnostics without re-deriving it.
     *
     * `null` means no teardown has run yet. A timeout is recorded explicitly as
     * `NATIVE_UNRESOLVED`; absence of a completion signal must never authorize retry.
     */
    @Volatile
    private var lastTeardownOutcome: TeardownCompletion.Outcome? = null

    /** False when OpenVPN/SSTP did not publish terminal completion for this exact owner. */
    @Volatile
    private var lastNonSoftEtherTeardownConfirmed: Boolean = true

    /** Each disconnect observation supersedes older, potentially late completions. */
    private val teardownObservationEpoch = TeardownObservationEpoch()

    /**
     * Stage 2F-F.2 (Q-7): L2TP/IPsec is the one protocol this adapter cannot
     * drive unattended — it needs the OS Settings UI, which no background
     * intent can open.
     *
     * Auto Connect asks this before attempting a protocol, so an L2TP entry in
     * the user's priority list is skipped instead of being entered, logged and
     * then waited out for the full per-attempt timeout on a connection that
     * could never succeed.
     *
     * This is scoped to the Auto Connect background path only. A manually
     * initiated L2TP connection is untouched: the entry remains in the
     * priority settings, the capability data is unchanged, and this says
     * nothing about whether L2TP works when the user starts it by hand.
     */
    /**
     * Mirror the service dispatch identity in the adapter ledger. This records only that
     * Android accepted the start dispatch; it deliberately does NOT mean the service has
     * admitted the owner or that a tunnel is ready.
     */
    private fun recordEngineDispatch(protocol: AutoModeProtocol, ownerToken: String) {
        val attemptKey = activeControllerAttemptKey ?: return
        val slot = when (protocol) {
            AutoModeProtocol.SOFTETHER_TCP, AutoModeProtocol.SOFTETHER_UDP ->
                AttemptOwnershipLedger.EngineSlot.SOFTETHER
            AutoModeProtocol.MS_SSTP -> AttemptOwnershipLedger.EngineSlot.SSTP
            AutoModeProtocol.OPENVPN_TCP, AutoModeProtocol.OPENVPN_UDP ->
                AttemptOwnershipLedger.EngineSlot.OPENVPN
            AutoModeProtocol.L2TP_IPSEC -> return
        }
        if (!attemptOwnershipLedger.dispatchEngine(slot, attemptKey, protocol.name, ownerToken)) {
            throw IllegalStateException(
                "Auto Mode ownership ledger rejected dispatch: attempt=$attemptKey protocol=$protocol",
            )
        }
        val watcherAttemptId = armedAttemptId
        if (watcherAttemptId != null) {
            val engineKey = when (slot) {
                AttemptOwnershipLedger.EngineSlot.SOFTETHER -> "softether"
                AttemptOwnershipLedger.EngineSlot.OPENVPN -> "openvpn"
                AttemptOwnershipLedger.EngineSlot.SSTP -> "sstp"
            }
            if (!TunnelStateWatcher.bindExpectedSessionOwner(watcherAttemptId, engineKey, ownerToken)) {
                throw IllegalStateException(
                    "Auto Mode watcher rejected dispatched owner: attempt=$attemptKey protocol=$protocol",
                )
            }
        }
    }

    private fun retireUndispatchedOwner(protocol: AutoModeProtocol, ownerToken: String?) {
        if (ownerToken.isNullOrBlank()) return
        val slot = when (protocol) {
            AutoModeProtocol.SOFTETHER_TCP, AutoModeProtocol.SOFTETHER_UDP ->
                AttemptOwnershipLedger.EngineSlot.SOFTETHER
            AutoModeProtocol.MS_SSTP -> AttemptOwnershipLedger.EngineSlot.SSTP
            AutoModeProtocol.OPENVPN_TCP, AutoModeProtocol.OPENVPN_UDP ->
                AttemptOwnershipLedger.EngineSlot.OPENVPN
            AutoModeProtocol.L2TP_IPSEC -> return
        }
        val record = attemptOwnershipLedger.snapshot().engineOwners[slot].orEmpty()
            .firstOrNull { it.serviceOwnerToken == ownerToken } ?: return
        attemptOwnershipLedger.completeEngineTeardown(slot, record.controllerAttemptKey, ownerToken)
    }

    override fun canAutoConnect(protocol: AutoModeProtocol): Boolean = when (protocol) {
        AutoModeProtocol.L2TP_IPSEC -> false
        else -> true
    }

    override suspend fun connect(candidate: AutoModeCandidate, protocol: AutoModeProtocol) =
        connectInternal(candidate, protocol, null)

    override suspend fun connect(candidate: AutoModeCandidate, protocol: AutoModeProtocol, attemptKey: Long) {
        if (activeControllerAttemptKey != attemptKey) {
            log("[AUTO] Rejecting stale connect before preparation (attempt=$attemptKey)")
            return
        }
        connectInternal(candidate, protocol, attemptKey)
    }

    private suspend fun connectInternal(candidate: AutoModeCandidate, protocol: AutoModeProtocol, attemptKey: Long?) {
        NotificationPolicy.applyNotificationPreferences(dataUtil, context)
        val conn = candidate.payload as? VPNGateConnection
            ?: throw IllegalArgumentException(
                "Auto Mode candidate has no valid VPNGateConnection payload " +
                    "(host=${candidate.hostname}, ip=${candidate.ip})",
            )
        // Publish CONNECTING only after the selected service has accepted its
        // start request. Publishing before the Main-dispatch boundary could leave
        // a phantom CONNECTING state if this coroutine is cancelled before launch.

        // Auto Mode is deliberately cache-only for OpenVPN. Candidate
        // eligibility requires a locally available profile, and this connect
        // path never invokes the manual/on-demand profile downloader.

        // v1.0.87: MS-SSTP needs an address, not only a name.
        //
        // The SSTP stack resolves its own hostname through the system resolver,
        // which is exactly what a censoring network poisons. Resolving here —
        // system DNS first, then DNS-over-HTTPS — and handing the stack the
        // address removes that single point of failure while leaving SNI and
        // certificate verification on the hostname. Runs off the main thread
        // and never throws; null means "not resolved", which restores the
        // previous behaviour.
        val sstpAddress = if (protocol == AutoModeProtocol.MS_SSTP) {
            runCatching { SstpHostResolver.resolve(conn.calculateHostName) }.getOrNull()
        } else {
            null
        }

        // Room reads and split-routing snapshot parsing can stall the Main
        // thread under database contention or on a large CIDR cache. Prepare
        // every protocol's inputs before entering the service-launch section.
        val preparedSoftEtherOptions = if (
            protocol == AutoModeProtocol.SOFTETHER_TCP || protocol == AutoModeProtocol.SOFTETHER_UDP
        ) {
            withContext(Dispatchers.IO) {
                val excludedPackages =
                    App.instance?.excludedAppDao?.getAllExcludedApps()?.map { it.packageName }
                        ?: emptyList()
                PreparedSoftEtherOptions(
                    excludedAppPackages = excludedPackages,
                    splitRoutingEnabled = SplitRoutingSettings.enabled(dataUtil),
                    bypassRoutes = SplitRoutingSettings.softEtherBypassRoutes(dataUtil, context),
                )
            }
        } else {
            null
        }

        val preparedOpenVpnLaunch = if (
            protocol == AutoModeProtocol.OPENVPN_TCP || protocol == AutoModeProtocol.OPENVPN_UDP
        ) {
            // Preserve the original failure precedence: missing VPN permission
            // must be reported before spending CPU on profile parsing.
            if (VpnService.prepare(context) != null) {
                Log.w(TAG, "VPN permission not granted; cannot connect in background")
                throw AutoModeController.VpnPermissionMissingException()
            }
            val useUdp = protocol == AutoModeProtocol.OPENVPN_UDP
            val (excludedApps, bypassCidrs) = withContext(Dispatchers.IO) {
                val apps = try {
                    App.instance?.excludedAppDao?.getAllExcludedApps() ?: emptyList()
                } catch (e: Exception) {
                    Log.e(TAG, "Could not load excluded-app snapshot for OpenVPN", e)
                    null
                }
                apps to SplitRoutingSettings.bypassCidrs(dataUtil, context)
            }
            withContext(Dispatchers.Default) {
                prepareOpenVpnLaunch(conn, useUdp, excludedApps, bypassCidrs, attemptKey)
            }
        } else {
            null
        }

        val preparedSstpBypassCidrs = if (protocol == AutoModeProtocol.MS_SSTP) {
            withContext(Dispatchers.IO) { SplitRoutingSettings.bypassCidrs(dataUtil, context) }
        } else {
            null
        }

        if (attemptKey != null && activeControllerAttemptKey != attemptKey) {
            log("[AUTO] Rejecting stale prepared connect (attempt=$attemptKey)")
            return
        }
        val admissionReceipt = if (attemptKey != null) CompletableDeferred<Intent>() else null
        val admissionReceiver = admissionReceipt?.let { receipt ->
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action != ACTION_AUTO_MODE_ENGINE_ADMITTED) return
                    if (intent.getLongExtra(EXTRA_AUTO_MODE_ATTEMPT_KEY, 0L) != attemptKey) return
                    if (intent.getStringExtra(EXTRA_AUTO_MODE_PROTOCOL) != protocol.name) return
                    receipt.complete(Intent(intent))
                }
            }
        }
        if (admissionReceiver != null) {
            val filter = IntentFilter(ACTION_AUTO_MODE_ENGINE_ADMITTED)
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(admissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(admissionReceiver, filter)
            }
        }
        try {
        withContext(Dispatchers.Main) {
            // Publish protocol and its engine owner as one identity transition. Disconnect
            // callers may run on Dispatchers.Default while this Main-thread launch is in
            // progress; the same lock makes their snapshot either precede or follow the
            // complete service-start operation, never observe a new protocol with an old token.
            synchronized(attemptIdentityLock) {
                if (attemptKey != null && activeControllerAttemptKey != attemptKey) {
                    log("[AUTO] Rejecting stale connect at launch boundary (attempt=$attemptKey)")
                    return@synchronized
                }
                currentProtocol = protocol
                when (protocol) {
                    AutoModeProtocol.SOFTETHER_TCP -> connectSoftEther(
                        conn, useTcp = true, preparedOptions = checkNotNull(preparedSoftEtherOptions), attemptKey = attemptKey,
                    )
                    AutoModeProtocol.SOFTETHER_UDP -> connectSoftEther(
                        conn, useTcp = false, preparedOptions = checkNotNull(preparedSoftEtherOptions), attemptKey = attemptKey,
                    )
                    AutoModeProtocol.OPENVPN_TCP -> connectOpenVpn(conn, useUdp = false, preparedLaunch = preparedOpenVpnLaunch)
                    AutoModeProtocol.OPENVPN_UDP -> connectOpenVpn(conn, useUdp = true, preparedLaunch = preparedOpenVpnLaunch)
                    AutoModeProtocol.MS_SSTP -> connectSstp(
                        conn, sstpAddress, bypassCidrs = checkNotNull(preparedSstpBypassCidrs), attemptKey = attemptKey,
                    )
                    AutoModeProtocol.L2TP_IPSEC -> {
                        // L2TP/IPsec needs the OS Settings UI; not automatable in background.
                        Log.w(TAG, "L2TP connect is not automatable in background")
                    }
                }
            }
        }
        if (attemptKey != null && activeControllerAttemptKey == attemptKey) {
            val receipt = withTimeoutOrNull(dataUtil.getAutoModeTimeoutSeconds().toLong() * 1000L) {
                checkNotNull(admissionReceipt).await()
            } ?: throw IllegalStateException(
                "Auto Mode service admission receipt timed out: attempt=$attemptKey protocol=$protocol",
            )
            val ownerToken = receipt.getStringExtra(EXTRA_AUTO_MODE_SERVICE_OWNER).orEmpty()
            val slot = when (protocol) {
                AutoModeProtocol.SOFTETHER_TCP, AutoModeProtocol.SOFTETHER_UDP -> AttemptOwnershipLedger.EngineSlot.SOFTETHER
                AutoModeProtocol.MS_SSTP -> AttemptOwnershipLedger.EngineSlot.SSTP
                AutoModeProtocol.OPENVPN_TCP, AutoModeProtocol.OPENVPN_UDP -> AttemptOwnershipLedger.EngineSlot.OPENVPN
                AutoModeProtocol.L2TP_IPSEC -> throw IllegalStateException("L2TP has no service admission receipt")
            }
            if (ownerToken.isBlank() ||
                !attemptOwnershipLedger.acceptEngineReceipt(slot, attemptKey, protocol.name, ownerToken)
            ) {
                throw IllegalStateException(
                    "Rejected stale or mismatched service admission receipt: attempt=$attemptKey protocol=$protocol",
                )
            }
            val watcherAttemptId = armedAttemptId
                ?: throw IllegalStateException("Auto Mode watcher disappeared before service owner binding")
            val engineKey = when (slot) {
                AttemptOwnershipLedger.EngineSlot.SOFTETHER -> "softether"
                AttemptOwnershipLedger.EngineSlot.OPENVPN -> "openvpn"
                AttemptOwnershipLedger.EngineSlot.SSTP -> "sstp"
            }
            if (!TunnelStateWatcher.bindExpectedSessionOwner(watcherAttemptId, engineKey, ownerToken)) {
                throw IllegalStateException(
                    "Auto Mode watcher rejected admitted owner binding: attempt=$attemptKey protocol=$protocol",
                )
            }
            log("[AUTO] Service admitted owner: attempt=$attemptKey protocol=$protocol")
        }
        } finally {
            admissionReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        }
    }

    /**
         * Stage 2F-F.28 Fix E: the non-suspending teardown primitive.
         *
         * Enqueues the teardown intents to the main looper and returns, so a
         * caller can guarantee the request was issued before it publishes a
         * terminal UI state. Idempotent per request via [teardownDispatched].
         */
        override fun requestDisconnect() {
            // Invalidate in-flight preparation and capture the teardown owner in the
            // SAME critical section. Splitting these allowed a replacement attempt to
            // publish its owner between invalidation and snapshot, so a stale global
            // stop could accidentally target the replacement.
            val captured = synchronized(attemptIdentityLock) {
                val hadActiveControllerAttempt = activeControllerAttemptKey != null
                activeControllerAttemptKey = null
                val snapshot = captureAutoModeDisconnectSnapshot(
                    protocol = currentProtocol,
                    softEtherOwnerToken = softEtherSessionOwnerToken,
                    sstpOwnerToken = sstpSessionOwnerToken,
                    openVpnOwnerToken = openVpnSessionOwnerToken,
                )
                hadActiveControllerAttempt to snapshot
            }
            val hadActiveControllerAttempt = captured.first
            val snapshot = captured.second
            if (snapshot == null) {
                // Do not let a stop racing a still-preparing Auto Mode attempt
                // fall through and disconnect an unrelated manual connection.
                if (hadActiveControllerAttempt) {
                    log("[AUTO] Disconnect snapshot absent while an Auto Mode attempt was active; external fallback refused")
                    return
                }
                // The visible tunnel may be manual or may have survived process
                // recreation. In that case there is no in-memory attempt identity;
                // use the service's persisted owner token instead.
                if (!teardownDispatched.compareAndSet(false, true)) return
                try {
                    log("[AUTO] No in-memory Auto Mode owner; resolving external tunnel owner from tracker")
                    ExternalTunnelDisconnect.request(context, GlobalVpnTracker.vpnState.value)
                } finally {
                    teardownDispatched.set(false)
                }
                return
            }
            reportDisconnectingIfCurrentOwner(
                snapshot.protocol,
                snapshot.softEtherOwnerToken,
                snapshot.sstpOwnerToken,
                snapshot.openVpnOwnerToken,
            )
            if (!teardownDispatched.compareAndSet(false, true)) return
            postAutoModeTeardown(
                post = { runnable ->
                    android.os.Handler(android.os.Looper.getMainLooper()).post(runnable)
                },
                dispatch = { dispatchDisconnectIntents(snapshot) },
                releaseGate = { teardownDispatched.set(false) },
            )
        }

        private fun dispatchDisconnectIntents(
            protocol: AutoModeProtocol?,
            teardownAttemptId: Int = 0,
            expectedSoftEtherOwnerToken: String? = null,
            expectedSstpOwnerToken: String? = null,
            expectedOpenVpnOwnerToken: String? = null,
        ) {
            val snapshot = captureAutoModeDisconnectSnapshot(
                protocol,
                expectedSoftEtherOwnerToken,
                expectedSstpOwnerToken,
                expectedOpenVpnOwnerToken,
            ) ?: return
            dispatchDisconnectIntents(snapshot, teardownAttemptId)
        }

        /**
         * Wait for a non-native VPN service to confirm terminal cleanup for this exact
         * owner. The receiver is registered before dispatch to avoid losing fast events.
         */
        private suspend fun awaitNonSoftEtherTeardown(
            snapshot: AutoModeDisconnectSnapshot,
        ): Boolean {
            val action: String
            val ownerToken: String?
            val completionAction: String
            val completionExtra: String
            val service: Class<*>
            val currentOwner: String?
            when (snapshot.protocol) {
                AutoModeProtocol.OPENVPN_TCP, AutoModeProtocol.OPENVPN_UDP -> {
                    action = OpenVPNService.DISCONNECT_VPN
                    ownerToken = snapshot.openVpnOwnerToken
                    completionAction = OpenVPNService.ACTION_TEARDOWN_COMPLETE
                    completionExtra = OpenVPNService.EXTRA_TEARDOWN_COMPLETED_OWNER_TOKEN
                    service = OpenVPNService::class.java
                    currentOwner = OpenVPNService.getPersistedSessionOwnerToken(context)
                }
                AutoModeProtocol.MS_SSTP -> {
                    action = ACTION_VPN_DISCONNECT
                    ownerToken = snapshot.sstpOwnerToken
                    completionAction = ACTION_VPN_TEARDOWN_COMPLETE
                    completionExtra = EXTRA_TEARDOWN_COMPLETED_OWNER_TOKEN
                    service = SstpVpnService::class.java
                    currentOwner = SstpVpnService.getPersistedSessionOwnerToken(context)
                }
                else -> return true
            }
            if (ownerToken.isNullOrBlank()) {
                log("[AUTO] Cannot await ${snapshot.protocol.id} teardown without its owner token")
                return false
            }
            if (currentOwner == null) {
                log("[AUTO] ${snapshot.protocol.id} owner already retired; no teardown remains")
                return true
            }
            if (currentOwner != ownerToken) {
                log("[AUTO] ${snapshot.protocol.id} owner changed; refusing to overlap a replacement session")
                return false
            }
            val signal = CompletableDeferred<Unit>()
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.getStringExtra(completionExtra) == ownerToken) signal.complete(Unit)
                }
            }
            val filter = IntentFilter(completionAction)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(receiver, filter)
            }
            try {
                withContext(Dispatchers.Main) {
                    startService(
                        action,
                        service,
                        expectedSstpOwnerToken = if (service == SstpVpnService::class.java) ownerToken else null,
                        expectedOpenVpnOwnerToken = if (service == OpenVPNService::class.java) ownerToken else null,
                    )
                }
                val confirmed = withTimeoutOrNull(TEARDOWN_TIMEOUT_MS) {
                    signal.await()
                    true
                } ?: false
                if (confirmed) {
                    log("[AUTO] ${snapshot.protocol.id} teardown COMPLETE (owner=${ownerToken.take(8)})")
                } else {
                    log("[AUTO] ${snapshot.protocol.id} teardown UNCONFIRMED after ${TEARDOWN_TIMEOUT_MS}ms")
                }
                return confirmed
            } finally {
                runCatching { context.unregisterReceiver(receiver) }
            }
        }

        /** Dispatch only the immutable attempt identity captured by its caller. */
        private fun dispatchDisconnectIntents(
            snapshot: AutoModeDisconnectSnapshot,
            teardownAttemptId: Int = 0,
        ) {
            // A teardown belongs to the engine that this attempt actually started.
            // Broadcasting to every engine lets stale Auto Mode cleanup kill a newer
            // manual connection that replaced the original attempt.
            val targets = disconnectTargetsFor(snapshot.protocol)
            if (AutoModeDisconnectTarget.SOFTETHER in targets) {
                startService(
                    SoftEtherVpnService.ACTION_DISCONNECT,
                    SoftEtherVpnService::class.java,
                    teardownAttemptId,
                    snapshot.softEtherOwnerToken,
                )
            }
            if (AutoModeDisconnectTarget.OPENVPN in targets) {
                startService(
                    OpenVPNService.DISCONNECT_VPN,
                    OpenVPNService::class.java,
                    expectedOpenVpnOwnerToken = snapshot.openVpnOwnerToken,
                )
            }
            if (AutoModeDisconnectTarget.SSTP in targets) {
                startService(
                    ACTION_VPN_DISCONNECT,
                    SstpVpnService::class.java,
                    expectedSstpOwnerToken = snapshot.sstpOwnerToken,
                )
            }
        }

        /**
         * FIX-2: the fire-and-forget teardown Auto Mode issues on its terminal give-up.
         *
         * The give-up happens because *this application's own* native operation never
         * resolved, so the process-wide native slot is still held and no new attempt can be
         * admitted. Requesting a teardown is what puts the slot into the TEARDOWN phase with
         * an expired reporting deadline, which is the state the registry's TEARDOWN
         * soft-bound is designed to reclaim. Without this, nothing ever asked the wedged
         * operation to stop, so there was nothing for that bound to recover.
         *
         * Deliberately NOT routed through [requestDisconnect]:
         *
         *  - [requestDisconnect] is gated by [teardownDispatched], a once-per-request
         *    idempotency flag. A normal disconnect that ran earlier in the same attempt may
         *    still hold that flag, and a dropped recovery request would leave the user stuck
         *    with no other way out. This path must always dispatch.
         *  - it also allocates its own teardown identity rather than relying on the
         *    service's allocation, so the teardown this path causes is distinguishable in
         *    the service's own accounting.
         *
         * Nothing arms a waiter for that identity: the recovery teardown is fire-and-forget
         * precisely because the native operation may never complete, and a waiter that could
         * never be satisfied is not worth arming.
         */
        override fun requestRecoveryTeardown() {
            // This recovery hook exists specifically for an unresolved SoftEther native
            // operation. Never fan it out to the other VPN engines.
            val snapshot = synchronized(attemptIdentityLock) {
                // Recovery is a terminal stop for the wedged Auto Mode attempt too:
                // prevent any still-preparing connect from crossing the launch gate.
                activeControllerAttemptKey = null
                captureAutoModeDisconnectSnapshot(
                    protocol = AutoModeProtocol.SOFTETHER_TCP,
                    softEtherOwnerToken = softEtherSessionOwnerToken,
                    sstpOwnerToken = null,
                    openVpnOwnerToken = null,
                )
            } ?: return
            reportDisconnectingIfCurrentOwner(
                AutoModeProtocol.SOFTETHER_TCP,
                expectedSoftEtherOwnerToken = snapshot.softEtherOwnerToken,
            )
            val teardownAttemptId = SoftEtherVpnService.nextTeardownAttemptId()
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                dispatchDisconnectIntents(snapshot, teardownAttemptId)
            }
        }

        private val teardownDispatched = java.util.concurrent.atomic.AtomicBoolean(false)

        private fun reportDisconnectingIfCurrentOwner(
            protocol: AutoModeProtocol,
            expectedSoftEtherOwnerToken: String? = null,
            expectedSstpOwnerToken: String? = null,
            expectedOpenVpnOwnerToken: String? = null,
        ) {
            val targets = disconnectTargetsFor(protocol)
            if (targets.any {
                    it == AutoModeDisconnectTarget.SOFTETHER ||
                        it == AutoModeDisconnectTarget.SSTP ||
                        it == AutoModeDisconnectTarget.OPENVPN
                }
            ) {
                // These engines validate the exact owner token inside their service.
                // Do not optimistically mutate GlobalVpnTracker here: a replacement
                // could be admitted between a SharedPreferences pre-check and service
                // receipt, making a stale request appear to disconnect the new owner.
                // The accepted service teardown publishes its own terminal state.
                return
            }

            val trackedProtocol = GlobalVpnTracker.vpnState.value.protocol
            if (shouldPublishDisconnectingFor(protocol, trackedProtocol)) {
                GlobalVpnTracker.reportDisconnecting()
            }
        }

        /**
         * Snapshot an externally-owned tunnel when this adapter has no in-memory
         * attempt identity. Try-next from a manual/process-restored SoftEther session
         * used to call disconnect(), hit the null snapshot return below, and launch the
         * next protocol without stopping the native session. The service's persisted
         * owner token is the authority for this handoff.
         */
        private fun externalTunnelDisconnectSnapshot(): AutoModeDisconnectSnapshot? {
            val tracker = GlobalVpnTracker.vpnState.value
            val softOwner = SoftEtherVpnService.getPersistedSessionOwnerToken(context)
            val stack = externalVpnServiceStackForDisconnect(
                state = tracker,
                softEtherServiceState = SoftEtherVpnService.currentState,
                hasSoftEtherOwner = !softOwner.isNullOrBlank(),
            ) ?: return null
            log(
                "[AUTO] External Try-next owner resolved: stack=$stack, " +
                    "tracker=${tracker.status}/${tracker.protocol}, " +
                    "softether=${SoftEtherVpnService.currentState}, " +
                    "softEtherOwnerPresent=${!softOwner.isNullOrBlank()}",
            )
            return when (stack) {
                ExternalVpnServiceStack.SOFTETHER ->
                    captureAutoModeDisconnectSnapshot(
                        AutoModeProtocol.SOFTETHER_TCP, softOwner, null, null,
                    )
                ExternalVpnServiceStack.OPENVPN ->
                    captureAutoModeDisconnectSnapshot(
                        AutoModeProtocol.OPENVPN_TCP, null, null,
                        OpenVPNService.getPersistedSessionOwnerToken(context),
                    )
                ExternalVpnServiceStack.SSTP ->
                    captureAutoModeDisconnectSnapshot(
                        AutoModeProtocol.MS_SSTP, null,
                        SstpVpnService.getPersistedSessionOwnerToken(context), null,
                    )
            }
        }

        override suspend fun disconnect() {
            // A connect exception, timeout, or cancellation can reach disconnect()
            // without ever entering awaitArmedTunnel(). Release only this adapter's
            // currently owned watcher attempt so it cannot leak into the next protocol.
            disarmArmedTunnelWatch()
            // Capture the active owner, advance its observation epoch, and reset the
            // teardown verdict under ONE identity-lock acquisition. If no in-memory
            // owner exists, resolve the live external service owner instead of silently
            // returning: this is the Try-next path for manual/restored tunnels.
            val observation = synchronized(attemptIdentityLock) {
                val ownedSnapshot = captureAutoModeDisconnectSnapshot(
                    protocol = currentProtocol,
                    softEtherOwnerToken = softEtherSessionOwnerToken,
                    sstpOwnerToken = sstpSessionOwnerToken,
                    openVpnOwnerToken = openVpnSessionOwnerToken,
                )
                if (ownedSnapshot == null && activeControllerAttemptKey != null) {
                    log("[AUTO] Disconnect snapshot absent during active attempt; refusing external fallback")
                    return
                }
                val snapshot = ownedSnapshot ?: externalTunnelDisconnectSnapshot() ?: run {
                    log("[AUTO] No in-memory or external VPN owner found for teardown")
                    return
                }
                val externalSnapshot = ownedSnapshot == null
                val token = teardownObservationEpoch.begin()
                if (AutoModeDisconnectTarget.SOFTETHER in disconnectTargetsFor(snapshot.protocol)) {
                    lastNonSoftEtherTeardownConfirmed = true
                    lastTeardownOutcome = TeardownCompletion.Outcome.NATIVE_UNRESOLVED
                } else {
                    lastNonSoftEtherTeardownConfirmed = false
                    lastTeardownOutcome = null
                }
                Triple(snapshot, token, externalSnapshot)
            }
            val snapshot = observation.first
            val protocol = snapshot.protocol
            val observationToken = observation.second
            val externalSnapshot = observation.third
            if (externalSnapshot) {
                log("[AUTO] Try-next is awaiting teardown of external engine owner: ${protocol.id}")
            }
            val expectedOwnerToken = snapshot.softEtherOwnerToken
            val expectedSstpOwnerToken = snapshot.sstpOwnerToken
            val expectedOpenVpnOwnerToken = snapshot.openVpnOwnerToken
            // Do not mutate tracker state for a stale attempt whose engine owner
            // has already changed. The service repeats the authoritative check.
            reportDisconnectingIfCurrentOwner(
                protocol, expectedOwnerToken, expectedSstpOwnerToken, expectedOpenVpnOwnerToken,
            )

            // SoftEther owns the process-wide native lifetime registry and has a
            // correlated teardown-completion signal. Other engines have their own
            // synchronous stop path; do not manufacture a SoftEther teardown just to
            // wait for its unrelated NOOP callback.
            if (AutoModeDisconnectTarget.SOFTETHER !in disconnectTargetsFor(protocol)) {
                val confirmed = awaitNonSoftEtherTeardown(snapshot)
                synchronized(attemptIdentityLock) {
                    if (teardownObservationEpoch.isCurrent(observationToken) &&
                        (externalSnapshot || disconnectSnapshotStillOwnsCurrentAttempt(
                            snapshot, currentProtocol, softEtherSessionOwnerToken,
                            sstpSessionOwnerToken, openVpnSessionOwnerToken,
                        ))
                    ) {
                        lastNonSoftEtherTeardownConfirmed = confirmed
                        lastTeardownOutcome = null
                        if (!externalSnapshot) currentProtocol = null
                    }
                }
                if (!confirmed) {
                    log("[AUTO] Engine teardown NOT confirmed for ${protocol.id}; next protocol is blocked")
                }
                return
            }

            // A connect request may have been refused before the service admitted its
            // owner (for example, native-slot busy). In that case there is no session
            // belonging to this adapter to tear down, and waiting for a completion that
            // the service correctly refuses to emit would waste the full timeout.
            // This is only a fast-path observation; the service still performs the
            // authoritative compare at command receipt to close the race.
            if (expectedOwnerToken.isNullOrBlank() ||
                SoftEtherVpnService.getPersistedSessionOwnerToken(context) != expectedOwnerToken
            ) {
                log("[AUTO] SoftEther teardown skipped: this attempt no longer owns the service")
                synchronized(attemptIdentityLock) {
                    if (teardownObservationEpoch.isCurrent(observationToken) &&
                        disconnectSnapshotStillOwnsCurrentAttempt(
                            snapshot, currentProtocol, softEtherSessionOwnerToken,
                            sstpSessionOwnerToken, openVpnSessionOwnerToken,
                        )
                    ) {
                        softEtherSessionOwnerToken = null
                        currentProtocol = null
                        lastTeardownOutcome = null
                    }
                }
                return
            }

            // Stage 2F-F.28 Fix G: replace the fixed `delay(200)` with an actual
            // lifecycle completion signal.
            //
            // The old delay assumed the OS TUN and native sockets were released
            // within 200 ms. Nothing guaranteed that, so callers proceeded to the
            // next server while a live tunnel could still be up. Now the waiter
            // completes when the stack actually reports teardown COMPLETE.
            //
            // Stage 2F-F.28AA: the waiter now carries a [TeardownCompletion] rather than
            // being satisfied by any completion at all, and it is disarmed with its own
            // arm token so this call can never disarm a waiter armed after it.
            //
            // Stage 2F-F.28AD-B: allocate the teardown identity FIRST and arm for exactly
            // that teardown. Ordering matters: the service allocates its own id only once
            // the disconnect intent arrives, which is after this waiter would exist, so an
            // identity has to be reserved here and handed to the service in the intent.
            // Without it the waiter could only be matched by recency, which is how a
            // re-entrant NOOP completion ended this wait early and then made the real
            // completion look stale.
            val teardownAttemptId = SoftEtherVpnService.nextTeardownAttemptId()
            val teardown = CompletableDeferred<TeardownCompletion>()
            val armToken = TunnelStateWatcher.armTeardown(teardownAttemptId) { result ->
                teardown.complete(result)
            }
            var result: TeardownCompletion? = null
            try {
                withContext(Dispatchers.Main) {
                    // Dispatch the immutable owner snapshot captured above. The
                    // protocol-only overload re-reads adapter fields and therefore
                    // cannot dispatch an externally-owned session.
                    dispatchDisconnectIntents(snapshot, teardownAttemptId)
                }
                result = withTimeoutOrNull(TEARDOWN_TIMEOUT_MS) { teardown.await() }
            } finally {
                TunnelStateWatcher.disarmTeardown(armToken)
            }
            when {
                result == null ->
                    // A timeout means "not confirmed", never "completed".
                    log("[AUTO] Teardown NOT confirmed within ${TEARDOWN_TIMEOUT_MS}ms")

                result.nativeCleanupConfirmed ->
                    log("[AUTO] Teardown confirmed complete (${result.describe()})")

                else ->
                    // Stage 2F-F.28AA: a completion that is not NATIVE_CONFIRMED. The
                    // previous code logged "confirmed" for this case, which is how Auto
                    // Mode came to start a new server while the old native operation was
                    // still running. Naming the real outcome keeps the distinction
                    // visible in the log without changing what this function returns.
                    //
                    // R2 (v1.0.11 audit §2.5 sub-defect): that single message was
                    // emitted for BOTH NATIVE_UNRESOLVED and NOOP_REENTRANT, so it
                    // promised "ownership retained … will be refused" on a condition
                    // that never refuses anything — every observed NOOP_REENTRANT was
                    // followed by a real NATIVE_CONFIRMED within ~1 s. The
                    // NATIVE_UNRESOLVED text below is preserved VERBATIM because
                    // AutoModeNativeBusyTest / AutoModeControllerTest assert it; only a
                    // distinct NOOP_REENTRANT branch is added.
                    when (result.outcome) {
                        TeardownCompletion.Outcome.NATIVE_UNRESOLVED -> log(
                            "[AUTO] Teardown finished but NATIVE CLEANUP UNCONFIRMED " +
                                    "(${result.describe()}); ownership retained, " +
                                    "a new native attempt will be refused",
                        )

                        TeardownCompletion.Outcome.NOOP_REENTRANT -> log(
                            "[AUTO] Re-entrant teardown completion observed; native " +
                                    "confirmation expected shortly (${result.describe()})",
                        )

                        else -> log(
                            "[AUTO] Teardown finished: ${result.describe()}",
                        )
                    }
            }
            // AUTOCONNECT-FIX-5 (v1.0.35): retain the outcome this function just
            // interpreted, so the controller can ask whether a retry could be admitted.
            // A timeout (`result == null`) stays `null` — "not confirmed, never
            // completed" — and is treated as resolved below, i.e. it never changes the
            // pre-v1.0.35 retry behaviour.
            synchronized(attemptIdentityLock) {
                if (teardownObservationEpoch.isCurrent(observationToken) &&
                    (externalSnapshot || disconnectSnapshotStillOwnsCurrentAttempt(
                        snapshot, currentProtocol, softEtherSessionOwnerToken,
                        sstpSessionOwnerToken, openVpnSessionOwnerToken,
                    ))
                ) {
                    lastTeardownOutcome = teardownOutcomeOrUnresolved(result)
                    if (!externalSnapshot && result?.nativeCleanupConfirmed == true) {
                        softEtherSessionOwnerToken = null
                    }
                    if (!externalSnapshot) currentProtocol = null
                }
            }
        }

    /**
     * AUTOCONNECT-FIX-5 (v1.0.35): only `NATIVE_UNRESOLVED` makes the registry refuse a
     * new native attempt, so only that outcome suppresses the post-slot-release retry.
     *
     * `NATIVE_CONFIRMED` obviously permits one. `NOOP_REENTRANT` published a terminal
     * state for a session that had nothing left to release (every observed instance was
     * followed by a real `NATIVE_CONFIRMED` within ~1 s), and
     * `FOREIGN_STACK_TERMINAL` asserts nothing about native cleanup — neither refuses a
     * start, so neither may suppress a retry. A timeout is explicitly converted to
     * `NATIVE_UNRESOLVED` because no terminal cleanup signal was received.
     */
    override fun lastTeardownWasResolved(): Boolean =
        lastTeardownOutcome != TeardownCompletion.Outcome.NATIVE_UNRESOLVED &&
                lastNonSoftEtherTeardownConfirmed

    override fun lastEngineTeardownConfirmed(): Boolean =
        lastNonSoftEtherTeardownConfirmed

    /**
     * Stage 2F-F.28 Fix D: arm the tunnel watcher BEFORE the connect request.
     *
     * Split out of [awaitTunnel] so `AutoModeController` can order
     * arm -> connect -> wait, closing the window in which a fast CONNECTED
     * arrives before anybody is listening.
     */
    @Synchronized
    override fun armTunnelWatch(attemptKey: Long, protocol: AutoModeProtocol) {
        // Serialize key publication and watcher replacement as one operation. Otherwise
        // A could publish its key, pause, let B publish+arm, then arm A's watcher last.
        synchronized(attemptIdentityLock) {
            if (!isNewerAutoModeAttemptKey(highestControllerAttemptKey, attemptKey)) {
                log("[AUTO] Rejecting stale watcher arm (attempt=$attemptKey, highWater=$highestControllerAttemptKey)")
                return
            }
            if (!attemptOwnershipLedger.beginAttempt(attemptKey)) {
                log("[AUTO] Rejecting attempt key in ownership ledger (attempt=$attemptKey)")
                return
            }
            highestControllerAttemptKey = attemptKey
            activeControllerAttemptKey = attemptKey
            armTunnelWatch(protocol)
            val watcherAttemptId = armedAttemptId
                ?: throw IllegalStateException("Auto Mode watcher failed to arm for attempt=$attemptKey")
            if (!TunnelStateWatcher.requireSessionOwnerBinding(watcherAttemptId)) {
                throw IllegalStateException("Auto Mode watcher refused strict owner binding for attempt=$attemptKey")
            }
        }
    }

    @Synchronized
    override fun armTunnelWatch(protocol: AutoModeProtocol) {
        // Both consumers must be subscribed before dispatch; otherwise a fast
        // CONNECTING/CONNECTED event can be lost before the attempt is armed.
        GlobalVpnTracker.init(context.applicationContext)
        TunnelStateWatcher.attach(context.applicationContext)
        // Create every deferred before registration: beginAttempt may replay CONNECTED
        // synchronously. All callbacks are installed atomically with the new attempt id.
        val deferred = CompletableDeferred<Boolean>()
        val busy = CompletableDeferred<Boolean>()
        val failed = CompletableDeferred<Boolean>()
        val localFailed = CompletableDeferred<Boolean>()
        val unattributedFailed = CompletableDeferred<Boolean>()
        val attemptId = TunnelStateWatcher.beginAttempt(
            protocol = protocol,
            onUp = { deferred.complete(true) },
            onBusy = { busy.complete(true) },
            onFailed = { failed.complete(true) },
            onLocal = { localFailed.complete(true) },
            onUnattributed = { unattributedFailed.complete(true) },
            // A keyed Auto Mode attempt must not inherit a previously connected
            // manual/retired session from the process-wide last-state replay.
            replayExistingState = activeControllerAttemptKey == null,
        )
        armedTunnel = deferred
        armedNativeBusy = busy
        armedAttemptFailed = failed
        armedLocalFailure = localFailed
        armedUnattributedFailure = unattributedFailed
        armedAttemptId = attemptId
        pendingArm = protocol
        // Terminal-failure and native-busy verdicts live in the per-wait deferreds;
        // they are returned as an immutable result rather than stored adapter-wide.
        // v1.0.53 (§1.6.45) TASK B.6: same per-attempt discipline for the missing-config
        // verdict. `connect()` sets it, `awaitArmedOutcome()` reads it, and every
        // `armTunnelWatch()` clears it, so a profile-less attempt can never label a
        // later, unrelated one.
        lastMissingConfig = false
    }

    override suspend fun awaitArmedTunnel(protocol: AutoModeProtocol, timeoutMs: Long): Boolean =
        awaitArmedTunnelResult(protocol, timeoutMs).tunnelUp

    /**
     * Verdicts are returned from this waiter's deferreds, not published through adapter-wide
     * mutable flags. A replacement arm can therefore never rewrite an older wait's outcome.
     */
    private suspend fun awaitArmedTunnelResult(
        protocol: AutoModeProtocol,
        timeoutMs: Long,
    ): ArmedTunnelWaitResult {
        if (armedAttemptId == null || pendingArm != protocol) {
            armTunnelWatch(protocol)
        }
        val snapshot = synchronized(this) {
            ArmedTunnelSnapshot(armedAttemptId, armedTunnel, armedNativeBusy, armedAttemptFailed,
                armedLocalFailure, armedUnattributedFailure)
        }
        val attemptId = snapshot.attemptId
        val deferred = snapshot.tunnel ?: return ArmedTunnelWaitResult(
            awaitTunnel(protocol, timeoutMs), false, false, false, false,
        )
        val busyDeferred = snapshot.nativeBusy
        val failedDeferred = snapshot.attemptFailed
        val localFailedDeferred = snapshot.localFailure
        val unattributedFailedDeferred = snapshot.unattributedFailure
        val tunnelUp = try {
            if (deferred.isCompleted) {
                deferred.await()
            } else {
                val busy = busyDeferred
                val failed = failedDeferred
                val local = localFailedDeferred
                val unattributed = unattributedFailedDeferred
                if (busy == null || failed == null || local == null || unattributed == null) {
                    withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
                } else {
                    withTimeoutOrNull(timeoutMs) {
                        kotlinx.coroutines.selects.select<Boolean> {
                            deferred.onAwait { it }
                            busy.onAwait { false }
                            failed.onAwait { false }
                            local.onAwait { false }
                            unattributed.onAwait { false }
                        }
                    } ?: false
                }
            }
        } finally {
            synchronized(this@AndroidConnectionAdapter) {
                if (armedAttemptOwnsVerdict(attemptId, armedAttemptId)) {
                    pendingArm = null
                    armedAttemptId = null
                    armedTunnel = null
                    armedNativeBusy = null
                    armedAttemptFailed = null
                    armedLocalFailure = null
                    armedUnattributedFailure = null
                    TunnelStateWatcher.endAttempt(checkNotNull(attemptId))
                }
            }
        }
        return ArmedTunnelWaitResult(
            tunnelUp,
            failedDeferred?.isCompleted == true,
            busyDeferred?.isCompleted == true,
            localFailedDeferred?.isCompleted == true,
            unattributedFailedDeferred?.isCompleted == true,
        )
    }

    @Volatile
    private var armedTunnel: CompletableDeferred<Boolean>? = null

    /**
     * Stage 2F-F.28AA: armed alongside [armedTunnel]; completes when a start is refused
     * because the process-wide native slot is still held.
     */
    @Volatile
    private var armedNativeBusy: CompletableDeferred<Boolean>? = null

    /**
     * AUTOCONNECT-AUDIT D-4: armed alongside [armedTunnel]; completes when the stack
     * reports a terminal failure for this attempt (SoftEther `STATE_ERROR`, OpenVPN
     * `LEVEL_AUTH_FAILED`).
     */
    @Volatile
    private var armedAttemptFailed: CompletableDeferred<Boolean>? = null

    @Volatile
    private var armedLocalFailure: CompletableDeferred<Boolean>? = null

    @Volatile
    private var armedUnattributedFailure: CompletableDeferred<Boolean>? = null

    @Volatile
    private var lastMissingConfig = false

    /**
     * Stage 2F-F.28AA: report *why* an armed attempt ended, so Auto Mode can distinguish
     * "the server did not come up" from "our own previous native operation is still
     * running".
     *
     * Defaults to the boolean projection of [awaitArmedTunnel] so an adapter that does not
     * model the refusal — every existing test double — behaves exactly as before.
     */
    override suspend fun awaitArmedOutcome(
        attemptKey: Long, protocol: AutoModeProtocol, timeoutMs: Long,
    ): AutoModeController.AttemptOutcome {
        if (activeControllerAttemptKey != attemptKey) return AutoModeController.AttemptOutcome.TIMED_OUT
        val result = awaitArmedOutcome(protocol, timeoutMs)
        return if (activeControllerAttemptKey == attemptKey) result else AutoModeController.AttemptOutcome.TIMED_OUT
    }

    override suspend fun awaitArmedOutcome(
        protocol: AutoModeProtocol,
        timeoutMs: Long,
    ): AutoModeController.AttemptOutcome {
        // v1.0.53 (§1.6.45) TASK B.6: a protocol with no data to dial has already
        // failed, before any wait starts. Checking here (rather than after
        // awaitArmedTunnel) is the whole point: there is nothing to wait for, so the
        // per-attempt budget must not be spent on it. This is the exact defect the
        // old silent `return` in connectOpenVpn produced — a full timeout billed to a
        // server that was never contacted, reported as TIMED_OUT.
        val missingConfig = lastMissingConfig
        if (missingConfig) {
            // This verdict returns before awaitArmedTunnel(), so release the
            // watcher arm that would otherwise survive into the next protocol.
            disarmArmedTunnelWatch()
            logClassification(protocol, AutoModeController.AttemptOutcome.MISSING_CONFIG)
            return AutoModeController.AttemptOutcome.MISSING_CONFIG
        }
        // Race the normal tunnel/native verdict against loss of the validated
        // physical uplink. This is deliberately independent of the VPN tunnel
        // state: the VPN interface itself must not count as internet access.
        val waitResult = if (!GlobalVpnTracker.isAnyNetworkAvailable()) {
            disarmArmedTunnelWatch()
            ArmedTunnelWaitResult(false, false, false, false, false)
        } else {
            coroutineScope {
                val attempt = async { awaitArmedTunnelResult(protocol, timeoutMs) }
                val networkLost = async {
                    while (GlobalVpnTracker.isAnyNetworkAvailable()) {
                        delay(NETWORK_AVAILABILITY_POLL_MS)
                    }
                    true
                }
                try {
                    select<ArmedTunnelWaitResult> {
                        attempt.onAwait { it }
                        networkLost.onAwait { ArmedTunnelWaitResult(false, false, false, false, false) }
                    }
                } finally {
                    if (!attempt.isCompleted) attempt.cancelAndJoin()
                    networkLost.cancel()
                }
            }
        }
        val outcome = resolveArmedAttemptOutcome(
            tunnelUp = waitResult.tunnelUp,
            terminalFailure = waitResult.terminalFailure,
            nativeBusyRefusal = waitResult.nativeBusyRefusal,
            localFailure = waitResult.localFailure,
            unattributedFailure = waitResult.unattributedFailure,
        )
        logClassification(protocol, outcome)
        return outcome
    }

    /**
     * v1.0.53 (§1.6.45) TASK B.6: one developer-log line per attempt, naming what the
     * outcome *means* rather than only what it is called.
     *
     * ## What this can and cannot separate
     *
     * The classification is built **only** from evidence captured by this waiter's
     * own deferreds, plus the missing-config verdict and outcome. It deliberately does not guess.
     *
     * That is why four of the brief's categories collapse into
     * [AutoConnectAttemptClass.ENDPOINT_REJECTED]: a refused TCP connect, a rejected
     * TLS handshake, a non-SoftEther reply to the VPNCONNECT watermark, and an auth
     * rejection all arrive here as [AutoModeController.AttemptOutcome.NATIVE_ERROR],
     * because `TunnelStateWatcher` maps SoftEther `STATE_ERROR` and OpenVPN
     * `LEVEL_AUTH_FAILED` to the same `onAttemptFailed` callback and does not forward
     * the stack's `logmessage`. Separating them needs a `TunnelStateWatcher` change,
     * which is outside this phase's authorized file set — so the log names the one
     * honest fact and lists the possibilities it stands for, instead of inventing a
     * distinction the data does not support.
     *
     * Likewise [AutoConnectAttemptClass.WRONG_DATA_SUSPECT] is never emitted here: it
     * is a property of the server record (a port with no config, an SSTP flag with no
     * port), not of an attempt, and it is reported by the data audit rather than
     * asserted from a single dial.
     */
    private fun logClassification(
        protocol: AutoModeProtocol,
        outcome: AutoModeController.AttemptOutcome,
    ) {
        val cls = classifyAttempt(outcome)
        log("[AUTO] ATTEMPT_CLASS ${cls.name} outcome=${outcome.name} protocol=${protocol.id}")
    }

    /**
     * Stage 2F-F.28AA: is the process-wide native slot still owned by an unresolved
     * operation? Read-only; never attempts to acquire or force anything.
     */
    private fun isNativeSlotBusy(): Boolean {
        val registry = runCatching { NativeLifetimeRegistry.process }.getOrNull() ?: return false
        return !registry.isAdmissible() || registry.isBlocked()
    }

    /**
     * AUTOCONNECT-AUDIT D-2: wait until the process-wide native slot is admissible again.
     *
     * A NATIVE_BUSY refusal means our own previous native operation is still running, and
     * its completion is observable through [NativeLifetimeRegistry]. Polling that is what
     * lets the controller wait for the real event instead of paying a fixed number of blind
     * retries and then abandoning the run — on the 2026-10-17 device run the slot was
     * released 313 ms after the run had already given up.
     *
     * The poll is deliberately read-only: it never acquires, forces or reclaims anything, so
     * the fail-closed admission policy is untouched. `false` is returned only when the slot
     * is still held at the deadline, which is the one case where the operation is genuinely
     * stuck.
     */
    override suspend fun awaitNativeSlotRelease(timeoutMs: Long): Boolean {
        // A non-native engine that did not publish its owner-correlated terminal event
        // is not safe to follow with another protocol, even when SoftEther's native
        // registry happens to be empty.
        if (!lastNonSoftEtherTeardownConfirmed) {
            log("[AUTO] Previous engine teardown is UNCONFIRMED; refusing the next protocol")
            return false
        }
        if (!isNativeSlotBusy()) return true
        val startedAt = System.currentTimeMillis()
        while (System.currentTimeMillis() - startedAt < timeoutMs) {
            kotlinx.coroutines.delay(NATIVE_SLOT_POLL_MS)
            if (!isNativeSlotBusy()) {
                log(
                    "[AUTO] Native slot released after " +
                            "${System.currentTimeMillis() - startedAt}ms",
                )
                return true
            }
        }
        return !isNativeSlotBusy()
    }

    @Volatile
    private var pendingArm: AutoModeProtocol? = null

    /**
     * Idempotent, owner-scoped cleanup for paths that never reach awaitArmedTunnel().
     * The synchronized identity check prevents a stale cleanup from clearing a newer arm.
     */
    @Synchronized
    private fun disarmArmedTunnelWatch() {
        val attemptId = armedAttemptId ?: return
        armedAttemptId = null
        pendingArm = null
        armedTunnel = null
        armedNativeBusy = null
        armedAttemptFailed = null
        armedLocalFailure = null
        armedUnattributedFailure = null
        TunnelStateWatcher.endAttempt(attemptId)
    }

    /** Identity of the watcher attempt currently owned by this adapter. */
    @Volatile
    private var armedAttemptId: Long? = null

    private data class ArmedTunnelSnapshot(
        val attemptId: Long?,
        val tunnel: CompletableDeferred<Boolean>?,
        val nativeBusy: CompletableDeferred<Boolean>?,
        val attemptFailed: CompletableDeferred<Boolean>?,
        val localFailure: CompletableDeferred<Boolean>?,
        val unattributedFailure: CompletableDeferred<Boolean>?,
    )

    private data class ArmedTunnelWaitResult(
        val tunnelUp: Boolean,
        val terminalFailure: Boolean,
        val nativeBusyRefusal: Boolean,
        val localFailure: Boolean,
        val unattributedFailure: Boolean,
    )

    /**
     * Stage 2F-F.28 Fix C: is a VPN **owned by this application** established
     * right now?
     *
     * `awaitTunnel()` can time out even after `Builder.establish()` succeeded,
     * purely because the CONNECTED notification was late or lost. Without this
     * check Auto Connect would classify that attempt as "Protocol failed" and
     * move on while a real tunnel was live.
     *
     * Ownership is decided by the system's own VPN owner UID, so an unrelated
     * third-party VPN is never mistaken for this app's tunnel. `minSdk` is 24
     * and `NetworkCapabilities.getOwnerUid()` only exists from API 30, so the
     * UID is read reflectively via [VpnOwnerUidReader]: a direct compiled call
     * used to crash the app on Android 10 with `NoSuchMethodError`.
     *
     * Deliberately NOT sourced from `GlobalVpnTracker`: that tracker is itself
     * driven by the same listener chain that can be late, so consulting it
     * would not be an independent check.
     */
    override suspend fun isOwnTunnelEstablished(): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
                    ?: return@withContext false
                val myUid = android.os.Process.myUid()
                val sdk = android.os.Build.VERSION.SDK_INT
                for (net in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(net) ?: continue
                    if (!caps.hasTransport(
                            android.net.NetworkCapabilities.TRANSPORT_VPN
                        )
                    ) continue
                    // Never link getOwnerUid() directly: on API 29 the method is
                    // absent from the framework and the call throws
                    // NoSuchMethodError, which is an Error, not an Exception.
                    val ownerUid = VpnOwnerUidReader.read(caps, sdk) ?: continue
                    val owned = OwnedVpnDecision.isOwnedByThisApp(
                        hasVpnTransport = true,
                        ownerUid = ownerUid,
                        sdkInt = sdk,
                        myUid = myUid,
                    )
                    if (owned) return@withContext true
                }
                false
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "Owned-VPN check failed: ${e.javaClass.simpleName}: ${e.message}")
                false
            }
        }

    /**
     * Confirms that the exact service owner admitted for the current Auto Mode
     * attempt still owns the selected engine. The accepted attempt ledger and
     * persisted service token are authoritative here; GlobalVpnTracker is
     * deliberately excluded because its CONNECTED callback can be late or lost.
     */
    override suspend fun isOwnTunnelEstablishedForAttempt(
        attemptKey: Long,
        protocol: AutoModeProtocol,
    ): Boolean {
        // Check the OS independently, then revalidate identity: a replacement may
        // be armed while ConnectivityManager is being queried on Dispatchers.IO.
        if (!isOwnTunnelEstablished()) return false
        return synchronized(attemptIdentityLock) {
            AttemptIdentity.matches(
                activeAttemptKey = activeControllerAttemptKey,
                activeProtocol = currentProtocol,
                expectedAttemptKey = attemptKey,
                expectedProtocol = protocol,
            ) && isCurrentAutoModeTunnelOwner(protocol)
        }
    }

    override fun isCurrentAutoModeTunnelOwner(attemptKey: Long, protocol: AutoModeProtocol): Boolean =
        synchronized(attemptIdentityLock) {
            AttemptIdentity.matches(
                activeAttemptKey = activeControllerAttemptKey,
                activeProtocol = currentProtocol,
                expectedAttemptKey = attemptKey,
                expectedProtocol = protocol,
            ) && isCurrentAutoModeTunnelOwner(protocol)
        }

    override fun isCurrentAutoModeTunnelOwner(protocol: AutoModeProtocol): Boolean =
        synchronized(attemptIdentityLock) {
            val attemptKey = activeControllerAttemptKey ?: return@synchronized false
            if (currentProtocol != protocol) return@synchronized false

            val slot = when (protocol) {
                AutoModeProtocol.SOFTETHER_TCP, AutoModeProtocol.SOFTETHER_UDP ->
                    AttemptOwnershipLedger.EngineSlot.SOFTETHER
                AutoModeProtocol.OPENVPN_TCP, AutoModeProtocol.OPENVPN_UDP ->
                    AttemptOwnershipLedger.EngineSlot.OPENVPN
                AutoModeProtocol.MS_SSTP -> AttemptOwnershipLedger.EngineSlot.SSTP
                AutoModeProtocol.L2TP_IPSEC -> return@synchronized false
            }
            val expectedOwnerToken = when (slot) {
                AttemptOwnershipLedger.EngineSlot.SOFTETHER -> softEtherSessionOwnerToken
                AttemptOwnershipLedger.EngineSlot.OPENVPN -> openVpnSessionOwnerToken
                AttemptOwnershipLedger.EngineSlot.SSTP -> sstpSessionOwnerToken
            }?.takeIf { it.isNotBlank() } ?: return@synchronized false

            val acceptedOwner = attemptOwnershipLedger.snapshot().engineOwners[slot].orEmpty()
                .any { owner ->
                    owner.controllerAttemptKey == attemptKey &&
                        owner.protocol == protocol.name &&
                        owner.serviceOwnerToken == expectedOwnerToken &&
                        owner.phase == AttemptOwnershipLedger.LifecyclePhase.ACCEPTED
                }
            if (!acceptedOwner) return@synchronized false

            val persistedOwner = runCatching {
                when (slot) {
                    AttemptOwnershipLedger.EngineSlot.SOFTETHER ->
                        SoftEtherVpnService.getPersistedSessionOwnerToken(context)
                    AttemptOwnershipLedger.EngineSlot.OPENVPN ->
                        OpenVPNService.getPersistedSessionOwnerToken(context)
                    AttemptOwnershipLedger.EngineSlot.SSTP ->
                        SstpVpnService.getPersistedSessionOwnerToken(context)
                }
            }.getOrNull()
            // Do not require GlobalVpnTracker here. It is driven by the
            // same service callback chain that can lose/delay CONNECTED; making
            // it an admission prerequisite defeats this independent OS-owner
            // recovery check and can rotate servers while this exact tunnel is up.
            persistedOwner == expectedOwnerToken
        }

    /**
     * v1.0.32 (AUTOCONNECT-FIX-2): diagnostic read of the Global Tunnel State.
     *
     * Used only to print the tracker's opinion next to
     * [isOwnTunnelEstablished]'s when the two disagree, so a device run can place
     * the slot-non-release race. Never a decision input — see the interface KDoc
     * for why ownership must not come from this tracker.
     */
    override fun tunnelTrackerStatus(): String =
        runCatching { vn.unlimit.vpngate.state.GlobalVpnTracker.currentStatus.name }
            .getOrDefault("UNKNOWN")

    override suspend fun awaitTunnel(protocol: AutoModeProtocol, timeoutMs: Long): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        activeTunnelWait = deferred
        val attemptId = TunnelStateWatcher.beginAttempt(
            protocol = protocol,
            onUp = { deferred.complete(true) },
        )
        try {
            return withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
        } finally {
            activeTunnelWait = null
            TunnelStateWatcher.endAttempt(attemptId)
        }
    }

    /**
     * Interrupt the in-flight attempt for the Try next server button:
     * complete the tunnel wait negatively and tear down the half-open
     * service connection so the controller can move on immediately.
     *
     * Stage 2F-F.28AL-AUTOCONNECT-BUG-FIX (BUG 2): the armed wait used by
     * Auto Mode is [armedTunnel], NOT [activeTunnelWait] — the latter is the
     * fallback used by [awaitTunnel]. Completing only `activeTunnelWait` left
     * the armed `select` in [awaitArmedTunnel] waiting on a deferred nothing
     * would complete, so a "Try next server" press hung the run. Both are
     * completed here so the skip is observed regardless of which wait path the
     * current attempt took.
     */
    fun skipCurrent() {
        armedTunnel?.complete(false)
        activeTunnelWait?.complete(false)
        // Freeze protocol and all owner tokens before posting. Reading token fields inside
        // the Runnable could retarget this delayed skip to a later connection attempt.
        val snapshot = synchronized(attemptIdentityLock) {
            captureAutoModeDisconnectSnapshot(
                protocol = currentProtocol,
                softEtherOwnerToken = softEtherSessionOwnerToken,
                sstpOwnerToken = sstpSessionOwnerToken,
                openVpnOwnerToken = openVpnSessionOwnerToken,
            )
        }
        if (snapshot != null) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                dispatchDisconnectIntents(snapshot)
            }
        }
        // Keep the owner until disconnect() has awaited the correlated SoftEther
        // teardown. Clearing it here made the controller's subsequent suspend cleanup
        // return early, allowing the next attempt to race a still-live native session.
    }

    @Volatile
    private var activeTunnelWait: CompletableDeferred<Boolean>? = null

    override fun log(message: String) {
        Log.d(TAG, message)
        AutoModeLogStore.add(AutoModeLogStore.Source.AUTO, message)
    }

    // ---- Protocol connectors (mirror the existing manual flows) ----

    private fun connectSoftEther(
        conn: VPNGateConnection,
        useTcp: Boolean,
        preparedOptions: PreparedSoftEtherOptions,
        attemptKey: Long?,
    ) {
        val vpnIntent = VpnService.prepare(context)
        if (vpnIntent != null) {
            Log.w(TAG, "VPN permission not granted; cannot connect in background")
            throw AutoModeController.VpnPermissionMissingException()
        }

        val isUdpOnly = conn.isUdpOnly
        // serverPort is the server's TCP listener port for EVERY transport.
        // The native stack uses it only for the TCP connect and the login
        // PACK (ctx->port is read by transport_thread_tcp alone), and
        // SoftEther UDP accelerates over that same TCP control channel while
        // the UDP endpoint is learned from the server's Welcome PACK or the
        // NAT-T rendezvous. Passing seUdpPort here would put a UDP port — or
        // 0/UNKNOWN — into a TCP field. 0 = no TCP listener published.
        val serverPort = conn.seTcpPort
        val serverName = conn.getName(!useTcp, true)
        val useDomain = dataUtil.getUseDomainToConnect()
        val serverHost = if (useDomain) {
            conn.calculateHostName.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("SoftEther candidate has no usable hostname")
        } else {
            conn.ip?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("SoftEther candidate has no IP while domain dialing is disabled")
        }

        // Stage 2F-F.28AL-AUTOCONNECT-BUG-FIX (BUG 3): plumb the user's
        // per-attempt timeout into the native connect so the parallel race is
        // bounded by the same user setting the controller waits on (D-1 below
        // makes the native side strictly shorter, not identical).
        //
        // AutoModeEngine already reads this exact setting for the controller's
        // `attemptTimeoutMs` (`du.getAutoModeTimeoutSeconds() * 1000`); reading
        // the same Settings source here keeps ONE source of truth (the
        // preference) without widening the ConnectionAdapter.connect()
        // signature — which would ripple into every test double. The native
        // side consumes it via ConnectionController `client.setTimeout(
        // config.connectTimeoutMs)`; without this the race kept its 30000 ms
        // default and ignored the user's setting entirely.
        //
        // Two-layer fix with the Kotlin-side bound in awaitArmedTunnel():
        //   layer 1 (here)      — native race timeout (connection-level, 80 %)
        //   layer 2 (FIX 2)     — armed select timeout (coroutine-level, 100 %)
        val attemptTimeoutMs = dataUtil.getAutoModeTimeoutSeconds().toLong() * 1000

        // AUTOCONNECT-AUDIT D-1: hand the native connect a budget STRICTLY SMALLER than
        // the wait the controller performs.
        //
        // Both layers used to use the identical figure, so the two deadlines coincided
        // and the outcome was decided by whichever timer fired first: on the 2026-10-17
        // run the native exit and the controller's give-up landed 27 ms apart. With the
        // native verdict due first, an unresponsive server is reported as a native
        // failure — and the process-wide slot is released — BEFORE the controller
        // rotates, instead of the rotation immediately running into NATIVE_BUSY.
        //
        // Nothing that could have succeeded is lost: an attempt that cannot finish its
        // handshake within 80 % of the window could not have produced a verified tunnel
        // inside the full window either. The remaining 20 % is what the teardown and the
        // verdict's trip back to the adapter need.
        val nativeConnectTimeoutMs =
            (attemptTimeoutMs * NATIVE_TIMEOUT_FRACTION_NUM / NATIVE_TIMEOUT_FRACTION_DEN)
                .coerceAtLeast(MIN_NATIVE_CONNECT_TIMEOUT_MS)

        val dnsServers = resolveDnsServers()
        val config = ConnectionConfig(
            serverHost = serverHost,
            serverPort = serverPort,
            username = "vpn",
            password = "vpn",
            virtualHub = "vpngate",
            sessionName = serverName,
            localAddress = "10.21.0.2",
            prefixLength = 19,
            dnsServer = dnsServers.primary,
            secondaryDnsServer = dnsServers.secondary,
            routes = listOf(Route("0.0.0.0", 0)),
            mtu = 1500,
            useTcp = useTcp,
            udpPort = conn.seUdpPort,
            udpOnly = isUdpOnly,
            connectTimeoutMs = nativeConnectTimeoutMs.toInt(),
            clientProductName = "VPN Gate Connector Pro",
            clientVersion = BuildConfig.VERSION_NAME,
            clientBuild = BuildConfig.VERSION_CODE,
            maxConnections = dataUtil.getSoftEtherMaxConnections(),
            excludedApps = preparedOptions.excludedAppPackages,
            splitRoutingEnabled = preparedOptions.splitRoutingEnabled,
            bypassRoutes = preparedOptions.bypassRoutes,
        )
        SoftEtherVpnService.notificationTargetActivity =
            vn.unlimit.vpngate.activities.MainActivity::class.java
        val ownerToken = java.util.UUID.randomUUID().toString()
        val intent = Intent(context, SoftEtherVpnService::class.java).apply {
            action = SoftEtherVpnService.ACTION_CONNECT
            putExtra(SoftEtherVpnService.EXTRA_CONFIG, config)
            putExtra(SoftEtherVpnService.EXTRA_SESSION_OWNER_TOKEN, ownerToken)
            putExtra(SoftEtherVpnService.EXTRA_AUTO_MODE_ATTEMPT_KEY, attemptKey ?: 0L)
            putExtra(SoftEtherVpnService.EXTRA_AUTO_MODE_PROTOCOL, if (useTcp) AutoModeProtocol.SOFTETHER_TCP.name else AutoModeProtocol.SOFTETHER_UDP.name)
        }
        // The token is provisional until Android accepts the start dispatch. Never
        // leave a failed dispatch published as the adapter's current service owner.
        recordEngineDispatch(if (useTcp) AutoModeProtocol.SOFTETHER_TCP else AutoModeProtocol.SOFTETHER_UDP, ownerToken)
        try {
            startForegroundCompatible(intent, SoftEtherVpnService::class.java)
            softEtherSessionOwnerToken = ownerToken
        } catch (failure: Throwable) {
            retireUndispatchedOwner(if (useTcp) AutoModeProtocol.SOFTETHER_TCP else AutoModeProtocol.SOFTETHER_UDP, ownerToken)
            if (softEtherSessionOwnerToken == ownerToken) softEtherSessionOwnerToken = null
            throw failure
        }
        GlobalVpnTracker.reportConnecting("SoftEther", conn.hostName, conn.ip)

        dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, !useTcp)
        dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_SOFTETHER_USE_UDP, !useTcp)
        dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "softether")
        dataUtil.lastVPNConnection = conn
    }

    /**
     * Parses the cached OpenVPN profile off Main. The returned action is invoked
     * only after the caller has switched to Main, keeping service/UI mutations
     * on their existing dispatcher while removing profile parsing from the UI.
     */
    private suspend fun prepareOpenVpnLaunch(
        conn: VPNGateConnection,
        useUdp: Boolean,
        excludedApps: List<ExcludedApp>?,
        bypassCidrs: List<String>,
        attemptKey: Long?,
    ): (() -> Unit)? {
        // Auto Mode is cache-only for OpenVPN: profile acquisition belongs to
        // the explicit/manual connection flow. Never download a profile here.
        val data = conn.getOpenVpnConfigDataString(useUdp)
        if (data.isNullOrEmpty()) return null

        val profile = try {
            val cp = ConfigParser()
            cp.parseConfig(InputStreamReader(ByteArrayInputStream(data.toByteArray())))
            cp.convertProfile()
        } catch (e: Exception) {
            Log.e(TAG, "OpenVPN profile parsing failed", e)
            throw e
        }

        try {
            if (profile.mServerIdentityWarning) {
                Log.w(TAG, "SEC-F5: OpenVPN profile has no server identity verification")
            }
            profile.mName = conn.getName(useUdp)
            // v1.0.88: same repair as the manual path in DetailActivity — a
            // VPN Gate profile is certificate-only until `auth-user-pass` is
            // enabled, and a certificate-only profile is rejected with
            // AUTH_FAILED before tun0 exists.
            if (OpenVpnAuthDefaults.applyIfMissing(profile)) {
                Log.i(TAG, "Enabled VPN Gate user/password auth for ${conn.hostName}")
            }
            profile.mCompatMode = App.VPN_PROFILE_COMPAT_MODE_24X
            OpenVPNService.setSplitRoutingBypassCidrs(bypassCidrs)
            vn.unlimit.vpngate.utils.ExcludeAppsManager(context).configureSplitTunneling(profile, excludedApps)
            profile.mOverrideDNS = true
            val dnsServers = resolveDnsServers()
            profile.mDNS1 = dnsServers.primary
            profile.mDNS2 = dnsServers.secondary

            // ProfileManager.setTemporaryProfile serializes and writes the
            // encrypted .ovpn profile to app-private storage. It is disk I/O,
            // not a service/UI operation, so keep it off the Main looper.
            withContext(Dispatchers.IO) {
                ProfileManager.setTemporaryProfile(context, profile)
            }
        } catch (e: Exception) {
            // A local profile preparation/storage failure is not a remote-server
            // timeout. Fail before entering the Main-thread service launch.
            Log.e(TAG, "OpenVPN profile preparation failed", e)
            throw e
        }

        // The only work left for Main is starting the Android VPN service and
        // publishing connection state after the start request is accepted.
        return {
            try {
                openVpnSessionOwnerToken = null
                openVpnSessionOwnerToken =
                    VPNLaunchHelper.startOpenVpnWithOwner(profile, context, null, true, attemptKey ?: 0L, if (useUdp) AutoModeProtocol.OPENVPN_UDP.name else AutoModeProtocol.OPENVPN_TCP.name)
                if (openVpnSessionOwnerToken.isNullOrBlank()) {
                    throw IllegalStateException("OpenVPN launch did not return a session owner token")
                }
                recordEngineDispatch(if (useUdp) AutoModeProtocol.OPENVPN_UDP else AutoModeProtocol.OPENVPN_TCP, openVpnSessionOwnerToken!!)
                GlobalVpnTracker.reportConnecting("OpenVPN", conn.hostName, conn.ip)
                dataUtil.setBooleanSetting(DataUtil.LAST_CONNECT_USE_UDP, useUdp)
                dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "openvpn")
                dataUtil.lastVPNConnection = conn
            } catch (e: Exception) {
                retireUndispatchedOwner(if (useUdp) AutoModeProtocol.OPENVPN_UDP else AutoModeProtocol.OPENVPN_TCP, openVpnSessionOwnerToken)
                // This is a local launch failure, not a remote-server timeout.
                Log.e(TAG, "OpenVPN service launch failed", e)
                throw e
            }
        }
    }

    private fun connectOpenVpn(
        conn: VPNGateConnection,
        useUdp: Boolean,
        preparedLaunch: (() -> Unit)?,
    ) {
        if (VpnService.prepare(context) != null) {
            Log.w(TAG, "VPN permission not granted; cannot connect in background")
            throw AutoModeController.VpnPermissionMissingException()
        }
        if (preparedLaunch == null) {
            // Preserve the distinct MISSING_CONFIG outcome: no tunnel was started,
            // so the controller must not spend the attempt timeout or tear one down.
            lastMissingConfig = true
            Log.w(
                TAG,
                "No OpenVPN config payload for ${conn.hostName} " +
                    "(useUdp=$useUdp); reporting MISSING_CONFIG instead of waiting",
            )
            return
        }
        preparedLaunch.invoke()
    }

    private fun connectSstp(
        conn: VPNGateConnection,
        resolvedAddress: String? = null,
        bypassCidrs: List<String>,
        attemptKey: Long?,
    ) {
        if (VpnService.prepare(context) != null) {
            Log.w(TAG, "VPN permission not granted; cannot connect in background")
            throw AutoModeController.VpnPermissionMissingException()
        }
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        prefs.edit()
            .putString(OscPrefKey.HOME_HOSTNAME.toString(), conn.calculateHostName)
            .putString(OscPrefKey.HOME_COUNTRY.toString(), conn.countryShort?.uppercase() ?: "")
            .putString(OscPrefKey.HOME_USERNAME.toString(), "vpn")
            .putString(OscPrefKey.HOME_PASSWORD.toString(), "vpn")
            .putString(OscPrefKey.SSL_PORT.toString(), conn.sstpConnectPort.toString())
            // v1.0.87: written on EVERY SSTP connect, including the empty value,
            // so a stale address from a previous server can never be dialled.
            .putString(OscPrefKey.HOME_HOSTNAME_IP.toString(), resolvedAddress.orEmpty())
            .putStringSet(OscPrefKey.ROUTE_EXCLUDED_APPS.toString(), emptySet())
            .apply()
        SstpVpnService.setSplitRoutingBypassCidrs(bypassCidrs)
        SstpVpnService.notificationTargetActivity =
            vn.unlimit.vpngate.activities.MainActivity::class.java
        NotificationPolicy.applyNotificationPreferences(dataUtil, context)
        val ownerToken = java.util.UUID.randomUUID().toString()
        val intent = Intent(context, SstpVpnService::class.java).setAction(ACTION_VPN_CONNECT).apply {
            putExtra(SstpVpnService.EXTRA_SESSION_OWNER_TOKEN, ownerToken)
            putExtra(SstpVpnService.EXTRA_AUTO_MODE_ATTEMPT_KEY, attemptKey ?: 0L)
            putExtra(SstpVpnService.EXTRA_AUTO_MODE_PROTOCOL, AutoModeProtocol.MS_SSTP.name)
        }
        // As with SoftEther, publish only after the start command has been
        // accepted by Android; a thrown dispatch must not leave a phantom owner.
        recordEngineDispatch(AutoModeProtocol.MS_SSTP, ownerToken)
        try {
            startForegroundCompatible(intent, SstpVpnService::class.java)
            sstpSessionOwnerToken = ownerToken
        } catch (failure: Throwable) {
            retireUndispatchedOwner(AutoModeProtocol.MS_SSTP, ownerToken)
            if (sstpSessionOwnerToken == ownerToken) sstpSessionOwnerToken = null
            throw failure
        }
        GlobalVpnTracker.reportConnecting("SSTP", conn.hostName, conn.ip)
        dataUtil.setStringSetting(DataUtil.LAST_CONNECT_METHOD, "sstp")
        dataUtil.lastVPNConnection = conn
    }

    private fun startService(
        action: String,
        service: Class<*>,
        teardownAttemptId: Int = 0,
        expectedSoftEtherOwnerToken: String? = null,
        expectedSstpOwnerToken: String? = null,
        expectedOpenVpnOwnerToken: String? = null,
    ) {
        val intent = Intent(context, service).setAction(action)
        if (service == SoftEtherVpnService::class.java &&
            action == SoftEtherVpnService.ACTION_DISCONNECT
        ) {
            if (expectedSoftEtherOwnerToken.isNullOrBlank()) {
                Log.w(TAG, "Skipping SoftEther teardown without the attempt's owner token")
                return
            }
            intent.putExtra(
                SoftEtherVpnService.EXTRA_EXPECTED_SESSION_OWNER_TOKEN,
                expectedSoftEtherOwnerToken,
            )
        }
        if (service == SstpVpnService::class.java && action == ACTION_VPN_DISCONNECT) {
            if (expectedSstpOwnerToken.isNullOrBlank()) {
                Log.w(TAG, "Skipping SSTP teardown without the attempt's owner token")
                return
            }
            intent.putExtra(
                SstpVpnService.EXTRA_EXPECTED_SESSION_OWNER_TOKEN,
                expectedSstpOwnerToken,
            )
        }
        if (service == OpenVPNService::class.java && action == OpenVPNService.DISCONNECT_VPN) {
            if (expectedOpenVpnOwnerToken.isNullOrBlank()) {
                Log.w(TAG, "Skipping OpenVPN teardown without the attempt's owner token")
                return
            }
            intent.putExtra(
                OpenVPNService.EXTRA_EXPECTED_SESSION_OWNER_TOKEN,
                expectedOpenVpnOwnerToken,
            )
        }
        // Stage 2F-F.28AD-B: stamp the teardown identity onto the request, so the service
        // reports the teardown this caller is waiting for rather than allocating a second,
        // different identity. Only a positive id is stamped; other callers are unaffected.
        if (teardownAttemptId > 0) {
            intent.putExtra(
                SoftEtherVpnService.EXTRA_TEARDOWN_ATTEMPT_ID,
                teardownAttemptId,
            )
        }
        // A DISCONNECT intent makes each service stop itself without ever
        // calling startForeground(). Sending that through
        // startForegroundService() on Android O+ therefore trips
        // ForegroundServiceDidNotStartInTimeException and kills the app — and
        // this path runs on every failed server attempt, not only a manual
        // disconnect. Teardown intents are plain background work, so a normal
        // start is both correct and sufficient.
        val isTeardown = action == SoftEtherVpnService.ACTION_DISCONNECT ||
                action == OpenVPNService.DISCONNECT_VPN ||
                action == ACTION_VPN_DISCONNECT
        if (isTeardown || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // BLOCK v1.0.80: on Android 12+ this throws
            // BackgroundServiceStartNotAllowedException when the app is in the
            // background — recorded in the device dropbox (2026-11-01 07:26, the
            // app backgrounded overnight while Auto Mode tried to dispatch a
            // teardown). A stop is background-safe, and both VPN services run
            // their full teardown in onDestroy(), so stopService() is the
            // correct fallback: the disconnect still happens.
            try {
                context.startService(intent)
            } catch (e: IllegalStateException) {
                Log.w(
                    TAG,
                    "background startService refused; falling back to stopService (${e.message})",
                )
                if ((service == SoftEtherVpnService::class.java &&
                        !expectedSoftEtherOwnerToken.isNullOrBlank()) ||
                    (service == SstpVpnService::class.java &&
                        !expectedSstpOwnerToken.isNullOrBlank()) ||
                    (service == OpenVPNService::class.java &&
                        !expectedOpenVpnOwnerToken.isNullOrBlank())
                ) {
                    // stopService() bypasses the service's owner-token admission guard.
                    // Fail closed rather than allowing stale cleanup to kill a replacement.
                    Log.e(TAG, "Not using stopService fallback for owner-scoped VPN teardown")
                } else {
                    try {
                        context.stopService(intent)
                    } catch (inner: Exception) {
                        Log.e(TAG, "stopService fallback also failed", inner)
                    }
                }
            }
        } else {
            startForegroundCompatible(intent, service)
        }
    }

    private fun startForegroundCompatible(intent: Intent, service: Class<*>) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    private fun resolveDnsServers() = VpnDnsConfig.resolve(
        useCustomDns = dataUtil.getBooleanSetting(DataUtil.USE_CUSTOM_DNS, false),
        customPrimary = dataUtil.getStringSetting(DataUtil.CUSTOM_DNS_IP_1, "9.9.9.9"),
        customSecondary = dataUtil.getStringSetting(DataUtil.CUSTOM_DNS_IP_2, "149.112.112.112"),
    )
}

/**
 * v1.0.53 (§1.6.45) TASK B.6: what one Auto Connect attempt outcome *means*, for the
 * developer log.
 *
 * The names describe a cause, not a state, because the point of the line is to let a
 * device log be read without the controller's internal vocabulary. The mapping is
 * deliberately lossy in exactly one place — see
 * [AndroidConnectionAdapter.logClassification] for why the stack's finer distinctions
 * (refused port / TLS / protocol / auth) cannot be recovered at this seam.
 */
internal enum class AutoConnectAttemptClass {
    /** A verified tunnel came up. */
    CONNECTED,

    /**
     * The START was refused: this application's own previous native operation still
     * held the process-wide slot, so the server was never contacted. Says nothing
     * about the endpoint.
     */
    REFUSED_START,

    /**
     * The budget expired with no verdict. A silent or filtered endpoint looks exactly
     * like a dead one, so this is "no answer", not "proven dead".
     */
    TIMEOUT_NO_VERDICT,

    /**
     * The stack delivered a terminal failure: refused port, rejected TLS handshake,
     * an answer to the VPNCONNECT watermark that is not a SoftEther Hello, or an auth
     * rejection. These are one class here because the watcher does not forward the
     * stack's message to this seam.
     */
    ENDPOINT_REJECTED,

    /** Local OpenVPN transport-protection failure; not evidence against the endpoint. */
    LOCAL_FAILURE,

    /** SSTP terminated without enough evidence to attribute failure to the endpoint. */
    UNATTRIBUTED_FAILURE,

    /**
     * The protocol had no data to dial (an OpenVPN server with no `.ovpn` bytes).
     * A defect in the data, never in the endpoint.
     */
    MISSING_CONFIG,
}

/** The one mapping from an armed outcome to its logged class. Pure and exhaustive. */
internal fun classifyAttempt(
    outcome: AutoModeController.AttemptOutcome,
): AutoConnectAttemptClass = when (outcome) {
    AutoModeController.AttemptOutcome.TUNNEL_UP -> AutoConnectAttemptClass.CONNECTED
    AutoModeController.AttemptOutcome.NATIVE_BUSY -> AutoConnectAttemptClass.REFUSED_START
    AutoModeController.AttemptOutcome.TIMED_OUT -> AutoConnectAttemptClass.TIMEOUT_NO_VERDICT
    AutoModeController.AttemptOutcome.NATIVE_ERROR -> AutoConnectAttemptClass.ENDPOINT_REJECTED
    AutoModeController.AttemptOutcome.LOCAL_ERROR -> AutoConnectAttemptClass.LOCAL_FAILURE
    AutoModeController.AttemptOutcome.UNATTRIBUTED_ERROR -> AutoConnectAttemptClass.UNATTRIBUTED_FAILURE
    AutoModeController.AttemptOutcome.MISSING_CONFIG -> AutoConnectAttemptClass.MISSING_CONFIG
}


/**
 * Resolve callbacks captured for one armed Auto Mode attempt.
 *
 * A terminal failure or native admission refusal must not be hidden by a
 * CONNECTED signal that was replayed synchronously while arming the watcher.
 * Failure takes precedence over refusal, and both take precedence over UP.
 */
internal fun resolveArmedAttemptOutcome(
    tunnelUp: Boolean,
    terminalFailure: Boolean,
    nativeBusyRefusal: Boolean,
    localFailure: Boolean = false,
    unattributedFailure: Boolean = false,
): AutoModeController.AttemptOutcome = when {
    localFailure -> AutoModeController.AttemptOutcome.LOCAL_ERROR
    unattributedFailure -> AutoModeController.AttemptOutcome.UNATTRIBUTED_ERROR
    terminalFailure -> AutoModeController.AttemptOutcome.NATIVE_ERROR
    nativeBusyRefusal -> AutoModeController.AttemptOutcome.NATIVE_BUSY
    tunnelUp -> AutoModeController.AttemptOutcome.TUNNEL_UP
    else -> AutoModeController.AttemptOutcome.TIMED_OUT
}
