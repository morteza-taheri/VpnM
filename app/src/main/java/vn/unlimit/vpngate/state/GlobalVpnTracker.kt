package vn.unlimit.vpngate.state

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Process
import android.os.Looper
import android.util.Log
import de.blinkt.openvpn.core.ConnectionStatus
import de.blinkt.openvpn.core.VpnStatus
import de.blinkt.openvpn.core.VpnStatus.IdentityStateListener
import de.blinkt.openvpn.core.OpenVPNService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import vn.unlimit.softether.SoftEtherVpnService
import vn.unlimit.softether.TunnelHealth
import kittoku.osc.service.SstpVpnService
import kittoku.osc.service.ACTION_VPN_DISCONNECT
import vn.unlimit.routing.SessionEventIdentity
import vn.unlimit.vpngate.automode.TunnelStateWatcher

/**
 * A delayed OS VPN-network loss may only disconnect the exact service owner
 * that was published when the loss was confirmed. Protocol display labels
 * are mapped to stable engine keys and cross-checked against the immutable
 * session identity; unknown or mismatched identities fail closed.
 */
internal data class OwnedVpnDisconnectTarget(
    val engineKey: String,
    val ownerToken: String,
)

internal fun resolveOwnedVpnDisconnectTarget(
    protocol: String?,
    identity: SessionEventIdentity?,
): OwnedVpnDisconnectTarget? {
    val expectedEngine = when (protocol) {
        "SoftEther" -> "softether"
        "OpenVPN" -> "openvpn"
        "SSTP" -> "sstp"
        else -> return null
    }
    if (identity == null || identity.engineKey != expectedEngine) return null
    return OwnedVpnDisconnectTarget(expectedEngine, identity.ownerToken)
}

private fun dispatchOwnedVpnDisconnect(context: Context, lostSession: GlobalVpnState) {
    val target = resolveOwnedVpnDisconnectTarget(lostSession.protocol, lostSession.sessionIdentity)
    if (target == null) {
        Log.w(
            "GlobalVpnTracker",
            "Not dispatching service disconnect: missing or mismatched session identity " +
                "(protocol=${lostSession.protocol})",
        )
        return
    }
    val intent = when (target.engineKey) {
        "softether" -> Intent(context, SoftEtherVpnService::class.java).apply {
            action = SoftEtherVpnService.ACTION_DISCONNECT
            putExtra(SoftEtherVpnService.EXTRA_EXPECTED_SESSION_OWNER_TOKEN, target.ownerToken)
        }
        "openvpn" -> Intent(context, OpenVPNService::class.java).apply {
            action = OpenVPNService.DISCONNECT_VPN
            putExtra(OpenVPNService.EXTRA_EXPECTED_SESSION_OWNER_TOKEN, target.ownerToken)
        }
        "sstp" -> Intent(context, SstpVpnService::class.java).apply {
            action = ACTION_VPN_DISCONNECT
            putExtra(SstpVpnService.EXTRA_EXPECTED_SESSION_OWNER_TOKEN, target.ownerToken)
        }
        else -> return
    }
    runCatching { context.startService(intent) }
        .onFailure { Log.e("GlobalVpnTracker", "Owner-scoped VPN disconnect dispatch failed", it) }
}

/**
 * High-level connection states across all VPN protocols.
 *
 * This is the app-wide single source of truth for "is there a tunnel right
 * now". Every producer (VPN services, Auto Connect, the UI) reports into
 * [GlobalVpnTracker] and every consumer reads from it, so the service, Auto
 * Mode and the UI can never disagree about the connection.
 */
enum class VpnConnectionStatus {
    DISCONNECTED,
    CONNECTING,

    /** A tunnel was verified as up. Never set merely because Connect was pressed. */
    CONNECTED,

    /** A teardown is in progress; the tunnel is not usable yet but not gone either. */
    DISCONNECTING,
    ERROR;

    /**
     * True while a connection attempt is in flight. Auto Connect uses this to
     * refuse a duplicate connection instead of dialling a second server.
     *
     * Deliberately EXCLUDES [CONNECTED]: this property answers "is a
     * transition in progress", which is a narrower question than "is a tunnel
     * up". Callers that must also refuse an already-established tunnel need
     * [isActiveOrBusy]. See v1.0.32 BUG-A below.
     */
    val isBusy: Boolean get() = this == CONNECTING || this == DISCONNECTING

    /**
     * True when a tunnel is up **or** a transition is in flight — i.e. this
     * process already owns (or is acquiring/releasing) a VPN session.
     *
     * v1.0.32 (AUTOCONNECT-FIX-2, BUG-A): [isBusy] answers only the second
     * half of that question. The v1.0.31 D-4 refusal guard was wired to
     * [isBusy], so a manual tunnel that had *finished* connecting —
     * status [CONNECTED], the single most common shape of the hazard it was
     * written for — was invisible to it. Device evidence
     * (DEVICE_VERIFY_AUTOCONNECT_FIX_REPORT.md §5): with a manual OpenVPN
     * tunnel up and Auto Mode `Disconnected`, pressing the button started a
     * full run (`[AUTO] Started`, `[AUTO] Trying #1`) instead of logging
     * `start refused`, and the run then tore the manual tunnel down.
     *
     * [DISCONNECTING] is included because a half-closed tunnel is not free to
     * take over either: a new native attempt would race the teardown.
     * [ERROR] and [DISCONNECTED] are excluded — nothing is owned in either.
     */
    val isActiveOrBusy: Boolean
        get() = this == CONNECTED || this == CONNECTING || this == DISCONNECTING
}

/**
 * Global snapshot of the current active VPN connection in the application.
 */
data class GlobalVpnState(
    val status: VpnConnectionStatus = VpnConnectionStatus.DISCONNECTED,
    val protocol: String? = null,
    val serverHost: String? = null,
    val serverIp: String? = null,
    val assignedIp: String? = null,
    val errorMessage: String? = null,
    val sessionIdentity: SessionEventIdentity? = null,
)

// ─────────────────────────────────────────────────────────────────────
// A-3 (v1.0.11 audit §3.3): protocol reconciliation.
//
// PROBLEM. `GlobalVpnState` is a single slot, but two stacks publish into it.
// Every terminal branch therefore guarded itself with
// `if (_vpnState.value.protocol == "<me>")`, i.e. it *dropped* the event
// whenever some other protocol happened to own the slot. Dropping is only half
// right: it does suppress a stale teardown from the loser, but it also means a
// teardown from the stack that IS published can be thrown away after a second
// stack overwrote the slot, and it gives no answer at all when two stacks are
// legitimately live. The audit's requirement is to reconcile instead:
//
//   * a DISCONNECTED/ERROR for stack X clears any stale CONNECTED from X;
//   * it must not touch stack Y — in particular it must not publish a
//     DISCONNECTED that says "no tunnel" while Y is still up ("do not clobber
//     Y").
//
// DESIGN. The decision is a pure function over plain data
// ([VpnStackReport] / [GlobalVpnState] carry no Android types), so it is
// unit-testable on the JVM. `GlobalVpnTracker` itself cannot be class-loaded
// in a plain JVM test — its initializer needs `Handler(Looper.getMainLooper())`
// — so the state machine is deliberately NOT inside the `object`. The tracker
// owns the live-stack list and only applies the verdict.
//
// A stack is keyed by its protocol name ("SoftEther", "OpenVPN", "SSTP"):
// Android permits only one app VPN at a time, so the protocol *is* the stack's
// identity. The reconciliation never invents a protocol: an event that arrives
// without one cannot be attributed and is left to the caller's own default.
// ─────────────────────────────────────────────────────────────────────

/**
 * One live stack as seen by the reconciliation ledger.
 *
 * Identity fields are merged from the events that stack published, so a
 * survivor republished after another stack's teardown carries **its own**
 * last-known server/assigned address, not whatever the other stack happened
 * to leave in the shared slot.
 */
internal data class VpnStackReport(
    val protocol: String,
    val serverHost: String? = null,
    val serverIp: String? = null,
    val assignedIp: String? = null,
    val sessionIdentity: SessionEventIdentity? = null,
)

/** A stack's state transition as handed to [VpnStackLedger.reconcile]. */
internal data class VpnStackEvent(
    val status: VpnConnectionStatus,
    val protocol: String?,
    val serverHost: String? = null,
    val serverIp: String? = null,
    val assignedIp: String? = null,
    val errorMessage: String? = null,
    val sessionIdentity: SessionEventIdentity? = null,
)

/**
 * Verdict of one [VpnStackLedger.reconcile] call.
 *
 * @param live the ledger after folding the event in — the caller replaces its
 *   copy with this.
 * @param publish the state to publish, or `null` to leave the currently
 *   published state untouched (a stale event from a stack that owns nothing).
 */
internal data class VpnStackReconciliation(
    val live: List<VpnStackReport>,
    val publish: GlobalVpnState?,
)

/**
 * The A-3 decision, as a pure fold: `(ledger, current, event) -> verdict`.
 *
 * Stateless on purpose — the ledger is passed in and returned, so the same
 * call is trivially reproducible in a test and cannot leak between tests.
 */
internal object VpnStackLedger {

    fun reconcile(
        live: List<VpnStackReport>,
        current: GlobalVpnState,
        event: VpnStackEvent,
    ): VpnStackReconciliation {
        val key = event.protocol
            // Unattributable (the caller passed no protocol and the published
            // state carries none): nothing to reconcile against.
            ?: return VpnStackReconciliation(live, null)

        // Listener replay and delayed callbacks can arrive after a newer
        // generation has already published. Generation is monotonic per engine
        // service, so an older event must not overwrite even CONNECTING state.
        val currentIdentity = current.sessionIdentity
        val eventIdentity = event.sessionIdentity
        if (currentIdentity != null &&
            eventIdentity != null &&
            currentIdentity.engineKey == eventIdentity.engineKey &&
            eventIdentity.generation < currentIdentity.generation
        ) {
            return VpnStackReconciliation(live, null)
        }

        return when (event.status) {
            VpnConnectionStatus.CONNECTED -> {
                // A verified tunnel becomes (or refreshes) a live stack and
                // takes the slot — last writer wins, exactly as before A-3.
                val previous = live.lastOrNull { it.protocol == key }
                // An identity-owned stack cannot be replaced by an identity-less
                // CONNECTED report: retaining the old identity would let its late
                // terminal event masquerade as the replacement's own teardown.
                if (previous?.sessionIdentity != null && event.sessionIdentity == null) {
                    return VpnStackReconciliation(live, null)
                }
                val refreshed = VpnStackReport(
                    protocol = key,
                    serverHost = event.serverHost ?: previous?.serverHost,
                    serverIp = event.serverIp ?: previous?.serverIp,
                    assignedIp = event.assignedIp ?: previous?.assignedIp,
                    sessionIdentity = event.sessionIdentity ?: previous?.sessionIdentity,
                )
                VpnStackReconciliation(
                    live = live.filterNot { it.protocol == key } + refreshed,
                    publish = GlobalVpnState(
                        status = VpnConnectionStatus.CONNECTED,
                        protocol = key,
                        serverHost = refreshed.serverHost,
                        serverIp = refreshed.serverIp,
                        assignedIp = refreshed.assignedIp,
                        errorMessage = null,
                        sessionIdentity = refreshed.sessionIdentity,
                    ),
                )
            }

            // Not stack-lifetime events: an attempt is in flight or being torn
            // down, so the stack stays live and the caller's identity is
            // published verbatim — the pre-A-3 behaviour, unchanged.
            VpnConnectionStatus.CONNECTING,
            VpnConnectionStatus.DISCONNECTING -> {
                // An identity-bearing CONNECTING event means the engine has
                // admitted a replacement session. Retire the prior identity
                // for that same engine slot now; otherwise a failed B attempt
                // leaves A falsely recorded as live after A was torn down.
                val previous = live.lastOrNull { it.protocol == key }
                val nextLive = if (
                    event.status == VpnConnectionStatus.CONNECTING &&
                    previous?.sessionIdentity != null &&
                    event.sessionIdentity != null &&
                    previous.sessionIdentity != event.sessionIdentity
                ) {
                    live.filterNot { it.protocol == key }
                } else {
                    live
                }
                VpnStackReconciliation(
                    live = nextLive,
                    publish = GlobalVpnState(
                        status = event.status,
                        protocol = key,
                        serverHost = event.serverHost ?: current.serverHost,
                        serverIp = event.serverIp ?: current.serverIp,
                        assignedIp = event.assignedIp ?: current.assignedIp,
                        errorMessage = event.errorMessage,
                        sessionIdentity = event.sessionIdentity
                            ?: current.sessionIdentity.takeIf { current.protocol == key },
                    ),
                )
            }

            VpnConnectionStatus.DISCONNECTED,
            VpnConnectionStatus.ERROR -> {
                val currentStack = live.lastOrNull { it.protocol == key }
                // Once a stack has published an identity, a terminal event must
                // prove that it belongs to that exact session. Missing or stale
                // identities are bookkeeping no-ops and cannot retire its replacement.
                if (currentStack?.sessionIdentity != null &&
                    currentStack.sessionIdentity != event.sessionIdentity
                ) {
                    return VpnStackReconciliation(live, null)
                }
                if (current.protocol == key && current.sessionIdentity != null &&
                    current.sessionIdentity != event.sessionIdentity
                ) {
                    return VpnStackReconciliation(live, null)
                }
                val nextLive = live.filterNot { it.protocol == key }
                val survivor = nextLive.lastOrNull()
                if (survivor != null) {
                    // X is gone but Y is still up. Publishing X's teardown here
                    // would assert "no tunnel" while a working one keeps
                    // running — the "do not clobber Y" the audit forbids — so Y
                    // is republished from its OWN recorded identity.
                    VpnStackReconciliation(
                        live = nextLive,
                        publish = GlobalVpnState(
                            status = VpnConnectionStatus.CONNECTED,
                            protocol = survivor.protocol,
                            serverHost = survivor.serverHost,
                            serverIp = survivor.serverIp,
                            assignedIp = survivor.assignedIp,
                            errorMessage = null,
                            sessionIdentity = survivor.sessionIdentity,
                        ),
                    )
                } else if (current.protocol == key) {
                    // Nothing else is live and the stack that went away is the
                    // one the UI is showing, so the teardown is published:
                    // identity preserved for ERROR, blanked for DISCONNECTED —
                    // exactly the pre-A-3 result for the single-stack case.
                    val blank = event.status == VpnConnectionStatus.DISCONNECTED
                    VpnStackReconciliation(
                        live = nextLive,
                        publish = GlobalVpnState(
                            status = event.status,
                            protocol = if (blank) null else current.protocol,
                            serverHost = if (blank) null else current.serverHost,
                            serverIp = if (blank) null else current.serverIp,
                            assignedIp = if (blank) null else current.assignedIp,
                            errorMessage = event.errorMessage,
                            sessionIdentity = event.sessionIdentity,
                        ),
                    )
                } else {
                    // A teardown from a stack that neither owns the published
                    // state nor left a survivor is stale by construction: the
                    // event is accounted for (X leaves the ledger) and the
                    // published state is left alone. Dropping the *publication*
                    // — not the bookkeeping — is the reconciliation.
                    VpnStackReconciliation(nextLive, null)
                }
            }
        }
    }
}

/**
 * App-wide centralized tracker for VPN connection states across
 * SoftEther, OpenVPN, and SSTP protocols.
 */
/**
 * Pure identity/generation ledger for overlapping VPN Network callbacks.
 *
 * Each distinct available network is retained until its own onLost arrives.
 * A delayed loss check is valid only while no newer availability/loss event
 * has changed the set, preventing stale checks from racing a handover.
 */
internal class TrackedVpnNetworks<T> {
    private val lock = Any()
    private val networks = LinkedHashSet<T>()
    private var generation = 0L

    fun onAvailable(network: T): Long = synchronized(lock) {
        networks.remove(network)
        networks.add(network)
        ++generation
    }

    fun onLost(network: T): Long? = synchronized(lock) {
        if (!networks.remove(network)) return@synchronized null
        ++generation
    }

    fun isCurrentGeneration(expected: Long): Boolean =
        synchronized(lock) { generation == expected }

    fun hasNetworks(): Boolean = synchronized(lock) { networks.isNotEmpty() }

    fun latest(): T? = synchronized(lock) { networks.lastOrNull() }
}

object GlobalVpnTracker : SoftEtherVpnService.StateListener, IdentityStateListener, SstpVpnService.SessionStateListener {

    private val _vpnState = MutableStateFlow(GlobalVpnState())
    val vpnState: StateFlow<GlobalVpnState> = _vpnState.asStateFlow()

    /**
     * A-3: the stacks currently believed to be up, oldest first.
     *
     * Written only from [updateState], which reads every producer's event on
     * whichever thread that producer runs on (service callbacks, OpenVPN's
     * listener, the SSTP session-event listener). CopyOnWriteArrayList keeps the
     * list itself consistent across those threads without a lock on the hot
     * path; the read-modify-write window is the same as the pre-A-3 code's.
     */
    private val liveStacks = java.util.concurrent.CopyOnWriteArrayList<VpnStackReport>()

    /**
     * SEC-F10: guards the *entire* reconcile -> clear -> republish -> anchor
     * sequence. CopyOnWriteArrayList keeps the list structurally safe but does
     * not make a read-modify-write atomic: two producers reconciling at once
     * could each snapshot the same ledger, then one clear+addAll would erase
     * the other's event. Every caller of updateState lands on different
     * threads (service callbacks / OpenVPN / SSTP), so the sequence is one
     * critical section.
     */
    private val stateLock = Any()

    val currentStatus: VpnConnectionStatus
        get() = _vpnState.value.status

    val isConnected: Boolean
        get() = _vpnState.value.status == VpnConnectionStatus.CONNECTED

    val isConnecting: Boolean
        get() = _vpnState.value.status == VpnConnectionStatus.CONNECTING

    /**
     * v1.0.41 (§1.6.34 / operator authorisation A2): wall-clock ms of the
     * transition **into** [VpnConnectionStatus.CONNECTED]; `0` while no
     * tunnel is up.
     *
     * Stamped only on the transition, not on every republish of a
     * CONNECTED state: the ledger republishes a surviving stack when the
     * other stack tears down, and re-stamping there would silently move
     * the anchor forward.
     *
     * **Not consumed by the routing decision.** [isTunnelUsableForRouting]
     * derives its grace window from "no RX observed yet and no recent
     * TUN EIO", which needs no start time. This field exists because it is
     * the correct anchor for a future *time-bounded* grace period and
     * because a device log wants to show how long a tunnel had been up
     * when the collector declined to use it. See §1.6.34 bullet 3.
     */
    @Volatile
    private var connectedAtMsValue: Long = 0L

    /**
     * v1.0.41 (§1.6.34 / A2): when the current CONNECTED state began.
     *
     * `internal` rather than `private` because the diagnostic consumer
     * lives in `VpnServerRepository`, the same module. A `0` return means
     * "no tunnel is currently connected", which is also what a JVM test
     * sees without any Android runtime.
     */
    internal fun connectedAtMs(): Long = synchronized(stateLock) { connectedAtMsValue }

    private var isInitialized = false

    private var vpnNetworkCallback: ConnectivityManager.NetworkCallback? = null

    /**
     * R4b: the system VPN [Network] the watcher last saw, or null when there
     * is none.
     *
     * Before this field existed, `onAvailable`'s `network` argument was used
     * only for a log line and then dropped — the v1.0.11 audit recorded that
     * as the Axis B defect "the captured Network is discarded". It is now
     * retained purely so a collector request can be bound to it via
     * `network.socketFactory` (§7 Q2). Nothing else consumes it.
     *
     * Volatile because it is written from a ConnectivityManager callback
     * thread and read from the collector's IO dispatchers.
     */
    /**
     * Tracks every VPN Network delivered by ConnectivityManager, not just the
     * most recently available one. Multiple VPN transports can overlap during
     * handover; dropping the older identity would otherwise make its eventual
     * onLost event look stale and leave the published state stuck CONNECTED.
     */
    private val trackedVpnNetworks = TrackedVpnNetworks<Network>()

    private var appContext: Context? = null

    /**
     * Lazily built, NOT eagerly: this object's initializer runs on any first
     * reference, and `Looper.getMainLooper()` does not exist on a plain JVM.
     * Building it eagerly made *any* reference to `GlobalVpnTracker` from a
     * unit test fail class initialization — which is exactly what happened
     * when R4b's `VpnServerRepository` default routing started reading this
     * object, breaking 19 pre-existing repository tests. Nothing here is read
     * before `registerSystemVpnWatcher`, so laziness is free.
     */
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    // ─────────────────────────────────────────────────────────────────────
    // R4a (v1.0.11 audit §4.4 / §5.4): tunnel health counters.
    //
    // The audit established that the app had NO RX counter and NO TUN-EIO
    // counter, which made `isTunnelUsable()` — already decided in
    // SERVER_SOURCE_ARCHITECTURE.md §7 Q1 (USER-DIRECTED REQUIREMENT) —
    // NOT IMPLEMENTABLE. This lifts that blocker.
    //
    // Storage lives in the top-level `TunnelHealth` object (SoftEtherClient
    // module), NOT here: the TUN read loop that observes EIO lives in
    // SoftEtherClient, and `app → SoftEtherClient` is the only module
    // dependency direction (SoftEtherClient cannot see `app`). This class
    // delegates and keeps the public API.
    //
    // v1.0.41 (§1.6.34): the RX advance IS wired. R4b added
    // TunnelHealth.noteRxAdvance() at ConnectionController.kt:1157 — one
    // call per successfully-received batch — so [isTunnelUsable] reflects
    // real traffic and no longer reports false unconditionally. The note
    // that stood here from v1.0.11 to v1.0.40 ("Nothing calls
    // [noteRxAdvance]") was stale and is corrected in this revision.
    // [noteTunEio] is called from TunTerminal's EIO branch (R5).
    // ─────────────────────────────────────────────────────────────────────

    /** Process-wide monotonic RX counter (read-only snapshot). */
    fun rxCounter(): Long = TunnelHealth.rxCounter()

    /** Wall-clock ms of the most recent RX advance; 0 if never observed. */
    fun lastRxAdvanceAtMs(): Long = TunnelHealth.lastRxAdvanceAtMs()

    /** Process-wide monotonic TUN-EIO counter. */
    fun tunEioCount(): Long = TunnelHealth.tunEioCount()

    /** Wall-clock ms of the most recent TUN EIO; 0 if never observed. */
    fun lastEioAtMs(): Long = TunnelHealth.lastEioAtMs()

    /** Record one RX advance (increments the counter and stamps the clock). */
    fun noteRxAdvance() = TunnelHealth.noteRxAdvance()

    /** Record one TUN EIO read failure. */
    fun noteTunEio() = TunnelHealth.noteTunEio()

    /**
     * Whether the tunnel is *usable* (not merely CONNECTED).
     *
     * Implements `SERVER_SOURCE_ARCHITECTURE.md` §7 Q1 exactly: all three
     * of (a) state == CONNECTED, (b) an RX advance within
     * [TunnelHealth.RX_WINDOW_MS], (c) no TUN EIO within
     * [TunnelHealth.EIO_WINDOW_MS]. Any missing evidence
     * fails closed — an unobserved RX advance and a never-observed EIO both
     * read as "not usable", never as a false positive.
     *
     * The decision itself lives in [TunnelHealth.isUsable] as a pure function so
     * it can be unit-tested on the JVM; this method only supplies the two live
     * inputs (the tracked connection state and the current wall clock).
     */
    fun isTunnelUsable(): Boolean =
        TunnelHealth.isUsable(isConnected, System.currentTimeMillis())

    /**
     * v1.0.41 (§1.6.34): the traffic-path routing signal.
     *
     * [isTunnelUsable] requires an RX advance inside
     * [TunnelHealth.RX_WINDOW_MS]. Immediately after CONNECTED no frame has
     * been received yet, so the strict check reports `false` for a tunnel
     * that is in fact healthy — and reporting a freshly established tunnel as
     * unusable is a visible regression: it demotes the TUNNEL rung in
     * `VpnServerRepository.routeLadder` and sends the collector out on the
     * physical path for no reason. (Before v1.0.52 §1.6.44 the same window
     * also affected a user who had explicitly opted into the tunnel; that
     * opt-in is gone and the signal is now consumed only as a measurement.)
     * This wrapper therefore applies the strict check once traffic has been
     * observed, and a grace period before that.
     *
     * v1.0.88: steps 3-5 below are **SoftEther-only**. The RX/EIO counters are
     * fed by the SoftEther native stack and are never reset between sessions,
     * so consulting them for another protocol let a finished SoftEther session
     * declare a healthy OpenVPN tunnel unusable. See the inline comment in the
     * body.
     *
     * Decision order (fail-closed at every branch that lacks evidence):
     *   1. not connected → false
     *   2. no OS-bound VPN network → false
     *   3. [isTunnelUsable] → true (real traffic, no recent EIO)
     *   4. `rxCounter > 0` → false (traffic was observed, then stopped)
     *   5. a TUN EIO inside [TunnelHealth.EIO_WINDOW_MS] → false
     *   6. otherwise → true (grace: nothing observed yet, no EIO)
     *
     * Step 4 is what keeps the grace period from masking a tunnel that
     * came up, carried traffic, and then died: once the counter has moved
     * the grace branch is no longer reachable, so the only way back to
     * `true` is a fresh RX advance.
     *
     * The decision itself lives in the file-scope pure function
     * [routingUsableFromSignals] so it is unit-testable on the JVM without
     * class-loading this Android-dependent object.
     */
    fun isTunnelUsableForRouting(): Boolean {
        // v1.0.88 — the RX/EIO evidence is SOFTETHER evidence, so it may only
        // judge a SoftEther tunnel.
        //
        // `TunnelHealth` is fed exclusively by the SoftEther native stack
        // (`ConnectionController.noteRxAdvance`) and is never reset when a
        // session ends. It was nevertheless consulted for every protocol, so a
        // perfectly healthy OpenVPN or MS-SSTP tunnel was declared unusable
        // after any earlier SoftEther session in the same process:
        //
        //   isUsable      = false   (no SoftEther RX is arriving — correct)
        //   rxCounter     > 0       (left over from the previous session)
        //   -> step 4     -> false  (the OpenVPN tunnel is refused)
        //
        // and the collector fell back to PHYSICAL, i.e. the list was fetched
        // around the tunnel the user had just established. SSTP only escaped
        // this because a fresh process starts with rxCounter == 0.
        //
        // The evidence is kept exactly as it was for SoftEther, where it is
        // real and load-bearing (it is what stops the grace period from
        // masking a tunnel that came up, carried traffic and died).
        val stack = _vpnState.value.protocol
        val softEtherEvidence = softEtherHealthAppliesTo(stack)
        return routingUsableFromSignals(
            isConnected = isConnected,
            hasBoundNetwork = currentVpnNetwork() != null,
            isUsable = softEtherEvidence && isTunnelUsable(),
            rxCounter = if (softEtherEvidence) TunnelHealth.rxCounter() else 0L,
            lastEioAtMs = if (softEtherEvidence) TunnelHealth.lastEioAtMs() else 0L,
            nowMs = System.currentTimeMillis(),
        )
    }

    /**
     * v1.0.42 (§1.6.35 / F2): a process-wide reachability signal.
     *
     * Reads `ConnectivityManager.activeNetwork` — "is there ANY network at
     * all" — not "is the VPN usable". Auto Mode's run loop uses this to stop
     * cleanly when the user is offline, before any server is blamed.
     *
     * Requires a validated physical uplink (Wi-Fi, cellular, or Ethernet).
     * Captive portals and VPN-only network objects do not count as internet
     * access, so Auto Mode will wait rather than falsely dialing servers.
     *
     * `true` when the tracker has not been initialised (no `appContext`): an
     * unanswerable question must not block a user's run, and on a real device
     * the context is always set before any UI can reach Auto Mode. The same
     * applies if the system service is missing.
     */
    fun isAnyNetworkAvailable(): Boolean {
        val ctx = appContext ?: return true
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true

        // Auto Mode needs a validated physical uplink, not merely an active
        // Network object. In particular, a VPN transport must never make an
        // otherwise-offline device look online.
        return cm.allNetworks.any { network ->
            val capabilities = cm.getNetworkCapabilities(network) ?: return@any false
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        }
    }

    /** Exposed for the unit tests written for R4a. */
    internal fun resetHealthCountersForTest() = TunnelHealth.resetHealthCountersForTest()

    // ─────────────────────────────────────────────────────────────────────
    // R4b — collector transport binding inputs.
    //
    // Two accessors, both read-only views of state this class already owns.
    // Neither changes any state-machine behaviour: the first reports a
    // reference the watcher already captured, the second reports the user's
    // opt-in. They exist so `VpnServerRepository` can make its open-vs-VPN
    // decision without this class knowing the collector exists.
    // ─────────────────────────────────────────────────────────────────────

    /**
     * The system VPN [Network] the watcher last observed, or null.
     *
     * A caller uses `network.socketFactory` on it to bind one request
     * (`SERVER_SOURCE_ARCHITECTURE.md` §7 Q2). `bindProcessToNetwork()` is
     * never used: binding the whole process would make every other socket
     * in the app — including the tunnel's own control channel — depend on a
     * network that can disappear underneath it.
     */
    fun currentVpnNetwork(): Network? = trackedVpnNetworks.latest()

    // v1.0.52 (§1.6.44): `prefersVpnForCollector()` was REMOVED here, together
    // with the Settings switch, the DataUtil accessors and the `preferVpn`
    // routing input. Collector routing is now fully automatic — the ladder is
    // derived from the live health signals above plus the collector's own
    // bounded path memory (`VpnServerRepository.PathMemory`).
    //
    // The old preference key `vpn_always_prefer_vpn` is deliberately left in
    // place in SharedPreferences: nothing reads it any more, so a stale stored
    // value is inert. No migration or cleanup write is needed, and deleting a
    // key on upgrade would be a data change this phase does not require.

    /**
     * v1.0.45 (§1.6.38): the explicit PHYSICAL network — a NOT_VPN network with
     * INTERNET + VALIDATED capability, preferring Wi-Fi then cellular.
     *
     * Read-only. It is never a routing-decision input; the ladder only *binds*
     * a request to it ([boundToPhysicalNetwork]). Returns null when no such
     * network exists (airplane mode, or only a VPN is up).
     */
    fun currentPhysicalNetwork(): Network? {
        val ctx = appContext ?: return null
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        val candidates = cm.allNetworks.filter { net ->
            val caps = cm.getNetworkCapabilities(net) ?: return@filter false
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
        return candidates.firstOrNull { net ->
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: candidates.firstOrNull { net ->
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        } ?: candidates.firstOrNull()
    }

    /**
     * The OS default network, including a VPN established by ANOTHER app.
     *
     * Used only to bind a collector request explicitly (never
     * `bindProcessToNetwork`) when the physical rung is unavailable but a
     * foreign VPN is the only validated route. Null means no default network.
     */
    fun currentDefaultNetwork(): Network? {
        val ctx = appContext ?: return null
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        return runCatching { cm.activeNetwork }.getOrNull()
    }

    /**
     * v1.0.87 — a **validated VPN network owned by another application**, or
     * null when there is none.
     *
     * This exists because the collector used to bypass a third-party VPN by
     * construction: [currentPhysicalNetwork] deliberately excludes
     * `TRANSPORT_VPN`, so with another VPN up the refresh left over the
     * underlying Wi-Fi/cellular — the censored path the user had just routed
     * around. The list therefore failed to update exactly when the user had
     * already solved the problem.
     *
     * Ownership is decided by the framework's own VPN owner UID where it is
     * available (`OwnedVpnDecision`, API 30+), so this app's own tunnel can
     * never be mistaken for a foreign one. On older releases the UID is
     * unavailable; there the answer falls back to "a VPN network exists and
     * this app is neither connected nor connecting", which is the same
     * conservative rule Auto Connect already uses when adopting a tunnel.
     *
     * Requires INTERNET + VALIDATED: a VPN that cannot reach the internet is
     * not a route worth preferring over the physical one.
     */
    fun currentForeignVpnNetwork(): Network? {
        val ctx = appContext ?: return null
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        val network = runCatching { cm.activeNetwork }.getOrNull() ?: return null
        val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return null
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return null

        val sdkInt = android.os.Build.VERSION.SDK_INT
        val ownerUid = vn.unlimit.vpngate.automode.VpnOwnerUidReader.read(caps, sdkInt)
        if (ownerUid != null) {
            val mine = vn.unlimit.vpngate.automode.OwnedVpnDecision.isOwnedByThisApp(
                hasVpnTransport = true,
                ownerUid = ownerUid,
                sdkInt = sdkInt,
                myUid = android.os.Process.myUid(),
            )
            return if (mine) null else network
        }
        // Undecidable ownership: only call it foreign when our own tunnel is
        // definitely not the one holding the default route.
        return if (isConnected || isConnecting) null else network
    }

    /**
     * v1.0.45 (§1.6.38): diagnostics-only self-exclusion probe.
     *
     * The exclusion list is built in `SoftEtherVpnService` (a different module)
     * from `config.excludedApps`; it is not reachable from here without
     * touching that frozen file, so this reports [SelfExclusion.UNKNOWN]. The
     * ladder logs this value on every failure so a device run can correlate an
     * EPERM with the exclusion state.
     */
    fun isSelfExcludedFromOwnTunnel(): SelfExclusion = SelfExclusion.UNKNOWN

    fun init(context: Context) {
        if (isInitialized) return
        isInitialized = true
        appContext = context.applicationContext
        SoftEtherVpnService.addStateListener(this)
        SstpVpnService.addSessionStateListener(this)
        VpnStatus.addStateListener(this)
        registerSystemVpnWatcher(context.applicationContext)
    }

    private fun registerSystemVpnWatcher(context: Context) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        try {
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()

            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Log.d("GlobalVpnTracker", "System VPN network available: $network")
                    // R4b: retain every overlapping VPN network identity.
                    trackedVpnNetworks.onAvailable(network)
                }

                override fun onLost(network: Network) {
                    Log.d("GlobalVpnTracker", "System VPN network lost: $network")
                    // Ignore duplicate/stale loss events, but retain identities
                    // for all overlapping VPN networks so each can retire once.
                    val lossNetworkGeneration = trackedVpnNetworks.onLost(network) ?: return
                    // Bind this delayed OS event to the loss handler that owned
                    // the tunnel when the event arrived. Looking up the global
                    // callback after the delay could dispatch an old network-loss
                    // event into a replacement tunnel's newly installed handler.
                    val lossSessionAtEvent = _vpnState.value
                    val lossHandler = TunnelStateWatcher.onTunnelLost
                    // A-2 (§3.2): this re-check used to wait 500 ms, which meant a
                    // lost system VPN stayed published as CONNECTED for half a
                    // second — long enough for the UI to look healthy and for
                    // Auto Mode's 1 s poll (Axis A-4, path B) to read a stale
                    // "connected" and skip its own loss handling.
                    //
                    // The delay is deliberately NOT removed: during a handover
                    // (Wi-Fi → mobile) `onLost` for the old network fires before
                    // `onAvailable` for the new one, so an immediate check would
                    // see no VPN transport at all and issue a spurious
                    // ACTION_DISCONNECT that tears down a tunnel that is merely
                    // being re-parented. A short grace period keeps that case
                    // safe while shrinking the stale-CONNECTED window 10x.
                    mainHandler.postDelayed({
                        // A newer onAvailable means this loss belongs to an
                        // obsolete network generation (e.g. Wi-Fi/mobile or VPN
                        // replacement handover). Do not publish a disconnect.
                        if (!trackedVpnNetworks.isCurrentGeneration(lossNetworkGeneration)) return@postDelayed
                        val hasVpnTransport = cm.allNetworks.any { net ->
                            runCatching {
                                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                            }.getOrDefault(false)
                        }
                        if (!hasVpnTransport && currentStatus == VpnConnectionStatus.CONNECTED) {
                            Log.w("GlobalVpnTracker", "All system VPN transports lost while connected! Triggering fast disconnect.")
                            // Snapshot the exact published owner BEFORE the loss
                            // callback can mutate tracker state. Never guess SoftEther
                            // merely because it is one of the service implementations.
                            val lostSession = _vpnState.value
                            val userInitiated = TunnelStateWatcher.consumeUserInitiatedDisconnect(
                                lossSessionAtEvent.sessionIdentity?.ownerToken,
                            )
                            if (!userInitiated) lossHandler?.invoke()
                            updateState(VpnConnectionStatus.DISCONNECTED)
                            val ctx = appContext
                            if (!userInitiated && ctx != null) dispatchOwnedVpnDisconnect(ctx, lostSession)
                        }
                    }, VPN_LOST_RECHECK_MS)
                }
            }
            vpnNetworkCallback = callback
            cm.registerNetworkCallback(request, callback)
        } catch (e: Exception) {
            Log.e("GlobalVpnTracker", "Failed to register VPN NetworkCallback", e)
        }
    }

    /**
     * Publishes a state transition from any producer.
     *
     * A-3 (§3.3): instead of letting each terminal caller guard itself with
     * "is the published protocol mine?", every event is folded into the
     * live-stack ledger by [VpnStackLedger.reconcile], which decides both the
     * new ledger and what (if anything) should be published. A stack that goes
     * away no longer depends on still owning the shared slot to be recorded,
     * and a surviving stack is republished instead of being clobbered by the
     * other stack's teardown.
     */
    fun updateState(
        status: VpnConnectionStatus,
        protocol: String? = _vpnState.value.protocol,
        serverHost: String? = _vpnState.value.serverHost,
        serverIp: String? = _vpnState.value.serverIp,
        assignedIp: String? = _vpnState.value.assignedIp,
        errorMessage: String? = null,
        sessionIdentity: SessionEventIdentity? = null,
    ) {
        synchronized(stateLock) {
        val verdict = VpnStackLedger.reconcile(
            live = liveStacks.toList(),
            current = _vpnState.value,
            event = VpnStackEvent(
                status = status,
                protocol = protocol,
                serverHost = serverHost,
                serverIp = serverIp,
                assignedIp = assignedIp,
                errorMessage = errorMessage,
                sessionIdentity = sessionIdentity,
            ),
        )
        liveStacks.clear()
        liveStacks.addAll(verdict.live)
        verdict.publish?.let {
            _vpnState.value = it
            // v1.0.41 (§1.6.34 / A2): anchor the CONNECTED transition. Only a
            // *transition* stamps it — the A-3 ledger republishes a surviving
            // stack when the other one tears down, and re-stamping there would
            // silently move the anchor forward. Only the timestamp is touched
            // here; what gets published is still decided entirely by the ledger
            // above, so A-3's behaviour is unchanged.
            when (it.status) {
                VpnConnectionStatus.CONNECTED ->
                    if (connectedAtMsValue == 0L) {
                        connectedAtMsValue = System.currentTimeMillis()
                    }
                VpnConnectionStatus.DISCONNECTED,
                VpnConnectionStatus.ERROR -> connectedAtMsValue = 0L
                else -> Unit
            }
            }
        }
    }

    /**
     * Publishes a connection *attempt*.
     *
     * Pressing Connect is not the same as being connected: this sets CONNECTING
     * and leaves the state there until a stack actually reports an established
     * tunnel, at which point the normal listeners move it to CONNECTED. That is
     * what stops the UI from claiming a working VPN the moment the button is
     * tapped.
     */
    fun reportConnecting(protocol: String, serverHost: String? = null, serverIp: String? = null) {
        // A tunnel that is already up is not "connecting" — a second attempt
        // must not overwrite the truth with a stale intermediate state.
        if (currentStatus == VpnConnectionStatus.CONNECTED) return
        updateState(
            status = VpnConnectionStatus.CONNECTING,
            protocol = protocol,
            serverHost = serverHost,
            serverIp = serverIp,
        )
    }

    /**
     * Publishes a teardown, so a consumer that asks "can I start connecting?"
     * during the gap gets "no, wait" instead of racing a half-closed tunnel.
     */
    fun reportDisconnecting() {
        updateState(VpnConnectionStatus.DISCONNECTING)
    }

    /** Convenience for callers that only need the boolean. */
    val isBusy: Boolean get() = currentStatus.isBusy

    /**
     * v1.0.32 (BUG-A): "this process owns a tunnel, or is acquiring/releasing
     * one". This is the predicate the Auto Connect D-4 refusal guard needs.
     */
    val isActiveOrBusy: Boolean get() = currentStatus.isActiveOrBusy

    override fun onSoftEtherStateChanged(state: String, assignedIp: String) {
        onSoftEtherSessionStateChanged(state, assignedIp, null)
    }

    override fun onSoftEtherSessionStateChanged(
        state: String,
        assignedIp: String,
        identity: SessionEventIdentity?,
    ) {
        when (state) {
            SoftEtherVpnService.STATE_CONNECTED -> {
                updateState(
                    VpnConnectionStatus.CONNECTED,
                    protocol = "SoftEther",
                    assignedIp = assignedIp,
                    sessionIdentity = identity,
                )
            }
            SoftEtherVpnService.STATE_CONNECTING,
            SoftEtherVpnService.STATE_TLS_HANDSHAKE,
            SoftEtherVpnService.STATE_PROTOCOL_HANDSHAKE -> {
                updateState(
                    VpnConnectionStatus.CONNECTING,
                    protocol = "SoftEther",
                    sessionIdentity = identity,
                )
            }
            SoftEtherVpnService.STATE_DISCONNECTED -> {
                // A-3: attributed to the SoftEther stack rather than dropped
                // when another protocol happens to own the published slot. The
                // ledger decides whether that clears the slot, republishes a
                // surviving stack, or is a stale no-op.
                updateState(
                    VpnConnectionStatus.DISCONNECTED,
                    protocol = "SoftEther",
                    sessionIdentity = identity,
                )
            }
            SoftEtherVpnService.STATE_ERROR -> {
                updateState(
                    VpnConnectionStatus.ERROR,
                    protocol = "SoftEther",
                    errorMessage = "SoftEther error",
                    sessionIdentity = identity,
                )
            }
        }
    }

    override fun onSstpSessionStateChanged(
        state: SstpVpnService.SessionState,
        assignedIp: String,
        identity: SessionEventIdentity,
    ) {
        when (state) {
            SstpVpnService.SessionState.CONNECTING -> updateState(
                VpnConnectionStatus.CONNECTING,
                protocol = "SSTP",
                sessionIdentity = identity,
            )
            SstpVpnService.SessionState.CONNECTED -> updateState(
                VpnConnectionStatus.CONNECTED,
                protocol = "SSTP",
                assignedIp = assignedIp,
                sessionIdentity = identity,
            )
            SstpVpnService.SessionState.DISCONNECTED -> updateState(
                VpnConnectionStatus.DISCONNECTED,
                protocol = "SSTP",
                sessionIdentity = identity,
            )
            SstpVpnService.SessionState.ERROR -> updateState(
                VpnConnectionStatus.ERROR,
                protocol = "SSTP",
                errorMessage = "SSTP error",
                sessionIdentity = identity,
            )
        }
    }

    override fun setConnectedVPN(uuid: String?) {}

    override fun updateState(
        state: String,
        logmessage: String,
        localizedResId: Int,
        status: ConnectionStatus,
        intent: android.content.Intent?,
    ) {
        onOpenVpnSessionStateChanged(state, logmessage, localizedResId, status, intent, null)
    }

    override fun updateState(
        state: String,
        logmessage: String,
        localizedResId: Int,
        status: ConnectionStatus,
        intent: android.content.Intent?,
        identity: SessionEventIdentity?,
    ) {
        onOpenVpnSessionStateChanged(state, logmessage, localizedResId, status, intent, identity)
    }

    private fun onOpenVpnSessionStateChanged(
        state: String,
        logmessage: String,
        localizedResId: Int,
        status: ConnectionStatus,
        intent: android.content.Intent?,
        identity: SessionEventIdentity?,
    ) {
        when (status) {
            ConnectionStatus.LEVEL_CONNECTED -> {
                updateState(
                    VpnConnectionStatus.CONNECTED,
                    protocol = "OpenVPN",
                    sessionIdentity = identity,
                )
            }
            ConnectionStatus.LEVEL_CONNECTING_NO_SERVER_REPLY_YET,
            ConnectionStatus.LEVEL_CONNECTING_SERVER_REPLIED,
            ConnectionStatus.LEVEL_START,
            ConnectionStatus.LEVEL_WAITING_FOR_USER_INPUT -> {
                updateState(
                    VpnConnectionStatus.CONNECTING,
                    protocol = "OpenVPN",
                    sessionIdentity = identity,
                )
            }
            ConnectionStatus.LEVEL_NOTCONNECTED -> {
                // A-3: same attribution fix as the SoftEther branch above.
                updateState(
                    VpnConnectionStatus.DISCONNECTED,
                    protocol = "OpenVPN",
                    sessionIdentity = identity,
                )
            }
            ConnectionStatus.LEVEL_AUTH_FAILED -> {
                updateState(
                    VpnConnectionStatus.ERROR,
                    protocol = "OpenVPN",
                    errorMessage = "Auth failed",
                    sessionIdentity = identity,
                )
            }
            else -> Unit
        }
    }
}

/**
 * v1.0.45 (§1.6.38): read-only tri-state for "is this app excluded from its own
 * tunnel". Used ONLY for diagnostics, never as a control-flow input.
 */
enum class SelfExclusion { UNKNOWN, NOT_EXCLUDED, EXCLUDED }

// v1.0.52 (§1.6.44): the `PREF_ALWAYS_PREFER_VPN` constant was removed
// together with its only reader. The literal "vpn_always_prefer_vpn" may still
// exist in an upgraded install's SharedPreferences; it is inert because
// nothing reads it, and no migration is needed to clean it up.

/**
 * A-2 (§3.2): grace period before `GlobalVpnTracker`'s system-VPN watcher
 * re-checks whether any VPN transport survives.
 *
 * Was `500` ms, which kept a dead tunnel published as CONNECTED for half a
 * second. Now 50 ms: long enough to absorb a network handover (the new
 * network's `onAvailable` lands in that window), short enough that a genuine
 * loss is published inside a single frame budget. See the comment on the
 * `onLost` callback for why the delay is reduced rather than removed.
 *
 * `internal const` (not `private`) so unit tests can pin the bound without
 * class-loading the Android-dependent `GlobalVpnTracker` object: a `const val`
 * is inlined at the call site by the Kotlin compiler, so referencing it from a
 * JVM test costs nothing and initializes nothing.
 */
internal const val VPN_LOST_RECHECK_MS = 50L

/**
 * v1.0.41 (§1.6.34): the pure decision behind
 * [GlobalVpnTracker.isTunnelUsableForRouting].
 *
 * File-scope rather than a member of the object for the same reason
 * [VPN_LOST_RECHECK_MS] is file-scope: `GlobalVpnTracker`'s initializer needs
 * the Android runtime (`Handler(Looper.getMainLooper())`), so a JVM test
 * cannot call a member without stubbing it. Every input here is a parameter;
 * nothing is read from global state.
 *
 * @param isConnected the tracked connection state is CONNECTED.
 * @param hasBoundNetwork a VPN `Network` is available for the VPN rung.
 * @param isUsable [TunnelHealth.isUsable] already answered `true`.
 * @param rxCounter process-wide RX advance count (`0` = nothing observed yet).
 * @param lastEioAtMs wall-clock ms of the most recent TUN EIO (`0` = never).
 * @param nowMs the clock the EIO window is measured against.
 *
 * Fail-closed: every branch that lacks evidence returns `false`, except the
 * explicit grace branch (no RX ever observed *and* no recent EIO), which is
 * the entire point of the wrapper. The EIO comparison uses `<=` where
 * [TunnelHealth.isUsable] uses `<`, so at the exact boundary this function is
 * the stricter of the two — the safe direction.
 */
internal fun routingUsableFromSignals(
    isConnected: Boolean,
    hasBoundNetwork: Boolean,
    isUsable: Boolean,
    rxCounter: Long,
    lastEioAtMs: Long,
    nowMs: Long,
): Boolean {
    if (!isConnected) return false
    if (!hasBoundNetwork) return false
    if (isUsable) return true
    if (rxCounter > 0L) return false
    if (lastEioAtMs > 0L && nowMs - lastEioAtMs <= TunnelHealth.EIO_WINDOW_MS) return false
    return true
}

/**
 * v1.0.88 — does the SoftEther RX/EIO evidence describe this tunnel?
 *
 * `TunnelHealth` is fed only by the SoftEther native stack and is never reset
 * when a session ends. Reading it for a tunnel that another stack established
 * lets a finished SoftEther session veto a healthy OpenVPN or MS-SSTP tunnel:
 * `rxCounter > 0` from the old session makes [routingUsableFromSignals] return
 * `false` at its step 4, so `VpnServerRepository.routeLadder` drops the TUNNEL
 * rung and the collector fetches around the tunnel the user just built.
 *
 * The published protocol label is the discriminator ("SoftEther", "OpenVPN",
 * "SSTP"). An unknown or missing label is treated as "not SoftEther": the
 * evidence would be meaningless for it, and refusing a working tunnel is the
 * worse failure of the two.
 */
internal fun softEtherHealthAppliesTo(protocol: String?): Boolean =
    protocol != null && protocol.contains("SoftEther", ignoreCase = true)
