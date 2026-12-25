package vn.unlimit.vpngate.automode

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import vn.unlimit.softether.NativeLifetimeRegistry
import vn.unlimit.vpngate.history.HistoryEventType
import vn.unlimit.vpngate.history.HistoryFailureReason
import vn.unlimit.vpngate.history.HistoryOutcome
import vn.unlimit.vpngate.history.HistoryRecord
import vn.unlimit.vpngate.history.NetworkType
import vn.unlimit.vpngate.history.ServerHistorySink
import vn.unlimit.vpngate.history.ServerHistoryView
import vn.unlimit.vpngate.history.ServerWifiSsidHistoryView
import vn.unlimit.vpngate.history.throughputSampleKey
import vn.unlimit.vpngate.state.GlobalVpnTracker
import vn.unlimit.vpngate.state.VpnConnectionStatus

/**
 * Auto Mode orchestration core (Â§27): a thin layer on top of the app's
 * existing connection stack. It never opens tunnels itself â€” the
 * [ConnectionAdapter] drives the real services â€” it only filters and
 * orders candidates, tries them one by one (Â§9), enforces one-attempt-
 * per-server (Â§10), waits for a *verified tunnel* (Â§14) with a
 * timeout (Â§11) and exposes a StateFlow for the UI.
 *
 * Pure JVM: unit-testable without Android.
 */
class AutoModeController(
    private val scope: CoroutineScope,
    private val adapter: ConnectionAdapter,

    /**
     * Protocol priority profile (ordered) — the single source of truth for
     * which protocols Auto Connect tries and in what order.
     *
     * There is no "default protocol" input and no fallback list: a non-empty
     * profile is used verbatim, and an empty one means the user enabled no
     * protocol at all, so the run refuses instead of dialling a protocol the
     * user switched off. The default is therefore empty, not permissive.
     */
    private val protocolPriorityProvider: () -> List<AutoModeProtocol> =
        { emptyList() },
    /** Candidate list source (the in-app collector repository cache). */
    private val serverProvider: suspend () -> List<AutoModeCandidate>,
    /** Called when a tunnel is verified so the caller can persist it (Â§19). */
    private val onSuccess: (AutoModeCandidate, AutoModeProtocol) -> Unit = { _, _ -> },
    /** Timeout budget in ms for EACH protocol attempt (Â§11). */
    /**
     * v1.0.42 (§1.6.35 / F1): per-protocol timeout in ms, read through a
     * **provider** instead of being frozen at construction.
     *
     * `AutoModeEngine.ensure()` builds this controller exactly once (the
     * `controller?.let { return it }` singleton), while
     * `AndroidConnectionAdapter` re-reads `SETTING_AUTO_MODE_TIMEOUT_SECONDS`
     * on every call. A frozen field therefore diverged from the adapter the
     * moment the user changed the setting — the run kept logging the old
     * value and only a process restart reconciled them (device-observed:
     * `DEVICE_VERIFY_AUTOCONNECT_BUGS_v1.0.41_REPORT.md` §11). Reading the
     * provider at ATTEMPT time makes a Settings change apply to the next
     * attempt.
     *
     * Default is 8 s, aligned with the fresh-install Settings value. A caller that
     * does not model the setting therefore keeps the same shipped default.
     */
    private val attemptTimeoutMsProvider: () -> Long = { DEFAULT_ATTEMPT_TIMEOUT_MS },
    /**
     * AUTOCONNECT-AUDIT D-2: how long a NATIVE_BUSY refusal waits for the previous native
     * operation to release the process-wide slot, before the run is declared stuck.
     *
     * Injected so the JVM suite can drive the "genuinely stuck" branch without a
     * real 30 s wait. Production derives it from the per-protocol timeout; see
     * [NATIVE_SLOT_AWAIT_MS] for why the factor is five.
     *
     * v1.0.42 (§1.6.35 / B-3): also a **provider**, for the same reason as
     * [attemptTimeoutMsProvider] — both budgets derive from the SAME
     * `SETTING_AUTO_MODE_TIMEOUT_SECONDS` read, so freezing one while reading the
     * other live would have left F1 half-fixed. The production lambda keeps the
     * existing `5 × T` derivation with its v1.0.36 floor and its D-2 cap.
     */
    private val nativeSlotAwaitMsProvider: () -> Long = { NATIVE_SLOT_AWAIT_MS },
    /**
     * Optional pre-filter to eliminate blocked candidates via fast reachability testing.
     *
     * Stage 2F-F.13 (Y4): the argument is a list of protocol/endpoint pairs this
     * controller has already selected, not a server list plus a protocol to
     * interpret. The filter therefore cannot re-decide capability.
     *
     * Stage 2F-F.17 (D1): it returns a [ReachabilityGate] rather than a bare list,
     * so "nothing survived" can be told apart from "everything was definitively
     * unreachable" — the two need opposite handling and a list cannot express it.
     */
    private val reachabilityFilter: (suspend (List<ReachabilityTarget>) -> ReachabilityGate)? = null,
    /**
     * Stage 2F-F.15 (D4 + Y1-b): the measured round-trip time Auto Connect has
     * recorded for one server/protocol endpoint, or null if none.
     *
     * Injected rather than read from `ServerReachabilityTester` directly so this
     * class keeps no dependency on the probing layer — the same separation
     * [reachabilityFilter] already has. The production lambda is bound in
     * `AutoModeEngine` and must read the **AUTO_CONNECT** namespace keyed by IP
     * **and** protocol; an IP-only lookup here would reintroduce exactly the
     * cross-protocol contamination Stage 2F-F.14 removed.
     *
     * The default returns null everywhere: no RTT is better than a fabricated
     * one, and a caller that does not wire a probe simply ranks without the
     * tie-break.
     */
    private val activeRttProvider: (ip: String, protocol: AutoModeProtocol) -> Long? = { _, _ -> null },
    /**
     * VpnM §Phase 1.5 — message shown when the user presses Auto Connect while
     * the server list is empty. Injected so the controller stays free of
     * Android resources and remains JVM-unit-testable.
     */
    private val emptyServerListMessage: () -> String = { "no servers available" },
    /**
     * VpnM Phase 5 — active tunnel liveness signal. The factory builds the
     * probe used while CONNECTED; null disables the watchdog and leaves the
     * previous passive-only behaviour in place.
     *
     * The probe is owned per connection rather than injected as a lambda
     * because it has a lifetime: it must be started when a tunnel is verified
     * and stopped when that tunnel ends, otherwise a stale probe would keep
     * answering for a tunnel that no longer exists. The factory is still
     * injected so tests can supply a scripted probe and the controller keeps
     * no Android dependency.
     */
    private val livenessProbeFactory: ((CoroutineScope) -> TunnelLivenessProbe)? = { TunnelLivenessProbe(it) },
    /**
     * Whether *someone else* already owns a connection attempt.
     *
     * Injected rather than read from [GlobalVpnTracker] directly so this class
     * stays free of Android types and remains JVM-unit-testable: the tracker
     * builds a `Handler(Looper.getMainLooper())` when its object initialiser
     * runs, which has no meaning off-device. Production supplies
     * `{ GlobalVpnTracker.isBusy }`, so the app still has exactly one source of
     * truth for the tunnel state — the controller just does not reach for it
     * itself. The default `false` means "nothing else is connecting".
     */
    private val isTunnelBusy: () -> Boolean = { false },
    /**
     * Whether the process-wide VPN tracker currently confirms an active tunnel.
     * Injected because the connected watcher must be deterministic in JVM tests;
     * production wires the real GlobalVpnTracker signal in AutoModeEngine.
     */
    private val isGlobalVpnConnected: () -> Boolean = { true },
    /**
     * BLOCK v1.0.80: "SOMEONE ELSE is connecting right now", decided by identity.
     *
     * Two earlier attempts at this gate were wrong on the device, in opposite
     * directions, and both ended in the same operator-visible symptom — a lost
     * tunnel and no retry:
     *   * `isTunnelBusy()` (CONNECTED included) blocked whenever the tracker still
     *     showed our own dead tunnel;
     *   * "CONNECTING or DISCONNECTING" blocked on the loss itself, because the
     *     tracker publishes exactly those while our tunnel goes down.
     *
     * The honest question is not "is the tracker busy" but "is it busy with a
     * DIFFERENT server than the one we just lost". That is what this predicate
     * answers, and it needs the dropped candidate to do it.
     *
     * OQ-7 is about not RACING a manual connect that is still coming up. It was
     * wired to [isTunnelBusy], so an already-CONNECTED tracker blocked the
     * reconnect — including the tracker still showing OUR OWN tunnel as connected
     * after the liveness watchdog declared it dead (device log 2026-11-01:
     * "No proof of life for 15000ms; tunnel considered lost" immediately followed
     * by "Manual connect in progress; skipping Auto-Reconnect").
     *
     * Widening it to "CONNECTING or DISCONNECTING" is not enough either: when the
     * network drops, the tracker publishes DISCONNECTING as OUR tunnel goes down,
     * and that blocked the reconnect too (measured on device). Only CONNECTING —
     * someone dialling something new — may block.
     */
    private val isConnectingToAnotherServer: (AutoModeCandidate?) -> Boolean = { false },
    /**
     * BLOCK v1.0.80: how long after a tunnel comes up the liveness watchdog must
     * NOT judge it, because the multi-connection ramp-up (opening up to 32
     * additional sockets) starves the data plane and the probe would otherwise
     * fail for longer than its 15 s silence window — measured on 5585fecc:
     * max_connection=32 tore a working tunnel down 31 s after connect.
     *
     * Scaled by the configured connection count (see the engine wiring). The
     * passive detectors (OS callback, 1 s poll) stay live through the grace, so
     * a genuine OS-level loss is still reported immediately.
     */
    private val rampupGraceMsProvider: () -> Long = { 0L },
    /**
     * True while the screen is off or Android is in deep Doze. Active socket probes
     * are not a reliable tunnel verdict while the device is backgrounded;
     * passive VPN revocation/state signals remain active.
     */
    private val isScreenOffOrDeviceIdle: () -> Boolean = { false },
    /**
     * R8 (§11.13.2, OQ-6): whether the "Auto-Reconnect in Auto Mode" setting is
     * ENABLED.
     *
     * Injected rather than read from [DataUtil] directly for the same reason as
     * [isTunnelBusy]: this class stays free of Android/SharedPreferences types
     * and remains JVM-unit-testable. Production supplies
     * `{ du.getAutoReconnectInAutoMode() }`; the default `true` matches the
     * user-confirmed ENABLED default (§11.13.2), so a caller that does not model
     * the setting gets the documented behaviour rather than a silent DISABLED.
     */
    private val autoReconnectEnabled: () -> Boolean = { true },
    /**
     * v1.0.88 — how many times Auto Mode may re-dial the SAME server after an
     * unexpected disconnect before it moves on to the next candidate.
     *
     * Before this, the only budget was [AutoModeRecoveryPolicy.pauseAfter],
     * which counts **consecutive losses across the whole session** and does not
     * know which server produced them. Two consequences the operator saw as
     * "it keeps connecting and reconnecting to the same unstable server":
     *
     *  - the first loss always re-dialled the same host
     *    (`rotateAwayFromDropped = consecutiveFailures > 1`), so one flapping
     *    server always got two dials no matter what;
     *  - the counter was shared, so drops on one host ate the budget that was
     *    meant to bound the whole run.
     *
     * Injected rather than read from [vn.unlimit.vpngate.utils.DataUtil]
     * directly for the same reason as [autoReconnectEnabled]: this class stays
     * free of Android/SharedPreferences types and remains JVM-unit-testable.
     * Production supplies `{ du.getAutoMaxAttemptsPerServer() }`. This provider
     * is intentionally REQUIRED: the controller must never silently substitute
     * the Settings default when a caller forgets to wire the persisted value.
     * The value 2 belongs only to DataUtil's fresh-install preference default.
     */
    private val maxAttemptsPerServer: () -> Int,
    /**
     * v1.0.42 (§1.6.35 / F2): whether ANY network is available at all.
     *
     * The run loop consults this before the server loop and again before every
     * attempt. When it is false the run stops with [ERROR_NO_NETWORK] instead
     * of dialling servers that cannot possibly answer: without the guard, an
     * offline AutoConnect walked the whole list, marked every server
     * `TIMED_OUT`, and handed each one a `WedgeTracker` strike — after two such
     * runs the healthy servers were excluded for the rest of the process.
     *
     * Injected rather than read from `ConnectivityManager` here for the same
     * reason as [isTunnelBusy]: this class stays free of Android types and
     * JVM-testable. Production supplies
     * `{ GlobalVpnTracker.isAnyNetworkAvailable() }`. The default `true`
     * preserves the pre-v1.0.42 behaviour for every caller that does not model
     * connectivity.
     */
    private val isNetworkAvailable: () -> Boolean = { true },
    /**
     * R8 (§11.13.3, OQ-3): delay before the first reconnect attempt, in ms.
     *
     * Injected so the JVM suite drives the reconnect path with a tiny delay
     * instead of the production [RECONNECT_INITIAL_DELAY_MS] 2 s.
     */
    private val reconnectInitialDelayMs: Long = RECONNECT_INITIAL_DELAY_MS,
    /**
     * Injected so JVM tests can exercise the bounded recovery pause.
     *
     * Merge note: the `fix/vpngate-resilient-collector-autoreconnect` branch
     * carried two extra knobs here (`reconnectCooldownMs`,
     * `reconnectBackoffMaxMs`) for an inline burst-window backoff. That
     * mechanism and [AutoModeRecoveryPolicy] answer the same question, and only
     * one may own the delay, so the policy — which is separately unit-tested and
     * already the source of the "pause, then resume" behaviour — is kept.
     */
    private val recoveryPauseDelayMs: Long = RECONNECT_PAUSE_MS,
    /**
     * FIX-3: the per-server wedge ledger Auto Mode consults before dialling.
     *
     * Defaults to the shared production instance ([WedgeTracker.process]) because
     * exclusions must survive internal recovery runs. A fresh explicit user start
     * clears this ledger through [resetReconnectBudget]; injected so JVM tests can
     * supply an isolated instance.
     */
    private val wedgeTracker: WedgeTracker = WedgeTracker.process,
    /**
     * F.29: the persisted per-server history used to break **equal-quality** ties.
     *
     * A **provider**, read once per run, returning one narrow row per server that
     * has history. Two rules follow from that and are enforced by the caller:
     * the ranking never scans the event table, and a failed read is not a
     * failure — an exception here yields an empty map and the run proceeds on
     * the existing quality order (`F.29 §10.4`).
     *
     * Injected rather than reached for directly so this class keeps no Room, no
     * Android and no database dependency, exactly like every other input above.
     * The default returns nothing, which preserves the pre-F.29 ordering for any
     * caller that does not model history.
     */
    private val historyProvider: suspend () -> Map<String, ServerHistoryView> = { emptyMap() },
    /**
     * F.29: where terminal connection outcomes are persisted.
     *
     * `null` disables recording entirely (the default), so every existing test
     * and every caller that does not care keeps its current behaviour. Production
     * supplies [vn.unlimit.vpngate.history.RoomServerHistorySink], which owns the
     * off-main-thread hop and the error swallowing — see [recordHistory].
     */
    private val historySink: ServerHistorySink? = null,
    /**
     * F.29: the **physical** network type at the moment of the call.
     *
     * Injected for the same reason as [isNetworkAvailable]: `ConnectivityManager`
     * has no meaning in a JVM test. The default [NetworkType.UNKNOWN] is the
     * honest answer for a caller that does not model it, and it makes the
     * ordering conservative (tier 0 becomes unreachable) rather than optimistic.
     */
    private val networkTypeProvider: () -> NetworkType = { NetworkType.UNKNOWN },
    /** Optional user-consented SSID snapshot; null when disabled or unavailable. */
    private val wifiSsidProvider: () -> String? = { null },
    private val wifiSsidHistoryProvider: suspend (String) -> Map<String, ServerWifiSsidHistoryView> = { emptyMap() },
    /**
     * BLOCK v1.0.77 (REQ-ORIGIN-001): where the origin of the live tunnel is
     * persisted, so D-3's label survives a process death while the tunnel stays
     * up (the OS kills the activity routinely; the VPN service survives).
     *
     * `origin == null` means "clear the record" — an explicit disconnect ends
     * the ownership, so no origin may outlive its tunnel. The default is a
     * no-op, which keeps every existing test and every caller that does not
     * model persistence exactly as it was.
     */
    private val persistOrigin: (ConnectionOrigin?, String?) -> Unit = { _, _ -> },
    /**
     * Servers that connect and then drop quickly, excluded from the next runs
     * for a bounded cooldown.
     *
     * [AutoModeRecoveryPolicy] only sees attempts that never produced a tunnel,
     * so an unstable server that reaches CONNECTED and dies seconds later
     * resets the recovery counter on every cycle and is never blamed. This
     * ledger is the missing half: it records tunnel *uptime*, and a server with
     * repeated short-lived tunnels is taken out of rotation for a while instead
     * of being re-dialled forever (see [ServerQuarantine]).
     *
     * The default is a fresh ledger owned by this controller, which is itself a
     * process singleton (`AutoModeEngine.ensure`), so in production the memory
     * spans every run. Injected so a JVM test can supply its own instance and
     * its own clock.
     */
    private val quarantine: ServerQuarantine = ServerQuarantine(),
    /** Session-wide pacing for repeated short-lived ambiguous tunnel losses. */
    private val ambiguousLossBackoff: AmbiguousLossBackoff = AmbiguousLossBackoff(),
    /** Recent real-download rates keyed by host/protocol for the current physical network. */
    private val throughputHistoryProvider: suspend (NetworkType) -> Map<String, ThroughputRankingSample> = { emptyMap() },
) {
    interface ConnectionAdapter {
        /** Initiate the connection for [candidate] via [protocol]. */
        suspend fun connect(candidate: AutoModeCandidate, protocol: AutoModeProtocol)

        /** Clean up any half-open tunnel (Â§15). */
        suspend fun disconnect()

        /**
         * Wait until the VPN tunnel is genuinely up (Â§14) or the
         * timeout elapses. Returns true only for a verified tunnel.
         * Must be cancellation-cooperative (Â§12).
         */
        suspend fun awaitTunnel(protocol: AutoModeProtocol, timeoutMs: Long): Boolean

        /** Debug logging sink (Â§26). */
        fun log(message: String)

        /**
         * Stage 2F-F.2 (Q-7): whether Auto Connect may drive [protocol]
         * unattended at all.
         *
         * A protocol that cannot be automated is rejected BEFORE any attempt,
         * rather than being entered, logged and then waited out for the full
         * per-attempt timeout on a connection that could never have succeeded.
         *
         * Defaults to `true` so a test double that does not model the policy is
         * not forced to restate it; the real adapter is the only thing that
         * narrows it.
         */
        fun canAutoConnect(protocol: AutoModeProtocol): Boolean = true

        /**
         * Stage 2F-F.28 Fix D: arm the tunnel watcher for [protocol] BEFORE the
         * connect request is issued.
         *
         * The controller calls this, then [connect], then [awaitArmedTunnel], so
         * a CONNECTED can no longer slip through the gap between issuing the
         * connection and starting to listen for it.
         *
         * Default is a no-op so existing test doubles keep compiling; the real
         * adapter overrides it.
         */
        fun armTunnelWatch(protocol: AutoModeProtocol) {}

        /** Attempt-keyed entry points; legacy adapters retain compatible defaults. */
        fun armTunnelWatch(attemptKey: Long, protocol: AutoModeProtocol) = armTunnelWatch(protocol)
        suspend fun connect(candidate: AutoModeCandidate, protocol: AutoModeProtocol, attemptKey: Long) = connect(candidate, protocol)
        suspend fun awaitArmedOutcome(attemptKey: Long, protocol: AutoModeProtocol, timeoutMs: Long): AttemptOutcome =
            awaitArmedOutcome(protocol, timeoutMs)

        /**
         * Stage 2F-F.28 Fix D: wait for the tunnel armed by [armTunnelWatch].
         *
         * Defaults to [awaitTunnel] so an adapter that does not model the split
         * behaves exactly as before.
         */
        suspend fun awaitArmedTunnel(protocol: AutoModeProtocol, timeoutMs: Long): Boolean =
            awaitTunnel(protocol, timeoutMs)

        /**
         * Stage 2F-F.28 Fix C + H: is a VPN **owned by this application**
         * established right now?
         *
         * Used when an attempt's wait has expired: `awaitTunnel` can time out
         * after `Builder.establish()` already succeeded if the CONNECTED
         * notification is late or lost, and classifying that as "Protocol
         * failed" is what left a live tunnel behind while Auto Connect walked on
         * to the next server.
         *
         * The answer must be scoped to this application's own VPN so an
         * unrelated third-party VPN is never adopted as this app's success.
         * Default `false` preserves pre-existing adapter behaviour.
         */
        suspend fun isOwnTunnelEstablished(): Boolean = false

        /**
         * Confirms OS-level VPN ownership AND the exact accepted service owner for
         * the supplied controller attempt. A VPN owned by this app is not enough:
         * it may belong to a previous attempt or another engine session.
         */
        suspend fun isOwnTunnelEstablishedForAttempt(
            attemptKey: Long,
            protocol: AutoModeProtocol,
        ): Boolean = false

        /**
         * Whether the exact service owner admitted for the active Auto Mode attempt
         * still owns [protocol]. This is stronger than a process-wide VPN-connected
         * bit: another protocol or a replacement session must not keep this watcher
         * alive after the tunnel it armed has gone away.
         *
         * The Android adapter validates the controller attempt key, accepted engine
         * receipt, protocol, and persisted service owner token. Test adapters default
         * to true unless they explicitly model owner replacement.
         */
        fun isCurrentAutoModeTunnelOwner(protocol: AutoModeProtocol): Boolean = true

        /** Attempt-pinned ownership check used by a watcher for one published tunnel. */
        fun isCurrentAutoModeTunnelOwner(attemptKey: Long, protocol: AutoModeProtocol): Boolean =
            isCurrentAutoModeTunnelOwner(protocol)

        /**
         * v1.0.32 (AUTOCONNECT-FIX-2): the Global Tunnel State's current status, as a
         * read-only diagnostic string (`DISCONNECTED` / `CONNECTING` / `CONNECTED` /
         * `DISCONNECTING` / `ERROR`).
         *
         * Exists **only** for the slot-non-release instrumentation: when
         * [isOwnTunnelEstablished] disagrees with the tracker, both values have to
         * appear in one log line to place the race. It is never consulted for a
         * decision — ownership deliberately does not come from the tracker, which is
         * itself driven by the same listener chain that can be late
         * (see `AndroidConnectionAdapter.isOwnTunnelEstablished`).
         *
         * Default `"UNKNOWN"` keeps existing test doubles compiling.
         */
        fun tunnelTrackerStatus(): String = "UNKNOWN"

        /**
         * Stage 2F-F.28 Fix E: request teardown *synchronously*.
         *
         * `disconnect()` is a suspending function, so a caller that must not
         * publish a terminal state before teardown has actually been requested
         * cannot guarantee the ordering — the launched coroutine may not run
         * until after the state is already published. This non-suspending
         * request is the primitive: it enqueues the teardown intents before
         * returning, so the caller can then publish safely.
         *
         * [disconnect] remains the awaiting form for callers that want
         * confirmation that teardown completed.
         *
         * Default is a no-op so existing test doubles keep compiling.
         */
        fun requestDisconnect() {}

        /**
         * FIX-2: request a teardown whose ONLY purpose is to release this application's
         * own wedged native operation, so the process-wide TEARDOWN soft-bound
         * (`NativeLifetimeRegistry.NATIVE_SLOT_FORCE_RELEASE_AFTER_MS`) can reclaim the
         * native slot on a later admission attempt.
         *
         * Distinct from [disconnect] and [requestDisconnect] in three ways that matter:
         *
         *  - it is **fire-and-forget** — nothing waits for the completion, because the
         *    whole premise is that the native operation may never complete;
         *  - it is issued only on Auto Mode's **terminal give-up**, after the run has
         *    already decided to stop, so it can never rotate a cursor or adopt a server;
         *  - it must not be silently dropped. The give-up path is the user's last chance
         *    to get unstuck, so an implementation must not gate this behind a
         *    once-per-request idempotency flag that a preceding normal disconnect may
         *    already have consumed.
         *
         * Default is a no-op so existing test doubles keep compiling; the real adapter
         * overrides it.
         */
        fun requestRecoveryTeardown() {}

        /**
         * Stage 2F-F.28AA: [awaitArmedTunnel] plus the reason it ended.
         *
         * Defaults to the boolean projection so an adapter that does not model the native
         * refusal — every existing test double — behaves exactly as before: `true` becomes
         * [AttemptOutcome.TUNNEL_UP] and `false` becomes [AttemptOutcome.TIMED_OUT], which
         * preserves the pre-existing retry policy for genuine failures.
         */
        suspend fun awaitArmedOutcome(
            protocol: AutoModeProtocol,
            timeoutMs: Long,
        ): AttemptOutcome =
            if (awaitArmedTunnel(protocol, timeoutMs)) AttemptOutcome.TUNNEL_UP
            else AttemptOutcome.TIMED_OUT

        /**
         * AUTOCONNECT-AUDIT D-2: wait until the process-wide native slot is free again,
         * or [timeoutMs] expires.
         *
         * A [AttemptOutcome.NATIVE_BUSY] refusal is not a server verdict: it means this
         * application's OWN previous native operation is still running, so the selected
         * server was never contacted. The release of that slot is directly observable, so
         * the controller can wait for the real event instead of paying a fixed number of
         * blind retries and then abandoning the run.
         *
         * `true` means "a new native attempt may now be admitted". `false` means the slot
         * was still held when the budget expired — the only case in which the operation is
         * genuinely stuck and the fail-closed terminal remains correct.
         *
         * Defaults to `true` so a test double that does not model the registry keeps its
         * pre-existing rotation behaviour; the real adapter overrides it with the poll.
         */
        suspend fun awaitNativeSlotRelease(timeoutMs: Long): Boolean = true

        /**
         * AUTOCONNECT-FIX-5 (v1.0.35): did the most recent [disconnect] end in a
         * teardown that a new native attempt may legally follow?
         *
         * This is deliberately narrower than "did the teardown finish". The stack
         * reports four outcomes, and only one of them refuses a later attempt:
         * `NATIVE_CONFIRMED` released the native structures; `NOOP_REENTRANT` published
         * a terminal state for a session that had nothing left to release;
         * `FOREIGN_STACK_TERMINAL` asserts nothing about native cleanup and never
         * refuses. Only `NATIVE_UNRESOLVED` retains ownership and makes the registry
         * refuse every later start.
         *
         * The controller uses this to decide whether a post-slot-release retry can
         * possibly be admitted. Device evidence (DEVICE_VERIFY_AUTOCONNECT_FIX_4_REPORT.md
         * §15) showed 12 such retries in one session: 10 failed instantly with
         * NATIVE_ERROR, 2 with NATIVE_BUSY, and ZERO succeeded — 11 of the 12 were
         * preceded by an unresolved teardown. Retrying into that state only pays the
         * retry's own teardown (~6 s) for a refusal the registry has already decided.
         *
         * Defaults to `true` so a test double that does not model teardown outcomes
         * keeps its pre-existing rotation behaviour exactly; the real adapter overrides
         * it from the outcome it already observes.
         */
        fun lastTeardownWasResolved(): Boolean = true

        /** True only when the most recent SSTP/OpenVPN teardown was terminally confirmed. */
        fun lastEngineTeardownConfirmed(): Boolean = true
    }

/**
 * Stage 2F-F.28AA: why an armed attempt ended.
 *
 * F.28Z traced the defect this exists to fix: a start request refused because the
 * process-wide native slot is still owned by an unresolved operation was
 * indistinguishable from a server that never came up. Auto Mode therefore burned
 * the full per-attempt timeout, recorded the *selected server* as unreachable, and
 * rotated — through healthy servers — until it reported `ERROR_NO_SERVER`, when the
 * only thing wrong was this application's own previous native operation.
 *
 * Declared as a nested enum of the controller rather than of [ConnectionAdapter], so it is
 * named `AutoModeController.AttemptOutcome`: the outcome is a property of the *controller's*
 * attempt, not of one adapter method, and `AndroidConnectionAdapter` already has to return it
 * without being nested inside this class.
 */
enum class AttemptOutcome {
    /** A tunnel was verified up. The only outcome that may count as success. */
    TUNNEL_UP,

    /**
     * The start was refused because the native slot is still held. The selected server was
     * not contacted and its health is unknown, so this must never advance a server cursor.
     */
    NATIVE_BUSY,

    /** The wait expired with no tunnel and no refusal. A genuine attempt failure. */
    TIMED_OUT,

    /**
     * AUTOCONNECT-AUDIT D-4: the stack reported a terminal failure for this attempt
     * before the budget expired.
     *
     * The armed wait used to complete only on "tunnel up" or "start refused", so a
     * connect that failed *fast* — a refused TCP connection, a TLS handshake the peer
     * rejected, a server that answers the VPNCONNECT watermark with something that is not
     * a SoftEther Hello — still cost the full per-attempt budget. Auto Mode then paid `T`
     * per wrong server, which is what turned a list of non-SoftEther endpoints into a slow,
     * silent walk.
     *
     * Distinct from [TIMED_OUT] on purpose: this is a verdict the stack delivered, so the
     * attempt is over and the slot is free. It is also the cheap post-watermark failure
     * that AUTOCONNECT-AUDIT D-6 asks to be separated from a genuine attempt.
     */
    NATIVE_ERROR,

    /** Local OpenVPN client/runtime failure; it must not penalize the selected endpoint. */
    LOCAL_ERROR,

    /** SSTP terminal error without safe endpoint attribution; record neutral history. */
    UNATTRIBUTED_ERROR,

    /**
     * v1.0.53 (§1.6.45) TASK B.6: the attempt could not be dialled at all because the
     * data it was selected on does not carry what the protocol needs. Today that is one
     * case: an OpenVPN server whose `.ovpn` profile bytes are absent.
     *
     * ## Why this is its own outcome
     *
     * The adapter used to `return` silently when the profile was missing. The connect
     * call therefore *looked* like it succeeded, `awaitArmedOutcome` waited out the full
     * per-attempt budget, and the attempt was reported as [TIMED_OUT] — which the
     * controller treats as evidence *about the server* (it records a wedge, see
     * AUTOCONNECT-AUDIT D-5). A stripped config is evidence about **our data**, not about
     * the endpoint, so a timeout was the wrong signal in both directions: it cost a full
     * budget and it blamed a server that was never contacted.
     *
     * ## What it must NOT do
     *
     * This is an ordinary attempt failure. It is **not** a cancellation and **not** a
     * terminal state: the run keeps its v1.0.37 no-terminal contract, rotates to the next
     * protocol on the same server, and never records a wedge for it. It also carries no
     * per-attempt timeout semantics of its own — the outcome is known before any wait
     * starts, so the budget is not consumed at all.
     *
     * Since TASK A gates OpenVPN usability on `openVpnConfigAvailable`, a production run
     * should never reach this outcome. It exists as defence in depth: if a future
     * selection path forgets the gate, the failure is immediate and correctly labelled
     * instead of silently expensive.
     */
    MISSING_CONFIG,
}

    companion object {
        /**
         * F.29: the safety bound on one history write.
         *
         * Not a quality threshold and not a retry policy — it exists so a database
         * locked by a concurrent server-list refresh cannot hold the success path
         * open indefinitely. On expiry the record is dropped and logged; the
         * connection result is untouched either way.
         */
        const val HISTORY_WRITE_TIMEOUT_MS: Long = 2_000L

        /**
         * BLOCK v1.0.69 PART 1C (OD-9): total persistence attempts for the
         * Connected record. A transient lock/failure gets a bounded retry; after
         * this many attempts the failure is logged and dropped.
         */
        const val HISTORY_MAX_ATTEMPTS: Int = 3

        /** OD-9: linear backoff between persistence attempts (milliseconds). */
        const val HISTORY_RETRY_BACKOFF_MS: Long = 300L

        /**
         * v1.0.61 (§1.6.59): the bound on the once-per-run history read.
         *
         * The read is advisory, so it must never be able to delay a run. 1500 ms is
         * chosen to sit **under** the 2 s write bound and under the 8 s per-attempt
         * budget: a read that cannot answer within a second and a half is a database
         * that is busy, and waiting longer would only delay the first dial without
         * improving the order. On expiry the run proceeds on the quality order, which
         * is exactly what a device with no history would do.
         */
        const val HISTORY_READ_TIMEOUT_MS: Long = 1_500L

        /**
         * Pure-JVM fallback for [attemptTimeoutMs], kept equal to the approved
         * fresh-install setting: 8 seconds, with a supported range of 5..30.
         *
         * Production injects a provider from [AutoModeEngine] that reads
         * `DataUtil.getAutoModeTimeoutSeconds()` for each protocol attempt, so
         * a setting change is applied without rebuilding the controller.
         * This constant is used only by direct construction (tests and library
         * callers) that do not supply the production provider.
         */
        const val DEFAULT_ATTEMPT_TIMEOUT_MS = 8_000L

        /**
         * v1.0.32 (AUTOCONNECT-FIX-2, BUG-B): how many `NATIVE_BUSY` refusals on the
         * SAME server, within ONE run, are evidence about that server rather than about
         * our own leftover native operation.
         *
         * Two, matching [WedgeTracker.EXCLUSION_THRESHOLD]'s reasoning: the first
         * refusal is routinely caused by the previous server's still-running native
         * operation, so one strike is not evidence about *this* endpoint. The second
         * refusal on the same server inside the same run cannot be explained that way —
         * the slot was reported released in between — so it is recorded as a wedge.
         *
         * This does NOT change the exclusion threshold; it only makes a refusal
         * countable at all. Before v1.0.32 `NATIVE_BUSY` never reached [recordWedge],
         * so a server that was refused on every protocol could never be excluded and
         * was re-selected indefinitely (DEVICE_VERIFY_AUTOCONNECT_FIX_REPORT.md §7).
         */

        /**
         * Protocol order used when no provider is supplied at all (library
         * callers / tests that do not model a user profile).
         *
         * This is NOT a runtime fallback: production always injects the user's
         * profile, and an empty *user* profile is a refusal, never this list.
         * It stays for callers that genuinely have no profile to offer.
         */
        val FALLBACK_PRIORITY: List<AutoModeProtocol> = listOf(
            AutoModeProtocol.SOFTETHER_UDP,
            AutoModeProtocol.SOFTETHER_TCP,
            AutoModeProtocol.OPENVPN_UDP,
            AutoModeProtocol.OPENVPN_TCP,
            AutoModeProtocol.MS_SSTP,
            AutoModeProtocol.L2TP_IPSEC,
        )

        const val ERROR_NO_SERVER = "no_compatible_server"
        const val ERROR_TEARDOWN_UNCONFIRMED = "vpn_teardown_unconfirmed"
        /** A run ended exceptionally while it still owned a CONNECTING state. */
        const val ERROR_ATTEMPT_ABORTED = "auto_mode_attempt_aborted"

        /** BLOCK v1.0.75 (D-2): every candidate of this session has been tried. */
        const val ERROR_NO_MORE_UNTRIED = "no_more_untried_servers"
        const val ERROR_VPN_PERMISSION = "vpn_permission_missing"

        /**
         * Stage 2F-F.28AA: Auto Connect stopped because this application's own previous
         * native operation is still unresolved, so no new native attempt could be admitted.
         *
         * Distinct from [ERROR_NO_SERVER] on purpose: no server was found to be
         * unreachable. Reporting that instead is what F.28Z identified as the misleading
         * outcome.
         */
        const val ERROR_NATIVE_UNRESOLVED = "native_operation_unresolved"

        /**
         * R8 (§11.13.3/§11.13.5, OQ-1/OQ-8): Auto Mode stopped reconnecting
         * because the reconnect burst entered its cooldown window. Kept as a
         * legacy message identifier for older UI translations; the controller no
         * longer publishes it as a permanent terminal state.
         *
         * Distinct from [ERROR_NO_SERVER] and [ERROR_NATIVE_UNRESOLVED]: the
         * server list was not proven exhausted, and no native slot was stuck.
         * The run was simply re-fired too many times in too short a window
         * ([RECONNECT_MAX_ATTEMPTS] within [RECONNECT_WINDOW_MS]), which is the
         * only guard preventing an unbounded reconnect loop when a server keeps
         * accepting a connection and then dropping it (§13 failure mode F5).
         */
        const val ERROR_RECONNECT_LIMIT = "ERROR_RECONNECT_LIMIT"

        /**
         * AUTOCONNECT-AUDIT D-2: how long a NATIVE_BUSY refusal waits for the previous
         * native operation to release the process-wide slot before declaring it stuck.
         *
         * The figure is derived from the per-attempt budget rather than guessed: a native
         * connect can still be in flight for several multiples of `conn->timeout_ms`,
         * because every blocking read on that side is bounded by that same figure. A wait
         * shorter than that reports "stuck" on an operation that is still working
         * normally — which is exactly the 2026-10-17 failure, where the run was abandoned
         * 27 ms before the native operation returned on its own.
         *
         * This is a BOUND, not a delay: the wait ends as soon as the slot is released
         * (measured on device: 313 ms after the native exit), so a healthy rotation is not
         * slowed by it. Only an operation that never returns pays the full figure.
         */
        const val NATIVE_SLOT_AWAIT_MS = 30_000L

        /**
         * AUTOCONNECT-AUDIT D-2: ceiling for the derived slot wait, so a very large
         * per-attempt budget cannot make the terminal give-up effectively unreachable.
         */
        const val NATIVE_SLOT_AWAIT_MAX_MS = 60_000L

        /**
         * R8 (§11.13.3, OQ-3): delay before the FIRST reconnect attempt, in
         * milliseconds.
         *
         * A tunnel that just died may still be unwinding at the native layer, so
         * an immediate redial would likely be refused as NATIVE_BUSY and waste a
         * retry cycle. 2 s is the observed typical native teardown time.
         *
         * Injected into the controller so the JVM suite can drive the reconnect
         * path without a real 2 s wait (there is no kotlinx-coroutines-test on
         * the classpath).
         */
        const val RECONNECT_INITIAL_DELAY_MS = 2_000L

        /**
         * R8 (§11.13.3, OQ-1): how many consecutive losses [AutoModeRecoveryPolicy]
         * absorbs before it inserts a pause.
         *
         * It is a *pause*, not a terminal: reaching it no longer publishes
         * [ERROR_RECONNECT_LIMIT] or abandons Auto Mode. That terminal is what
         * made "it connects and disconnects for a while and then just stops"
         * permanent.
         */
        const val RECONNECT_MAX_ATTEMPTS = 5

        /**
         * Rolling window for [RECONNECT_MAX_ATTEMPTS], in milliseconds
         * (10 minutes). Attempts older than this are forgotten, so the bound
         * is on recent churn rather than lifetime count.
         */
        const val RECONNECT_WINDOW_MS = 10L * 60L * 1000L

        /** Upper bound of the exponential backoff (2 minutes). */
        const val RECONNECT_MAX_RECOVERY_DELAY_MS = 2L * 60L * 1000L

        /**
         * Bounded pause after [RECONNECT_MAX_ATTEMPTS] consecutive losses.
         * Auto Mode resumes after this delay; it never enters a terminal dead
         * state because of transient server instability.
         */
        const val RECONNECT_PAUSE_MS = 60L * 1000L

        /**
         * The user enabled no protocol in Auto Connect Protocol Priority.
         * Distinct from [ERROR_NO_SERVER]: servers may well be available, there
         * is simply nothing the user allowed us to dial.
         */
        const val ERROR_NO_ENABLED_PROTOCOL = "no_enabled_protocol"

        /**
         * v1.0.42 (§1.6.35 / F2): no network is available at all.
         *
         * A **system-level** terminal, distinct from [ERROR_NO_SERVER]: the
         * servers were never blamed, so no attempt was made and no wedge was
         * recorded. §6.8.4's lead sentence already names "WiFi and data both
         * off" as a stop condition; this is the code path that enforces it.
         *
         * Before v1.0.42 an offline run dialled the whole list, marked every
         * server `TIMED_OUT`, and gave each one a [WedgeTracker] strike — two
         * such runs excluded every healthy server for the active Auto Mode session.
         */
        const val ERROR_NO_NETWORK = "no_network"

        /**
         * BLOCK v1.0.80: how long a run that stopped for lack of network keeps
         * waiting for connectivity to come back, and how often it looks.
         *
         * Before this, `ERROR_NO_NETWORK` was terminal: a mobile handover, a
         * tunnel drop or an airplane-mode blip ended the run and NOTHING ever
         * restarted it, even with Auto-Reconnect on — the app sat on
         * "disconnected" until the user pressed the button. The window is bounded
         * so a device that stays offline does not poll forever.
         */
        const val NETWORK_RETRY_WINDOW_MS: Long = 10 * 60 * 1000L
        const val NETWORK_RETRY_POLL_MS: Long = 2_000L
    }

    /**
     * Raised by the connection adapter when the OS-level VPN permission
     * is not granted â€” retrying other servers is pointless, the run must
     * stop with a dedicated error (Auto Mode Â§12/Â§18).
     */
    class VpnPermissionMissingException : RuntimeException("VPN permission not granted")

    private val _state = MutableStateFlow<AutoModeState>(AutoModeState.Disconnected)
    val state: StateFlow<AutoModeState> = _state

    /**
     * Optional UI-side hook fired on every state transition (used by the
     * engine to mirror the state into the status notification). Kept as a
     * plain callback so the controller stays JVM-unit-testable.
     */
    var onStateChange: ((AutoModeState) -> Unit)? = null
        set(value) {
            field = value
        }

    private fun setState(state: AutoModeState) {
        // v1.0.54 (§1.6.46) PART 1 / R-1: `skipInFlight` means exactly
        // "a Connected-state skip has been accepted and the machine has not
        // left Connected yet". Publishing any other state is the precise
        // moment that stops being true, so the flag's lifetime is owned here
        // instead of at the call sites.
        //
        // The first implementation cleared it inside the skip continuation,
        // just before launching the replacement run. That left the state
        // reading `Connected` with the flag already `false` for as long as
        // `adapter.disconnect()` and the list resolution took — a second press
        // in that window re-entered the Connected branch, cancelled the
        // continuation and dialled the list again. `duplicateSkipWhileConnected`
        // reproduces it on a real dispatcher and passed only when the timing
        // happened to favour the first press.
        if (state !is AutoModeState.Connected) {
            skipInFlight = false
            // BLOCK v1.0.69 PART 1A: leaving Connected closes the quality window.
            connectedAt = 0L
            connectedNetworkSnapshot = null
        }
        _state.value = state
        onStateChange?.invoke(state)
    }

    /** Â§13 single-job guard. */
    var job: Job? = null

    /**
     * BLOCK v1.0.80: the coroutine that watches for connectivity to return after
     * a run stopped with [ERROR_NO_NETWORK]. Kept apart from [job] so a user
     * [stop] cancels it explicitly and the run's own `job = null` does not.
     */
    private var networkRetryJob: Job? = null
        private set

    /**
     * v1.0.52 (§1.6.44) TASK B.3(a): the single-owner transition lock.
     *
     * `start()`, `stop()` and the skip/relaunch path used to be check-then-act:
     * each read `isRunning` (i.e. `job?.isActive`) and then assigned `job`. Two
     * callers arriving together — a double press, a UI press racing an
     * Auto-Reconnect, or a skip racing a press — could both read `false` and
     * both launch a run, which meant two loops dialling the same list and two
     * owners of one tunnel.
     *
     * Every mutation of [job] now happens while holding this monitor, so the
     * read and the write are one atomic transition. It is a plain monitor
     * rather than a `Mutex` on purpose: `start()`/`stop()` are called from the
     * UI thread and must stay non-suspending (the button contract asserts the
     * state immediately after the call returns).
     */
    private val transitionLock = Any()

    val isRunning: Boolean
        get() = job?.isActive == true

    /** Run ownership check; caller must hold transitionLock. */
    private fun isRunEpochCurrentLocked(expectedRunEpoch: Int): Boolean =
        sessionEpoch.get() == expectedRunEpoch

    /**
     * Publish a state only while the run that produced it still owns the session.
     * This closes the Stop + Start window for late, non-cooperative run completions.
     */
    private fun setStateForRun(expectedRunEpoch: Int, state: AutoModeState): Boolean =
        synchronized(transitionLock) {
            if (!isRunEpochCurrentLocked(expectedRunEpoch)) {
                adapter.log("[AUTO] Ignoring state publication from an ended run")
                false
            } else {
                setState(state)
                // onStateChange is a synchronous callback and may re-enter stop()
                // on this same monitor. Re-check ownership after it returns so a
                // callback-triggered Stop cannot make this stale publication look valid.
                val stillOwned = isRunEpochCurrentLocked(expectedRunEpoch)
                if (!stillOwned) {
                    adapter.log("[AUTO] Run ownership changed during state callback")
                }
                stillOwned
            }
        }

    @androidx.annotation.VisibleForTesting
    internal fun setStateForRunForTests(expectedRunEpoch: Int, state: AutoModeState): Boolean =
        setStateForRun(expectedRunEpoch, state)

    /** Abort the stale run immediately instead of letting it continue after a rejected publication. */
    private fun setStateForRunOrCancel(expectedRunEpoch: Int, state: AutoModeState) {
        if (!setStateForRun(expectedRunEpoch, state)) {
            throw CancellationException("Auto Mode run no longer owns the session")
        }
    }

    /** Reject a late return from a suspend provider before it mutates session-owned state. */
    private fun ensureRunEpochCurrentOrCancel(expectedRunEpoch: Int) {
        val current = synchronized(transitionLock) {
            isRunEpochCurrentLocked(expectedRunEpoch)
        }
        if (!current) {
            throw CancellationException("Auto Mode run no longer owns the session")
        }
    }

    /**
     * Perform a short mutation of session-owned state atomically with Stop/Start.
     * A standalone epoch check is insufficient: Stop could win between that
     * check and the subsequent write, allowing an ended run to corrupt the next
     * session's cursor, override list, or tried-server set.
     */
    private fun <T> withCurrentRun(expectedRunEpoch: Int, action: () -> T): T =
        synchronized(transitionLock) {
            if (!isRunEpochCurrentLocked(expectedRunEpoch)) {
                throw CancellationException("Auto Mode run no longer owns the session")
            }
            action()
        }

    /**
     * Clear the run slot only when the completing coroutine still owns it.
     * A cancelled run can unwind after Stop + a new Start; an unconditional
     * `job = null` would erase the newer run's handle and break single-run admission.
     */
    private fun clearRunJobIfOwned(expectedJob: Job?) {
        synchronized(transitionLock) {
            if (expectedJob != null && job === expectedJob) job = null
        }
    }

    /**
     * A coroutine completion handler is the final safety net for paths that
     * escape the run loop before publishing a terminal state (including an
     * unexpected exception in teardown/recovery). It is deliberately narrow:
     * only the still-current job, epoch and CONNECTING state may be repaired.
     * Normal returns and explicit Stop are untouched.
     */
    private fun terminalizeUnexpectedRunCompletion(
        expectedRunEpoch: Int,
        expectedJob: Job?,
        cause: Throwable?,
    ) {
        if (cause == null || expectedJob == null) return
        synchronized(transitionLock) {
            if (job !== expectedJob || !isRunEpochCurrentLocked(expectedRunEpoch)) return
            try {
                if (_state.value is AutoModeState.Connecting) {
                    adapter.log(
                        "[AUTO] Run completed exceptionally while CONNECTING; publishing terminal error " +
                            "(" + cause.javaClass.simpleName + ")",
                    )
                    setStateForRun(expectedRunEpoch, AutoModeState.Error(ERROR_ATTEMPT_ABORTED))
                }
            } finally {
                // A synchronous UI/notification callback must not strand the
                // completed Job in the admission slot or erase a replacement.
                if (job === expectedJob) job = null
            }
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun terminalizeUnexpectedRunCompletionForTests(
        expectedRunEpoch: Int,
        expectedJob: Job?,
        cause: Throwable?,
    ) = terminalizeUnexpectedRunCompletion(expectedRunEpoch, expectedJob, cause)

    @androidx.annotation.VisibleForTesting
    internal fun clearRunJobIfOwnedForTests(expectedJob: Job?) = clearRunJobIfOwned(expectedJob)

    /** Deterministic test seam for a late success after Stop. */
    @androidx.annotation.VisibleForTesting
    internal fun runEpochCurrentForTests(expectedRunEpoch: Int): Boolean =
        synchronized(transitionLock) { isRunEpochCurrentLocked(expectedRunEpoch) }

    @androidx.annotation.VisibleForTesting
    internal fun skipRequestedForTests(): Boolean = skipRequested.get()

    /**
     * Validate the Connected snapshot captured by a user Skip before it waited
     * for transitionLock. Must be called while holding transitionLock.
     */
    private fun isConnectedSkipSnapshotCurrentLocked(
        connectedState: AutoModeState.Connected?,
        observedSessionEpoch: Int,
        observedTunnelGeneration: Long,
    ): Boolean =
        sessionEpoch.get() == observedSessionEpoch &&
            connectedState != null &&
            _state.value === connectedState &&
            connectedTunnelGeneration.get() == observedTunnelGeneration

    /** Deterministic test seam for a Skip snapshot invalidated by Stop/reconnect. */
    @androidx.annotation.VisibleForTesting
    internal fun connectedSkipSnapshotCurrentForTests(
        connectedState: AutoModeState.Connected?,
        observedSessionEpoch: Int,
        observedTunnelGeneration: Long,
    ): Boolean = synchronized(transitionLock) {
        isConnectedSkipSnapshotCurrentLocked(
            connectedState,
            observedSessionEpoch,
            observedTunnelGeneration,
        )
    }

    /**
     * v1.0.52: [start]'s body, requiring [transitionLock] to be held.
     *
     * Extracted so the skip path can publish its continuation as the current
     * job in the same critical section — that is what closes the window between
     * `job = null` and the relaunch.
     */
    private fun startLocked() {
        if (isRunning) {
            adapter.log("[AUTO] start ignored: already running")
            return
        }
        // BLOCK v1.0.80: a run is starting now, so any pending connectivity retry
        // is redundant. Without this the retry would fire a second run right after
        // the first one began.
        networkRetryJob?.cancel()
        networkRetryJob = null
        // A user or network-retry start supersedes any pending recovery.
        recoveryJob?.cancel()
        recoveryJob = null
        installOwnedTunnelUserDisconnectHandler()
        job = scope.launch { runAutoMode() }
    }

    /**
     * VpnM Phase 3 "Cursor": 0-based position of the server currently being
     * attempted within the resolved (filtered + sorted) list, plus the size of
     * that list. [totalServerCount] stays 0 until a run resolves a list.
     *
     * Distinct from the per-run attempt counter carried by the Connecting
     * state: that one counts servers actually dialled, this one reports the
     * position in the full ordering, which is what makes "Try next server"
     * from #5 land on #6.
     */
    @Volatile
    var currentServerIndex: Int = -1

    /**
     * BLOCK v1.0.81 — the SESSION-wide attempt position.
     *
     * Pressing "Try next server" while connected tears the tunnel down and
     * starts a continuation run over the tail of the list. That run used to
     * report its own `attempt = 1, total = tail.size`, so the progress bar
     * jumped back to "Attempting server 1 of N" even though the user was
     * hundreds of servers into the list. These two counters survive a
     * continuation run: the bar reads "6 of 500" and keeps moving forward.
     *
     * Reset only by a FRESH start (the user pressing connect, or the reconnect
     * budget resetting); a skip-continuation and an Auto-Reconnect keep them.
     */
    private var sessionAttempts: Int = 0
    private var sessionTotal: Int = 0
        private set

    @Volatile
    var totalServerCount: Int = 0
        private set

    /**
     * v1.0.31 (OP-R6 / D-5), re-based on **identity** in v1.0.42 (§1.6.35 / F6):
     * the server after which the **next** run must start, instead of always
     * restarting at #1.
     *
     * ## What changed, and why this is a decision reversal
     *
     * v1.0.31 stored an integer index (`currentServerIndex + 1`) and accepted,
     * in this very KDoc, that "a re-sorted list can therefore shift the
     * position by one or more places … That is accepted: pinning a server
     * identity instead would silently skip a candidate that has since become
     * better, and the ordering is the contract (§6.6)."
     *
     * v1.0.42 overrides that decision (operator decision, OP-R6). The
     * continuation is now the server's stable identity — `ip|hostname`, the
     * same key [wedgeKey] gives the ledger. The two theories are both
     * defensible; identity wins because the position drift is the more
     * dangerous failure mode (silently continuing from a position that now
     * names a different server), and because the user's mental model is "the
     * next server", not "index N+1".
     *
     * **The trade-off is real and accepted**: a candidate that became *better*
     * in the new sort, and now sorts before the connected server, is skipped
     * by this continuation. It is not skipped for ever — the next fresh press
     * starts from the top.
     *
     * Note on the spec: §11.13.3 says "the **next server in the sorted list**"
     * — it does not require identity. This change is a tightening of that
     * requirement, recorded as an annotation in §11.13.3, not the enforcement
     * of text that was already there.
     *
     * ## Invariant
     *
     * - Set **only** by a button press taken while [AutoModeState.Connected]:
     *   the user pressed "Auto Connect" on a live tunnel, which means "move on
     *   from here", not "start over". The value is the identity of the server
     *   that connected ([connectedCandidate]).
     * - Consumed **exactly once**, at the top of [runAutoMode], and cleared
     *   there. Consuming at read time (rather than at a terminal branch) is
     *   deliberate: an internal restart that the user did not press — the R8
     *   Auto-Reconnect path calls [start] directly — must never inherit a stale
     *   position and silently skip servers.
     * - Cleared on every fresh start (a press from Disconnected/Error).
     * - If the identity is **not found** in the newly resolved list (the server
     *   dropped out of the dataset), the run starts from the top and logs that
     *   fallback — it never restarts silently.
     * - If the identity is the **last** server, the run starts no attempts and
     *   terminates with `ERROR_NO_SERVER`; that is the documented meaning of
     *   pressing the button while connected to the last server.
     */
    @Volatile
    private var resumeFromServerKey: String? = null

    /**
     * BLOCK v1.0.75 (D-3) — why the current run is up. Set by every start path
     * before the run is launched: [ConnectionOrigin.AUTO_CONNECT] for user
     * presses (the Next-Server continuations keep it), [ConnectionOrigin
     * .AUTO_RECONNECT] for the restart inside [onUnexpectedDisconnect]. Read
     * when the Connecting/Connected states are published.
     */
    @Volatile
    private var runOrigin: ConnectionOrigin = ConnectionOrigin.AUTO_CONNECT

    /**
     * BLOCK v1.0.75 (D-2) — the servers this SESSION has already tried, keyed
     * `ip|hostname` ([serverKey]). A session starts when the user starts Auto
     * Connect from Disconnected — and for a Try Next on a manual tunnel it
     * starts with the connected server as its first entry; it ends when the
     * user disconnects. The run loop adds every server it visits; Try-Next-
     * while-Connected picks the FIRST candidate of the run ordering that is
     * not in this set and supports an enabled protocol — and never wraps
     * silently once every candidate has been tried.
     */
    // A stable concurrent set: @Volatile on a mutable HashSet only publishes
    // the reference, not its internals, while stop()/disconnectNow() clear it
    // on the main thread and the run loop adds/iterates on Dispatchers.Default.
    private val sessionTriedKeys: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * User-requested skip of the current server (Try next server button).
     * - While Connecting: aborts the in-flight attempt and moves on.
     * - While Connected (the run is done but the connected watcher is
     *   armed): disconnects the live tunnel and starts a fresh run over
     *   the remaining candidates.
     * Outside a live run it just logs and returns.
     */
    private val skipRequested = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * v1.0.54 (§1.6.46) PART 1 / R-1: the Connected-branch skip is a single
     * atomic transition, and this flag is what makes re-entry visible.
     *
     * ## The defect this closes
     *
     * `skipToNextServer()`'s Connected branch tears the tunnel down and
     * relaunches the run asynchronously, but it deliberately does **not**
     * publish a new state: the state stays [AutoModeState.Connected] until the
     * replacement run reaches its first `Connecting`. Between those two moments
     * a second press of the same button re-enters the same branch, cancels the
     * continuation this branch just published, and launches another one. Two
     * independent runs then walk the same candidate list, and the observable
     * signature is one server dialled several times in one skip burst
     * (`[s2, s1, s1, s1, s1, s1]` in the failing report) plus the two
     * intermittently failing tests.
     *
     * ## The invariant
     *
     * - Set to `true` **inside** [transitionLock], before any asynchronous work
     *   starts, so the window in which the state still reads Connected is
     *   already covered.
     * - A skip arriving while it is `true` is **coalesced** — logged and
     *   dropped. The first skip is already doing exactly what the second one
     *   asks for, so dropping it loses no user intent.
     * - Cleared by [setState] whenever it publishes anything other than
     *   `Connected` — that publication is the exact moment the invariant stops
     *   holding — and explicitly by every path that ends a connection
     *   ([stop], [disconnectNow]).
     * - **Not** cleared when the replacement run starts. v1.0.54 shipped this
     *   KDoc saying the opposite while the code already did the right thing;
     *   clearing it there reopens the window. See [runAutoMode]'s first lines.
     * - Never set by any other path, so a normal run can never be blocked by a
     *   stale value.
     */
    @Volatile
    private var skipInFlight: Boolean = false

    fun skipToNextServer() {
        if (userDisconnectRequested.get()) {
            adapter.log("[AUTO] Skip ignored after explicit user disconnect")
            return
        }
        val current = _state.value
        val observedEntryEpoch = sessionEpoch.get()
        val connecting = current is AutoModeState.Connecting && isRunning
        val staleConnecting = current is AutoModeState.Connecting && !isRunning
        val isConnected = current is AutoModeState.Connected
        val isError = current is AutoModeState.Error

        if (staleConnecting) {
            // The screen can still display Connecting after the Auto Mode run
            // has already ended (for example, a service/tunnel loss racing the
            // controller state update). Do not reject the user's Try Next tap:
            // route it through the external-tunnel continuation, which requests
            // teardown before resolving and starting the next candidate.
            val tracker = GlobalVpnTracker.vpnState.value
            adapter.log("[AUTO] Stale Connecting state without an active run; recovering and trying next")
            skipFromExternal(tracker.serverIp, tracker.serverHost)
            return
        }

        if (!connecting && !isConnected && !isError) {
            // PART C / device finding V7: a manually-connected (externally-owned)
            // tunnel is live but this controller never ran, so its own `_state`
            // is still `Disconnected` while the app-wide tracker reports
            // CONNECTED. The Next-Server button must still advance from the
            // manually-connected server, exactly as the owned-Connected branch
            // below does — otherwise the button is dead the entire time a manual
            // tunnel is up (the precise V7 finding). Read the live tunnel's
            // identity from the single source of truth rather than from our own
            // (stale) state.
            val tracker = GlobalVpnTracker.vpnState.value
            if (tracker.status == VpnConnectionStatus.CONNECTED) {
                skipFromExternal(tracker.serverIp, tracker.serverHost)
                return
            }
            adapter.log("[AUTO] Skip requested but disconnected or inactive")
            return
        }

        if (connecting) {
            adapter.log("[AUTO] Skipping current server; trying next")
            val accepted = synchronized(transitionLock) {
                if (
                    sessionEpoch.get() != observedEntryEpoch ||
                    _state.value !== current ||
                    !isRunning
                ) {
                    false
                } else {
                    skipRequested.set(true)
                    true
                }
            }
            if (!accepted) {
                adapter.log("[AUTO] Ignoring stale connecting-skip request; session or state changed")
                return
            }
            adapterSkipSignal?.invoke()
            return
        }

        if (isConnected) {
            // BLOCK v1.0.69 PART 1A: the user is leaving a just-connected server.
            recordQualityRejectIfEligible(connectedCandidate)
            // v1.0.42 (§1.6.35 / F6): identity, not IP. The Next-Server
            // continuation uses the `ip|hostname` key, so the skip filter uses
            // the same one — an IP-only filter also drops a *different* server
            // that happens to share an IP (NAT / load balancer). Captured BEFORE
            // `connectedCandidate` is cleared below.
            val connectedState: AutoModeState.Connected? = current
            val currentKey = connectedCandidate?.let { serverKey(it) }
                ?: connectedState?.let { serverKey(it.ip, it.hostname) }
            // Captured before `connectedCandidate` is cleared below: the
            // continuation runs later on Dispatchers.Default and must not
            // re-read the cleared field (A3).
            val leavingKey = currentKey
            // Snapshot the session and exact connected tunnel before waiting for
            // transitionLock. Stop/disconnect or a replacement tunnel may win
            // between the state read above and this critical section.
            val observedSessionEpoch = sessionEpoch.get()
            val observedTunnelGeneration = connectedTunnelGeneration.get()
            adapter.log("[AUTO] Connected server skipped by user; trying next ($currentKey)")
            synchronized(transitionLock) {
                // The Connected snapshot is only permission to attempt this
                // transition, not proof that it is still current. A stale Next
                // press must not resurrect Auto Mode after Stop or target a
                // replacement tunnel that connected in the meantime.
                if (!isConnectedSkipSnapshotCurrentLocked(
                        connectedState,
                        observedSessionEpoch,
                        observedTunnelGeneration,
                    )
                ) {
                    adapter.log("[AUTO] Ignoring stale connected-skip request; session or tunnel changed")
                    return
                }
                // v1.0.54 (§1.6.46) PART 1 / R-1: the state is still Connected
                // here, so without this guard a second press would re-enter this
                // branch and cancel the continuation published below. Coalescing
                // is the correct semantic: the first skip already means "move on
                // from this server", and a second press cannot mean anything
                // stronger.
                if (skipInFlight) {
                    adapter.log("[AUTO] Skip already in flight; duplicate request ignored")
                    return
                }
                skipInFlight = true
                connectedWatcher?.cancel()
                connectedWatcher = null
                // R8: disarm BEFORE tearing down — this is a deliberate user move,
                // never an unexpected drop (path F).
                clearOwnedTunnelLossHandler()
                stopLivenessProbe()
                connectedCandidate = null
                job?.cancel()
                // v1.0.52 (§1.6.44) TASK B.3(a): the continuation is published as
                // the CURRENT job inside this critical section, so `job` is never
                // null while the skip is being prepared. Before this revision the
                // slot sat empty until the coroutine below called start(), which
                // left a window in which a second press could launch its own run —
                // two loops dialling the same list.
                val continuation = scope.launch(start = CoroutineStart.LAZY) {
                    val continuationJob = currentCoroutineContext()[Job]

                    fun ownsSkipLocked(): Boolean =
                        skipInFlight &&
                            !userDisconnectRequested.get() &&
                            job === continuationJob &&
                            sessionEpoch.get() == observedSessionEpoch

                    suspend fun ensureSkipOwnership() {
                        currentCoroutineContext().ensureActive()
                        val owned = synchronized(transitionLock) { ownsSkipLocked() }
                        if (!owned) {
                            throw CancellationException("Connected-skip continuation no longer owns the session")
                        }
                    }

                    adapter.disconnect()
                    ensureSkipOwnership()

                    // A connected-server skip is a hard engine handoff. The old
                    // VPN must have completed teardown before ANY replacement
                    // protocol is launched; otherwise its TUN/default route can
                    // remain active while the next engine starts (observed with
                    // SoftEther keepalives continuing during OpenVPN TCP retries).
                    // Check both engine families: SoftEther reports native cleanup
                    // through lastTeardownWasResolved(), while OpenVPN/SSTP publish
                    // their service teardown receipt through lastEngineTeardownConfirmed().
                    if (!adapter.lastTeardownWasResolved() || !adapter.lastEngineTeardownConfirmed()) {
                        adapter.log("[AUTO] Try-next aborted: previous VPN engine teardown is UNCONFIRMED")
                        synchronized(transitionLock) {
                            if (ownsSkipLocked()) {
                                job = null
                                setState(AutoModeState.Error(ERROR_TEARDOWN_UNCONFIRMED))
                            }
                        }
                        return@launch
                    }

                    // Resolve every suspendable input before touching session state.
                    val priorities = protocolPriorityProvider()
                    val history = loadHistory()
                    ensureSkipOwnership()
                    val networkType = safeNetworkType()
                    val exactWifiHistory = if (networkType == NetworkType.WIFI) {
                        loadWifiSsidHistory(wifiSsidProvider()).also { ensureSkipOwnership() }
                    } else {
                        emptyMap()
                    }
                    val throughputHistory = loadThroughputHistory(networkType)
                    ensureSkipOwnership()

                    val overrideSnapshot = synchronized(transitionLock) {
                        if (!ownsSkipLocked()) {
                            throw CancellationException("Connected-skip continuation was superseded")
                        }
                        overrideServers
                    }
                    val sourceServers = overrideSnapshot ?: serverProvider().also {
                        ensureSkipOwnership()
                    }
                    ensureSkipOwnership()
                    val all = sourceServers
                        .withMeasuredThroughput(priorities, history, throughputHistory)
                        .withActiveRtt(priorities)
                        .sortedForAutoConnect(history, networkType, wifiSsidHistory = exactWifiHistory)

                    var triedKeys = synchronized(transitionLock) {
                        if (!ownsSkipLocked()) {
                            throw CancellationException("Connected-skip continuation was superseded")
                        }
                        sessionTriedKeys.toSet()
                    }
                    var untried = all.filter {
                        serverKey(it) !in triedKeys &&
                            usableProtocols(it, priorities).isNotEmpty()
                    }

                    // BLOCK v1.0.85: a session boundary starts a new cycle while
                    // retaining the server being left, so Next still moves elsewhere.
                    if (untried.isEmpty()) {
                        triedKeys = synchronized(transitionLock) {
                            if (!ownsSkipLocked()) {
                                throw CancellationException("Connected-skip continuation was superseded")
                            }
                            sessionTriedKeys.clear()
                            if (leavingKey != null) sessionTriedKeys.add(leavingKey)
                            sessionAttempts = 0
                            sessionTotal = all.size
                            sessionTriedKeys.toSet()
                        }
                        untried = all.filter {
                            serverKey(it) !in triedKeys &&
                                usableProtocols(it, priorities).isNotEmpty()
                        }
                        adapter.log("[AUTO] All servers tried this session; starting a new cycle")
                    }

                    // Select the not-yet-tried tail from the same immutable snapshot.
                    val firstUntried = untried.firstOrNull()
                    val remaining = if (firstUntried == null) {
                        emptyList()
                    } else {
                        all.dropWhile { it !== firstUntried }
                            .filter { serverKey(it) !in triedKeys }
                    }

                    if (untried.isEmpty() || remaining.isEmpty()) {
                        val published = synchronized(transitionLock) {
                            if (!ownsSkipLocked()) {
                                false
                            } else {
                                // Clear the old handle BEFORE invoking the callback:
                                // a reentrant callback may legitimately start a new run.
                                job = null
                                setState(AutoModeState.Error(ERROR_NO_MORE_UNTRIED))
                                true
                            }
                        }
                        if (!published) {
                            adapter.log("[AUTO] Empty skip result superseded; preserving newer state")
                        } else {
                            adapter.log("[AUTO] No more untried servers in this session")
                        }
                    } else {
                        synchronized(transitionLock) {
                            if (!ownsSkipLocked()) {
                                adapter.log("[AUTO] Skip superseded by stop; not relaunching")
                            } else {
                                overrideServers = remaining
                                // A Next-Server continuation is a user-driven run.
                                runOrigin = ConnectionOrigin.AUTO_CONNECT
                                val nextRun = scope.launch(start = CoroutineStart.LAZY) {
                                    runAutoMode()
                                }
                                job = nextRun
                                nextRun.start()
                            }
                        }
                    }
                }
                job = continuation
                continuation.start()
            }
            return
        }

        if (isError) {
            val observedError = current as? AutoModeState.Error ?: return
            val observedErrorEpoch = sessionEpoch.get()
            adapter.log("[AUTO] Error state: advancing to next server")
            // The Error snapshot is only permission to attempt this transition.
            // Stop or a replacement state may win before this lock is acquired.
            synchronized(transitionLock) {
                if (sessionEpoch.get() != observedErrorEpoch || _state.value !== observedError) {
                    adapter.log("[AUTO] Ignoring stale error-state skip; session or state changed")
                    return
                }
                val remaining = remainingCandidates
                if (remaining.isEmpty()) {
                    adapter.log("[AUTO] No remaining servers; restarting from top")
                }
                // Override + start are one transition, and the Error snapshot is
                // revalidated in the same critical section.
                overrideServers = remaining.ifEmpty { null }
                startLocked()
            }
        }
    }

    /** Lets the adapter interrupt a blocked connect/await (e.g. cancel the service attempt). */
    private var adapterSkipSignal: (() -> Unit)? = null

    fun setSkipSignal(signal: (() -> Unit)?) {
        adapterSkipSignal = signal
    }

    /**
     * PART C / device finding V7: the Next-Server continuation for a tunnel this
     * controller does **not** own (a manual connect). The controller's own
     * `_state` is `Disconnected` in that case, so [skipToNextServer] routes here
     * instead of the owned-Connected branch. The behaviour mirrors that branch:
     * tear the live (external) tunnel down and launch a fresh Auto Connect run
     * over every server *except* the one the user manually connected to
     * (identified by `ip|hostname` from [GlobalVpnTracker]).
     *
     * The same [transitionLock]/[skipInFlight] coalescing applies, so a burst of
     * presses collapses into one continuation exactly as the owned branch does.
     * No `connectedWatcher` is armed and no `connectedCandidate` exists (we never
     * owned this tunnel), so only the stale OS callback is cleared before
     * teardown.
     *
     * The continuation is the **position after** the manual server, carried by
     * [resumeFromServerKey] and resolved against the list this skip re-sorts — not
     * "the list minus that server, from the top", which re-dialled every server the
     * user had already passed.
     *
     * Note: when the underlying stack did not report the server's host/ip to
     * [GlobalVpnTracker] (SoftEther/OpenVPN publish only `assignedIp`, not
     * `serverHost`/`serverIp`), the identity is unknown and the run starts from
     * the top of the list — still "move on from the manual tunnel", just without
     * a position to resume from. SSTP does publish `serverIp`, so it resumes
     * exactly. A future improvement is to populate `serverHost`/`serverIp` at
     * manual-connect time so the resume is exact for every stack.
     */
    private fun skipFromExternal(ip: String?, host: String?) {
        adapter.log("[AUTO] External/manual tunnel skipped by user; trying next")
        val currentKey = serverKey(ip, host)
        synchronized(transitionLock) {
            if (skipInFlight) {
                adapter.log("[AUTO] Skip already in flight; duplicate request ignored")
                return
            }
            skipInFlight = true
            // This path starts Auto Mode from an externally-owned/manual tunnel
            // without going through startLocked(). Install the notification-stop
            // handler before teardown so a tap on the old session's notification
            // can cancel this continuation rather than being lost in the handoff.
            installOwnedTunnelUserDisconnectHandler()
            clearOwnedTunnelLossHandler()
            stopLivenessProbe()
            job?.cancel()
            // Install the continuation before it can run, even with an immediate dispatcher.
            val continuation = scope.launch(start = CoroutineStart.LAZY) {
                val continuationJob = currentCoroutineContext()[Job]
                adapter.disconnect()
                currentCoroutineContext().ensureActive()
                val ownsSkip = synchronized(transitionLock) {
                    skipInFlight && !userDisconnectRequested.get() &&
                        job === continuationJob && continuationJob?.isActive == true
                }
                if (!ownsSkip) {
                    adapter.log("[AUTO] External skip superseded before candidate resolution")
                    return@launch
                }
                synchronized(transitionLock) {
                    if (!skipInFlight || job !== continuationJob || continuationJob?.isActive != true) {
                        return@launch
                    }
                    if (currentKey != serverKey(null, null)) {
                        sessionTriedKeys.clear()
                        sessionTriedKeys.add(currentKey)
                    }
                }
                val priorities = protocolPriorityProvider()
                val history = loadHistory()
                val networkType = safeNetworkType()
                val exactWifiHistory = if (networkType == NetworkType.WIFI) loadWifiSsidHistory(wifiSsidProvider()) else emptyMap()
                val throughputHistory = loadThroughputHistory(networkType)
                val all = (overrideServers ?: serverProvider())
                    .withMeasuredThroughput(priorities, history, throughputHistory)
                    .withActiveRtt(priorities)
                    .sortedForAutoConnect(history, networkType, wifiSsidHistory = exactWifiHistory)
                currentCoroutineContext().ensureActive()
                var triedKeys = synchronized(transitionLock) {
                    if (!skipInFlight || job !== continuationJob || continuationJob?.isActive != true) {
                        return@launch
                    }
                    sessionTriedKeys.toSet()
                }
                var untried = all.filter {
                    serverKey(it) !in triedKeys && usableProtocols(it, priorities).isNotEmpty()
                }
                if (untried.isEmpty()) {
                    triedKeys = synchronized(transitionLock) {
                        if (!skipInFlight || job !== continuationJob || continuationJob?.isActive != true) {
                            return@launch
                        }
                        sessionTriedKeys.clear()
                        if (currentKey != serverKey(null, null)) sessionTriedKeys.add(currentKey)
                        sessionAttempts = 0
                        sessionTotal = all.size
                        sessionTriedKeys.toSet()
                    }
                    untried = all.filter {
                        serverKey(it) !in triedKeys && usableProtocols(it, priorities).isNotEmpty()
                    }
                    adapter.log("[AUTO] All servers tried this session; starting a new cycle")
                }
                val remaining = all
                    .dropWhile { it !== untried.firstOrNull() }
                    .filter { serverKey(it) !in triedKeys }
                if (untried.isEmpty() || remaining.isEmpty()) {
                    val published = synchronized(transitionLock) {
                        if (!skipInFlight || job !== continuationJob || continuationJob?.isActive != true) {
                            false
                        } else {
                            adapter.log("[AUTO] No more untried servers in this session")
                            // Release the old continuation before the synchronous
                            // state callback can re-enter and start a newer run.
                            job = null
                            setState(AutoModeState.Error(ERROR_NO_MORE_UNTRIED))
                            true
                        }
                    }
                    if (!published) adapter.log("[AUTO] Empty skip result superseded; preserving newer state")
                } else {
                    synchronized(transitionLock) {
                        if (!skipInFlight || job !== continuationJob || continuationJob?.isActive != true) {
                            adapter.log("[AUTO] Skip superseded by stop; not relaunching")
                        } else {
                            overrideServers = remaining
                            runOrigin = ConnectionOrigin.AUTO_CONNECT
                            val nextRun = scope.launch(start = CoroutineStart.LAZY) { runAutoMode() }
                            job = nextRun
                            nextRun.start()
                        }
                    }
                }
            }
            job = continuation
            continuation.start()
        }
    }

    /**
     * Remaining compatible candidates of the current run, from the server
     * AFTER the currently connected one â€” used when the user skips a
     * CONNECTED server to continue with the next candidates without
     * retrying the ones already attempted.
     */
    @Volatile
    private var remainingCandidates: List<AutoModeCandidate> = emptyList()

    /**
     * While CONNECTED the main run has finished; this watcher monitors for
     * external tunnel disconnects / revocations.
     *
     * VpnM Phase 5. The pre-existing checks are passive: the stack's state
     * listener and GlobalVpnTracker both only report a loss when something
     * volunteers one. A tunnel that dies quietly never volunteers, so the UI
     * stays green. The active half is a real round trip through the tunnel
     * (see [TunnelLivenessProbe]): the watchdog fires when no such round trip
     * has completed for a while, which is the case the passive checks miss.
     */
    private fun startConnectedWatcher(protocol: AutoModeProtocol, tunnelGeneration: Long, attemptKey: Long) {
        connectedWatcher?.cancel()
        // A new tunnel invalidates the previous probe entirely.
        stopLivenessProbe()
        // Bind every loss callback to the exact Auto Mode session that owned
        // this tunnel. A callback already queued when the user presses Stop
        // must not capture the *new* epoch and schedule a fresh reconnect.
        val watcherEpoch = sessionEpoch.get()
        // Capture the exact tunnel owner, not only the wider Auto Mode session.
        // Reconnects intentionally retain sessionEpoch, so epoch alone cannot
        // distinguish a delayed callback from the tunnel that just got replaced.
        val watchedCandidate = connectedCandidate
        val lossHandlerLease = TunnelStateWatcher.installTunnelLossHandler { lease ->
            // Record ownership before the registry makes this handler visible.
            ownedTunnelLossHandlerLease.set(lease)
            val handler: () -> Unit = {
                if (_state.value is AutoModeState.Connected &&
                    !userDisconnectRequested.get() &&
                    sessionEpoch.get() == watcherEpoch &&
                    connectedTunnelGeneration.get() == tunnelGeneration
                ) {
                    // A-4 (path A): an OS-level revocation is an event, so this is
                    // the fastest detector — but it is the only one that must not
                    // assume it runs inside the watcher coroutine.
                    reportArmedTunnelLoss(
                        "[AUTO] Tunnel disconnected externally / revoked by system",
                        watchedCandidate,
                        HistoryFailureReason.LOST_EXTERNAL,
                        expectedEpoch = watcherEpoch,
                        expectedTunnelGeneration = tunnelGeneration,
                        expectedHandlerLease = lease,
                    )
                }
            }
            handler
        }
        val probe = livenessProbeFactory?.let { factory ->
            factory(scope).also { it.start(protocol) }
        }
        livenessProbe = probe
        val watchdog = if (probe != null) TunnelLivenessWatchdog() else null
        // Liveness deadlines must use a monotonic clock. Wall time can jump
        // when Android synchronizes the clock or the user changes it, which
        // must never shorten or extend a tunnel-silence decision.
        val watcherStartedAtMs = System.nanoTime() / 1_000_000L
        // The tunnel was just verified, so proof is fresh by definition.
        watchdog?.onProvenAlive(watcherStartedAtMs)
        connectedWatcher = scope.launch {
            val graceMs = rampupGraceMsProvider()
            val graceUntil = watcherStartedAtMs + graceMs
            var trackerMismatchLogged = false
            if (graceMs > 0) {
                adapter.log("[AUTO] Liveness grace ${graceMs / 1000}s while the multi-connection ramp-up settles")
            }
            while (currentCoroutineContext().isActive) {
                kotlinx.coroutines.delay(1000)
                if (_state.value !is AutoModeState.Connected) break
                val trackerConnected = isGlobalVpnConnected()
                val attemptOwnerCurrent = adapter.isCurrentAutoModeTunnelOwner(attemptKey, protocol)
                // GlobalVpnTracker is fed by the same service callback chain as
                // the Auto Mode watcher. A missing/late CONNECTED callback can
                // therefore leave the tracker DISCONNECTED while Android already
                // owns a live VPN Network. On API levels where owner-UID proof is
                // available, independently verify that exact attempt before
                // treating the tracker bit as a loss verdict.
                val osTunnelCurrent = trackerConnected ||
                    adapter.isOwnTunnelEstablishedForAttempt(attemptKey, protocol)
                if (!attemptOwnerCurrent || !osTunnelCurrent) {
                    val ownerReplaced = !attemptOwnerCurrent
                    val lossReason = if (ownerReplaced) {
                        HistoryFailureReason.LOST_OWNER_REPLACED
                    } else {
                        HistoryFailureReason.LOST_PASSIVE
                    }
                    val lossMessage = if (ownerReplaced) {
                        "[AUTO] Active Auto Mode service owner no longer matches this tunnel"
                    } else {
                        "[AUTO] Global tracker disconnected and OS no longer confirms this attempt's VPN"
                    }
                    reportArmedTunnelLoss(
                        lossMessage,
                        watchedCandidate,
                        lossReason,
                        expectedEpoch = watcherEpoch,
                        expectedTunnelGeneration = tunnelGeneration,
                        expectedHandlerLease = lossHandlerLease,
                    )
                    break
                }
                if (!trackerConnected && !trackerMismatchLogged) {
                    trackerMismatchLogged = true
                    adapter.log(
                        "[AUTO] GlobalVpnTracker has not published CONNECTED, but Android and " +
                            "the exact service owner confirm this tunnel is still live",
                    )
                }
                // Active liveness: only consulted after the passive checks pass,
                // so a genuine OS-level loss is still reported first.
                val wd = watchdog
                // This watcher must only consume proof from the probe created for
                // its own tunnel. Reading the mutable controller field here lets a
                // cancelled-but-not-yet-finished old watcher consume the replacement
                // tunnel's one-shot proof during a reconnect race.
                val activeProbe = probe
                if (wd != null && activeProbe != null) {
                    val now = System.nanoTime() / 1_000_000L
                    if (isScreenOffOrDeviceIdle()) {
                        // Do not spend the liveness silence budget while Android
                        // defers background network activity in deep Doze. Refresh
                        // the watchdog baseline; on exit, fresh probes must prove
                        // life before another silence window can expire.
                        wd.onProvenAlive(now)
                    } else if (activeProbe.consumeRouteNotApplicable()) {
                        // No configured public endpoint currently has a winning
                        // route through this exact VPN Network (or ownership is
                        // unknown). This is NOT a failed probe: keep passive
                        // ownership/revocation checks active without spending the
                        // active silence budget. The probe re-reads routes on its
                        // next round, so a later handover can restore eligibility.
                        wd.onNotApplicable(now)
                    } else if (activeProbe.consumeProof()) {
                        wd.onProvenAlive(now)
                    } else if (now < graceUntil) {
                        // Ramp-up grace: the additional connections are still being
                        // opened, so a silent probe here is expected, not a verdict.
                        // (See BLOCK v1.0.80 for the device measurement.)
                    } else if (wd.onSample(now)) {
                        reportArmedTunnelLoss(
                            "[AUTO] No proof of life for " +
                                "${TunnelLivenessWatchdog.DEFAULT_SILENCE_TIMEOUT_MS}ms; " +
                                "tunnel considered lost",
                            watchedCandidate,
                            HistoryFailureReason.LOST_SILENT,
                            expectedEpoch = watcherEpoch,
                            expectedTunnelGeneration = tunnelGeneration,
                            expectedHandlerLease = lossHandlerLease,
                        )
                        break
                    }
                }
            }
        }
    }

    /**
     * BLOCK v1.0.80: after a run stopped because the device had no network, wait
     * for connectivity and start again — without the user having to press
     * anything.
     *
     * The rule the operator asked for: if the USER did not disconnect, a lost
     * tunnel (or a lost network) must be retried. [stop] and [disconnectNow] are
     * the only things that express "the user disconnected", and both cancel this
     * job, so an explicit disconnect still ends the retrying.
     *
     * Cancellable and bounded: it re-checks [isNetworkAvailable] every
     * [NETWORK_RETRY_POLL_MS] for at most [NETWORK_RETRY_WINDOW_MS], then gives
     * up quietly (the state stays [ERROR_NO_NETWORK]).
     */
    /**
     * A lost physical uplink is not a server verdict. Tear down the in-flight
     * stack, publish the no-network state, and let the existing retry owner
     * resume the run when connectivity returns.
     */
    private suspend fun stopForNetworkLoss(stage: String, expectedEpoch: Int) {
        adapter.log("[AUTO] Physical internet lost $stage; cancelling current attempt without server penalty")
        withContext(NonCancellable) { adapter.disconnect() }
        // A stop may arrive while teardown is non-cancellable. Do not publish
        // ERROR_NO_NETWORK over the user's Disconnected state or arm a retry
        // using the post-stop epoch.
        val stillCurrent = synchronized(transitionLock) {
            if (sessionEpoch.get() != expectedEpoch) {
                false
            } else {
                // Publish the terminal state and release the run slot under the
                // same lock as stop(). Otherwise a stop could land just after
                // the epoch check and have its Disconnected state overwritten.
                // Release the completed run before invoking the synchronous
                // callback; a callback may legitimately admit a replacement run.
                job = null
                setState(AutoModeState.Error(ERROR_NO_NETWORK))
                true
            }
        }
        if (!stillCurrent) {
            adapter.log("[AUTO] Network-loss handling superseded by user stop")
            return
        }
        scheduleNetworkRetry(expectedEpoch)
    }

    /**
     * Admit a connectivity-triggered retry atomically with user stop/disconnect.
     * The epoch check MUST be inside transitionLock: checking it in the retry
     * coroutine and then calling start() leaves a cross-thread check-then-act
     * race in which stop() can finish immediately before the retry starts.
     */
    private fun startNetworkRetryIfCurrent(expectedEpoch: Int): Boolean =
        synchronized(transitionLock) {
            if (userDisconnectRequested.get() || sessionEpoch.get() != expectedEpoch ||
                isRunning || !autoReconnectEnabled() || !isNetworkAvailable()
            ) {
                return@synchronized false
            }
            pendingReconnectServer = null
            pendingReconnectProtocol = null
            pendingReconnectAvoidServerKey = null
            overrideServers = remainingCandidates.ifEmpty { null }
            runOrigin = ConnectionOrigin.AUTO_RECONNECT
            startLocked()
            true
        }

    /** Test seam for the stale-retry admission invariant. */
    @androidx.annotation.VisibleForTesting
    internal fun startNetworkRetryIfCurrentForTests(expectedEpoch: Int): Boolean =
        startNetworkRetryIfCurrent(expectedEpoch)

    /**
     * Atomically publish a delayed recovery run with the same lock/epoch
     * ownership used by user stop. The final validation and start must not be
     * split across a check followed by start(), or a stop can win between them
     * and the old recovery can resurrect the session.
     */
    private suspend fun startRecoveryIfCurrent(
        expectedEpoch: Int,
        additionalGuard: () -> Boolean = { true },
        prepare: () -> Unit,
    ): Boolean {
        val self = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
        return synchronized(transitionLock) {
            if (
                userDisconnectRequested.get() ||
                sessionEpoch.get() != expectedEpoch ||
                isRunning ||
                !autoReconnectEnabled() ||
                !isNetworkAvailable() ||
                !additionalGuard()
            ) {
                false
            } else {
                if (recoveryJob === self) recoveryJob = null
                prepare()
                startLocked()
                true
            }
        }
    }

    /** Test seam for stale recovery admission. */
    @androidx.annotation.VisibleForTesting
    internal suspend fun startRecoveryIfCurrentForTests(
        expectedEpoch: Int,
        additionalGuard: () -> Boolean = { true },
    ): Boolean = startRecoveryIfCurrent(
        expectedEpoch = expectedEpoch,
        additionalGuard = additionalGuard,
        prepare = {},
    )

    private fun scheduleNetworkRetry(expectedEpoch: Int = sessionEpoch.get()) {
        // The epoch check, previous-job cancellation and new-job publication are
        // one ownership transition. Without the lock, a stale scheduler can pass
        // its epoch check, pause while Stop/new Start run, then cancel the newer
        // session's retry and overwrite its handle.
        val retryJob = synchronized(transitionLock) {
            if (sessionEpoch.get() != expectedEpoch) {
                adapter.log("[AUTO] Session ended before network retry could be armed")
                return
            }
            // A state callback may synchronously start a replacement run
            // after the previous run releases its slot but before its caller
            // reaches this scheduler. Do not publish a retry alongside that run.
            // This check belongs under transitionLock with the job-slot mutation:
            // a separate isRunning check would reopen the same start/retry race.
            if (isRunning) {
                adapter.log("[AUTO] A run is already active; not arming a network retry")
                return
            }
            if (!autoReconnectEnabled()) {
                adapter.log("[AUTO] No network; Auto-Reconnect is off, not waiting for it")
                return
            }
            networkRetryJob?.cancel()
            val epoch = expectedEpoch
            scope.launch(start = CoroutineStart.LAZY) {
                adapter.log(
                    "[AUTO] No network; waiting up to ${NETWORK_RETRY_WINDOW_MS / 60_000} min " +
                        "for connectivity before retrying",
                )
                // This is an elapsed-time budget, not a calendar timestamp.
                // Wall-clock sync or a manual clock change must not shorten or
                // extend the bounded offline-retry window.
                val deadlineNanos = System.nanoTime() + NETWORK_RETRY_WINDOW_MS * 1_000_000L
                while (System.nanoTime() < deadlineNanos) {
                    delay(NETWORK_RETRY_POLL_MS)
                    if (!currentCoroutineContext().isActive) return@launch
                    if (userDisconnectRequested.get() || TunnelStateWatcher.consumeCurrentUserInitiatedDisconnect()) {
                        adapter.log("[AUTO] User stopped Auto Mode during network-retry wait")
                        return@launch
                    }
                    if (sessionEpoch.get() != epoch) {
                        adapter.log("[AUTO] Session ended; dropping the network retry")
                        return@launch
                    }
                    if (isRunning) {
                        adapter.log("[AUTO] A run is already active; dropping the network retry")
                        return@launch
                    }
                    // Auto-Reconnect is a live setting. Disabling it while the
                    // device is offline must revoke an already-armed retry too.
                    if (!autoReconnectEnabled()) {
                        adapter.log("[AUTO] Auto-Reconnect was disabled while waiting; dropping the network retry")
                        return@launch
                    }
                    if (!isNetworkAvailable()) continue
                    if (sessionEpoch.get() != epoch) {
                        adapter.log("[AUTO] Session ended; dropping the network retry")
                        return@launch
                    }
                    if (startNetworkRetryIfCurrent(epoch)) {
                        adapter.log("[AUTO] Network is back; reconnecting")
                        return@launch
                    }
                    if (sessionEpoch.get() != epoch) {
                        adapter.log("[AUTO] Session ended; dropping the network retry")
                        return@launch
                    }
                    if (isRunning) {
                        adapter.log("[AUTO] A run is already active; dropping the network retry")
                        return@launch
                    }
                    // Connectivity may have disappeared between the outer check and
                    // the atomic admission check. Keep waiting within the same bound.
                }
                adapter.log(
                    "[AUTO] Network did not return within ${NETWORK_RETRY_WINDOW_MS / 60_000} min; " +
                        "stopping",
                )
            }.also { networkRetryJob = it }
        }
        // Start only after publishing ownership. If Stop wins after the lock is
        // released, it cancels this lazy Job and start() becomes a no-op.
        retryJob.start()
    }

    @androidx.annotation.VisibleForTesting
    internal fun scheduleNetworkRetryForTests(expectedEpoch: Int) =
        scheduleNetworkRetry(expectedEpoch)

    @androidx.annotation.VisibleForTesting
    internal fun networkRetryJobForTests(): Job? =
        synchronized(transitionLock) { networkRetryJob }

    /**
     * A-4 (§3.4): the one place an armed-tunnel loss becomes an
     * Auto-Reconnect.
     *
     * Before A-4 each of the three armed paths in [startConnectedWatcher]
     * repeated the same five disarm lines inline — and the copies had already
     * drifted: path A nulled `TunnelStateWatcher.onTunnelLost` *before*
     * `stopLivenessProbe()`, path C after it, and paths B/C called
     * [onUnexpectedDisconnect] directly from the watcher coroutine while path A
     * wrapped it in a fresh `scope.launch`. Three copies of a teardown sequence
     * is how a half-disarmed watcher (probe still running, callback still
     * armed) gets shipped.
     *
     * This funnel fixes the order once: cancel the poll, drop the reference,
     * stop the probe, disarm the OS callback, then hand off. The
     * *detection* latency is intentionally NOT unified — path A is an event
     * (immediate), path B a 1 s passive poll, path C the watchdog's silence
     * timeout. Each is the cheapest correct detector for its own failure mode;
     * flattening them (polling at event speed) would delete the passive net
     * that catches a quiet death. What is unified is everything after
     * detection, which is where the replay risk lived.
     *
     * Safe to call from any thread: the OS callback (path A) arrives on a
     * ConnectivityManager thread, so the follow-up is dispatched through
     * [scope] rather than assumed to already be in a coroutine.
     */
    private fun reportArmedTunnelLoss(
        reason: String,
        dropped: AutoModeCandidate?,
        lossReason: String = HistoryFailureReason.UNKNOWN,
        expectedEpoch: Int = sessionEpoch.get(),
        expectedTunnelGeneration: Long = connectedTunnelGeneration.get(),
        expectedHandlerLease: Long = 0L,
    ) {
        if (userDisconnectRequested.get() || TunnelStateWatcher.consumeCurrentUserInitiatedDisconnect()) return

        // Serialize ownership of the loss event with stop()/disconnectNow().
        //
        // Checking the epoch and Connected state outside transitionLock is not
        // sufficient: a callback can pass both checks, then lose the race to a
        // manual disconnect which clears the candidate/protocol/uptime fields.
        // The callback would still win lossReported and could write a phantom
        // CONNECTION_LOST event for a deliberately closed tunnel. The epoch
        // guard would prevent reconnect, but it cannot undo that bad history.
        //
        // Claiming and snapshotting the event under the same lock as explicit
        // teardown gives the race a single ordering: either the loss owns the
        // connected session first, or the user disconnect owns it first.
        synchronized(transitionLock) {
            // Reject a callback from a tunnel/session that the user has already
            // stopped. Never capture the current epoch here: a late SSTP callback
            // must not be blessed with the post-Stop epoch.
            if (expectedEpoch != sessionEpoch.get()) {
                adapter.log("[AUTO] Ignoring tunnel-loss callback from an ended session")
                return
            }
            if (expectedTunnelGeneration != connectedTunnelGeneration.get()) {
                adapter.log("[AUTO] Ignoring tunnel-loss callback from a replaced tunnel")
                return
            }
            if (_state.value !is AutoModeState.Connected) {
                adapter.log("[AUTO] Ignoring tunnel-loss callback without an Auto Mode-owned tunnel")
                return
            }
            // A callback may already be queued on an OS thread when a user Skip
            // disarms the watcher. Skip deliberately keeps the public state and
            // tunnel generation at Connected until teardown finishes, and clears
            // connectedCandidate as soon as it owns the transition. Therefore
            // this guard must precede the dropped-candidate null check as well as
            // the lossReported CAS; otherwise the callback is merely classified
            // as an unowned loss and the race is not explicitly fenced.
            if (skipInFlight) {
                adapter.log("[AUTO] Ignoring tunnel-loss callback during user Skip")
                return
            }
            if (dropped == null) {
                adapter.log("[AUTO] Ignoring tunnel-loss callback without an Auto Mode-owned tunnel")
                return
            }

            // v1.0.88: exactly one loss report per established tunnel. The OS
            // callback, passive poll and liveness watchdog may race; CAS remains
            // the once-per-tunnel guard while transitionLock also serializes the
            // claim against explicit user teardown.
            if (!lossReported.compareAndSet(false, true)) {
                adapter.log("[AUTO] Duplicate loss report ignored (already handling this drop)")
                return
            }
            adapter.log(reason)
            connectedWatcher?.cancel()
            connectedWatcher = null
            stopLivenessProbe()
            if (expectedHandlerLease != 0L) {
                TunnelStateWatcher.clearTunnelLossHandler(expectedHandlerLease)
                ownedTunnelLossHandlerLease.compareAndSet(expectedHandlerLease, 0L)
            } else {
                clearOwnedTunnelLossHandler()
            }

            // Snapshot the server/protocol/network tuple before any state
            // transition can clear its members. The loss record is a distinct,
            // neutral event; it does not erase the earlier CONNECTED record.
            val droppedProtocol = connectedProtocolForHistory
            val droppedNetworkSnapshot = connectedNetworkSnapshot
            val droppedUptimeMs = connectedAt.takeIf { it > 0L }
                ?.let { (System.currentTimeMillis() - it).coerceAtLeast(0L) } ?: 0L
            val ambiguousRecoveryDelayMs = if (TunnelLossPolicy.isAmbiguous(lossReason)) {
                ambiguousLossBackoff.recordLoss(droppedUptimeMs)
            } else {
                0L
            }
            connectedProtocolForHistory = null
            connectedNetworkSnapshot = null
            recordLoss(dropped, lossReason, droppedProtocol, droppedNetworkSnapshot)

            // Loss attribution controls server quarantine and candidate ordering,
            // not the user's reconnect allowance. Every actual redial remains
            // charged to its server/protocol pair, even if the later loss is
            // ambiguous; otherwise a flapping tunnel can redial forever.
            if (TunnelLossPolicy.shouldQuarantine(lossReason)) {
                noteTunnelUptime(dropped, droppedProtocol)
            } else {
                adapter.log("[AUTO] Loss cause is ambiguous ($lossReason); server/protocol quarantine not applied")
            }
            // launchRecovery uses the same transitionLock. A concurrent Stop
            // after this point will see and cancel the owned recovery job; a Stop
            // before this point makes the epoch/state checks reject the callback.
            launchRecovery(dropped, droppedProtocol, expectedEpoch, lossReason, ambiguousRecoveryDelayMs)
        }
    }
    /**
     * Record uptime only after [TunnelLossPolicy] has admitted explicit
     * server-attributable evidence. Generic OS revocation, tracker loss and
     * transport-probe silence do not reach this function. Must run BEFORE the
     * Disconnected state is published, because [setState] clears [connectedAt]
     * on leaving Connected.
     */
    private fun noteTunnelUptime(
        dropped: AutoModeCandidate?,
        protocol: AutoModeProtocol?,
    ) {
        if (dropped == null || protocol == null) return
        val startedAt = connectedAt
        if (startedAt <= 0L) return
        val uptime = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
        // Quarantine the failing server/protocol pair, not the whole server.
        // Otherwise repeated short-lived UDP sessions suppress a healthy TCP
        // option on that server, defeating per-protocol recovery.
        val cooldown = quarantine.onTunnelLost(quarantineKey(dropped, protocol), uptime)
        if (cooldown > 0L) {
            adapter.log(
                "[AUTO] ${dropped.hostname ?: dropped.ip ?: "server"}/${protocol.id} dropped after " +
                    "${uptime / 1000}s; protocol quarantined for ${cooldown / 1000}s",
            )
        }
    }

    private fun quarantineKey(server: AutoModeCandidate, protocol: AutoModeProtocol): String =
        "${serverKey(server)}|${protocol.id}"

    private fun isCandidateQuarantined(server: AutoModeCandidate, priorities: List<AutoModeProtocol>): Boolean {
        val usable = usableProtocols(server, priorities)
        return usable.isNotEmpty() && usable.all { protocol ->
            quarantine.isQuarantined(quarantineKey(server, protocol))
        }
    }

    /** Owned launch point for every Auto-Reconnect decision. */
    private fun launchRecovery(
        dropped: AutoModeCandidate?,
        protocol: AutoModeProtocol?,
        epoch: Int,
        lossReason: String,
        minimumRecoveryDelayMs: Long,
    ) {
        synchronized(transitionLock) {
            recoveryJob?.cancel()
            recoveryJob = scope.launch {
                onUnexpectedDisconnect(dropped, epoch, protocol, lossReason, minimumRecoveryDelayMs)
            }
        }
    }

    /**
     * R8 (§11.13.3, D1): the single funnel for an **unexpected** disconnect of a
     * tunnel Auto Mode itself established. Called only from the armed paths in
     * [startConnectedWatcher] (via [reportArmedTunnelLoss]) — never from
     * [stop], [disconnectNow] or [skipToNextServer], which disarm the watcher
     * before tearing down precisely so their deliberate teardown is not
     * mistaken for a loss.
     *
     * Steps, in order:
     *  1. OQ-7 manual precedence — if someone else is connecting, stand down;
     *  2. OQ-6 setting — if DISABLED, stay disconnected;
     *  3. OQ-1 loop guard — bound recent reconnects;
     *  4. publish [AutoModeState.Disconnected] once the follow-up decision is
     *     known, so a consumer that observes Disconnected is guaranteed to be
     *     observing a settled decision rather than the 2 s window before one;
     *  5. OQ-3 settle delay, then either prioritize a server after confirmed
     *     server evidence or move an ambiguously dropped server behind alternatives.
     *
     * @param droppedServer the candidate Auto Mode was connected to (may be null
     *   if the success record was somehow unavailable — then the reconnect simply
     *   runs over [remainingCandidates]).
     */
    private suspend fun onUnexpectedDisconnect(
        droppedServer: AutoModeCandidate?,
        epoch: Int = sessionEpoch.get(),
        droppedProtocol: AutoModeProtocol? = null,
        lossReason: String = HistoryFailureReason.UNKNOWN,
        minimumRecoveryDelayMs: Long = 0L,
    ) {
        if (userDisconnectRequested.get()) return
        // The synchronous decision and its Disconnected publication must be
        // atomic with Stop/start. Otherwise an old recovery coroutine can pass
        // its first epoch check, lose to Stop + a fresh user start, and publish
        // Disconnected over the new run before it reaches the cancellable delay.
        val recoveryDecision = synchronized(transitionLock) {
            // A user stop wins over any loss callback captured before it.
            if (userDisconnectRequested.get()) return
            // A stale callback from an older attempt must never decide anything.
            if (epoch != sessionEpoch.get()) {
                adapter.log("[AUTO] Ignoring Auto-Reconnect callback from an older session")
                return
            }

            // OQ-7: a connect/teardown that is still IN FLIGHT owns the tunnel; do not
            // race it. A merely CONNECTED tracker does not block us — that is either
            // our own tunnel (which we are here because we just lost) or one the OS is
            // about to tear down.
            if (isConnectingToAnotherServer(droppedServer)) {
                adapter.log("[AUTO] Another server is connecting; skipping Auto-Reconnect")
                setState(AutoModeState.Disconnected)
                return
            }

            // OQ-6: the setting governs behaviour AFTER a drop.
            if (!autoReconnectEnabled()) {
                adapter.log("[AUTO] Auto-Reconnect is disabled; staying disconnected")
                setState(AutoModeState.Disconnected)
                return
            }

            // Recovery policy: bounded exponential backoff with jitter. The old
            // rolling-window terminal (ERROR_RECONNECT_LIMIT) is deliberately
            // replaced: a bad run of servers pauses and resumes, it no longer
            // leaves Auto Mode permanently dead.
            val plan = recoveryPolicy.recordFailure()

            // Each (server, protocol) pair owns an independent reconnect allowance.
            // A failed OpenVPN TCP retry must not consume OpenVPN UDP, SoftEther or SSTP.
            val droppedKey = droppedServer?.let { candidate ->
                droppedProtocol?.let { serverProtocolRetryKey(candidate, it) }
            }
            val retryLimit = maxAttemptsPerServer().coerceAtLeast(1)
            val retryDecision = if (droppedKey == null) {
                0 to false
            } else {
                synchronized(reconnectLock) {
                    val alreadyUsed = attemptsPerServerProtocol[droppedKey] ?: 0
                    (alreadyUsed + 1) to (alreadyUsed >= retryLimit)
                }
            }
            val attemptsOnDropped = retryDecision.first
            val protocolBudgetSpent = retryDecision.second

            adapter.log(
                "[AUTO] Unexpected disconnect: ${droppedServer?.hostname ?: droppedServer?.ip ?: "unknown"}; " +
                    (if (plan.paused) "pausing before recovery" else "reconnecting") +
                    " (attempt ${plan.consecutiveFailures}/$RECONNECT_MAX_ATTEMPTS, delay ${maxOf(plan.delayMs, minimumRecoveryDelayMs)}ms" +
                    (if (droppedKey != null) ", server/protocol retry $attemptsOnDropped/$retryLimit" +
                        (droppedProtocol?.let { " after ${it.id}" } ?: "") else "") +
                    ")",
            )
            if (protocolBudgetSpent) {
                adapter.log(
                    "[AUTO] ${droppedServer?.hostname ?: droppedServer?.ip ?: "unknown"} " +
                        "reached $retryLimit reconnect attempt(s) for ${droppedProtocol?.id ?: "unknown protocol"}; " +
                        "that server/protocol pair will be skipped",
                )
            }

            // A-5 (§3.5): the decision is final at this point — every check above
            // has passed — so the state is published exactly once, together with the
            // log that explains it. Publishing it before the checks made the UI show
            // "disconnected" while the log still said a reconnect was being
            // considered; publishing it after the decision log keeps the two in step
            // and still guarantees one publication per drop.
            setState(AutoModeState.Disconnected)
        plan to droppedKey
        }
        val plan = recoveryDecision.first
        val droppedKey = recoveryDecision.second

        // Let the native slot unwind before redialling. This belongs to the
        // owned recoveryJob and is cancelled by stop()/disconnectNow().
        kotlinx.coroutines.delay(maxOf(plan.delayMs, minimumRecoveryDelayMs))
        if (userDisconnectRequested.get() || TunnelStateWatcher.consumeCurrentUserInitiatedDisconnect()) {
            adapter.log("[AUTO] User stopped Auto Mode during reconnect backoff")
            return
        }

        // Re-validate everything that could have changed during the backoff.
        if (epoch != sessionEpoch.get()) {
            adapter.log("[AUTO] Recovery cancelled by user during backoff")
            return
        }
        if (isConnectingToAnotherServer(droppedServer) || isRunning) {
            adapter.log("[AUTO] Another run started during backoff; not stacking a reconnect")
            return
        }
        if (!autoReconnectEnabled() || !isNetworkAvailable()) {
            adapter.log("[AUTO] Recovery deferred: auto-reconnect disabled or network unavailable")
            scheduleNetworkRetry(epoch)
            return
        }

        val remaining = remainingCandidates
        // For an ambiguous loss, do not put the dropped server back into this
        // recovery pass at all: quality sorting could otherwise move it straight
        // back to the head. Try the alternatives first, then start a fresh cycle
        // only when there are no alternatives. For confirmed server faults, keep
        // the existing same-server protocol fallback ordering.
        val rotateAway = TunnelLossPolicy.shouldRotateAwayFromDroppedServer(lossReason)
        val tail = remaining.filterNot { serverKey(it) == droppedKey }
        // When the tail is empty, start a fresh candidate cycle.
        val exhausted = tail.isEmpty()
        if (exhausted) {
            adapter.log(
                "[AUTO] Session candidates exhausted; starting a new cycle after reconnect",
            )
        }
        val admitted = startRecoveryIfCurrent(
            expectedEpoch = epoch,
            additionalGuard = { !isConnectingToAnotherServer(droppedServer) },
        ) {
            if (exhausted) sessionTriedKeys.clear()
            overrideServers = when {
                exhausted -> null
                droppedServer == null -> remaining
                rotateAway -> tail + listOf(droppedServer)
                else -> listOf(droppedServer) + tail
            }
            // Ambiguous losses have no priority target: the dropped candidate
            // remains eligible but is ordered after alternatives. Confirmed
            // server faults keep it as the priority target for remaining protocols.
            pendingReconnectServer = if (rotateAway) null else droppedServer
            pendingReconnectProtocol = droppedProtocol
            pendingReconnectAvoidServerKey = if (rotateAway) droppedKey else null
            runOrigin = ConnectionOrigin.AUTO_RECONNECT
        }
        if (!admitted) {
            when {
                epoch != sessionEpoch.get() -> adapter.log("[AUTO] Recovery admission rejected: session ended")
                !autoReconnectEnabled() -> adapter.log("[AUTO] Recovery admission rejected: Auto-Reconnect disabled")
                !isNetworkAvailable() -> {
                    adapter.log("[AUTO] Recovery admission deferred: network unavailable")
                    scheduleNetworkRetry(epoch)
                }
                else -> adapter.log("[AUTO] Recovery admission rejected: another run or connection owns the transition")
            }
        }
    }

    /**
     * R8 — test seam only.
     *
     * The production triggers for an unexpected disconnect are the three armed
     * paths in [startConnectedWatcher], each routed through
     * [reportArmedTunnelLoss]. Two of them (the 1 s `GlobalVpnTracker` poll and
     * the liveness watchdog) and all of the disarm machinery reference
     * `TunnelStateWatcher` / `GlobalVpnTracker` — Kotlin `object`s whose
     * initialisers build an Android `Handler(Looper.getMainLooper())`, so they
     * cannot be class-loaded in a plain JVM unit test. That is the same
     * constraint that made [TunnelStateWatcher.stateProvider] injectable.
     *
     * This method therefore invokes the SAME decision the armed paths invoke
     * ([onUnexpectedDisconnect]) with the same argument they pass
     * ([connectedCandidate]), and dispatches it the same way
     * ([reportArmedTunnelLoss] does), so a JVM test can assert R8's decision
     * without an Android runtime. It changes no production behaviour: nothing
     * in main source calls it.
     */
    @androidx.annotation.VisibleForTesting
    internal fun onUnexpectedDisconnectForTests(
        expectedEpoch: Int = sessionEpoch.get(),
        expectedTunnelGeneration: Long = connectedTunnelGeneration.get(),
        lossReason: String = HistoryFailureReason.UNKNOWN,
    ) {
        // Exercise the same ownership/epoch gate as the device callback without
        // loading Android's TunnelStateWatcher in the JVM test process.
        reportArmedTunnelLoss(
            "[AUTO] Unexpected disconnect (test simulation)",
            connectedCandidate,
            lossReason = lossReason,
            expectedEpoch = expectedEpoch,
            expectedTunnelGeneration = expectedTunnelGeneration,
        )
    }

    @androidx.annotation.VisibleForTesting
    internal fun tunnelGenerationForTests(): Long = connectedTunnelGeneration.get()

    @androidx.annotation.VisibleForTesting
    internal fun sessionEpochForTests(): Int = sessionEpoch.get()

    /** When set, the next runAutoMode uses this candidate list instead of the provider. */
    @Volatile
    private var overrideServers: List<AutoModeCandidate>? = null

    /**
     * R8 (§11.13.3, OQ-1): timestamps (ms) of recent reconnect launches, used to
     * enforce [RECONNECT_MAX_ATTEMPTS] within [RECONNECT_WINDOW_MS].
     *
     * Bounded by construction: timestamps older than the window are dropped on
     * every read, and at most [RECONNECT_MAX_ATTEMPTS] survive, so this list can
     * never grow past the cap. Cleared by [resetReconnectBudget] (a user-initiated
     * start), never by a reconnect's own internal [start] — otherwise the guard
     * could never accumulate.
     *
     * Guarded by [reconnectLock]; the helper runs on the controller's
     * single-threaded scope today, but the guard is explicit so a future caller
     * cannot corrupt the window.
     */
    private val reconnectTimestamps = mutableListOf<Long>()
    private val reconnectLock = Any()

    /**
     * Owned recovery coroutine. Unlike the old fire-and-forget launch, this
     * handle is cancelled by stop()/disconnectNow(), so a delayed reconnect can
     * never resurrect a tunnel the user closed.
     */
    private var recoveryJob: kotlinx.coroutines.Job? = null

    /**
     * Incremented by user stop/disconnect. Every recovery coroutine captures
     * the epoch at loss time and re-checks it after its delay, which rejects a
     * stale callback from an older connection attempt.
     */
    private val sessionEpoch = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * v1.0.88 — has the loss of the CURRENT tunnel already been handled?
     *
     * Set by the first [reportArmedTunnelLoss] for an established tunnel and
     * cleared when a new tunnel is published, so the three armed loss sources
     * (OS callback, 1 s poll, liveness watchdog) cannot each advance the
     * per-protocol attempt budget for one drop. See the comment at the
     * compare-and-set for why that matters.
     */
    private val lossReported = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Monotonic identity of each established tunnel, independent of the Auto Mode session. */
    private val connectedTunnelGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    /** Lease for the process-wide tunnel-loss handler installed by this controller. */
    private val ownedTunnelLossHandlerLease = java.util.concurrent.atomic.AtomicLong(0L)
    private val ownedTunnelUserDisconnectHandlerLease = java.util.concurrent.atomic.AtomicLong(0L)
    private val userDisconnectRequested = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Bounded exponential backoff with jitter. A run of bad servers now pauses
     * and resumes instead of entering a terminal ERROR_RECONNECT_LIMIT.
     */
    private val recoveryPolicy = AutoModeRecoveryPolicy(
        baseDelayMs = reconnectInitialDelayMs,
        maxDelayMs = RECONNECT_MAX_RECOVERY_DELAY_MS,
        pauseAfter = RECONNECT_MAX_ATTEMPTS,
        pauseDelayMs = recoveryPauseDelayMs,
    )

    /**
     * R8 (§11.13.3): the server Auto Mode was connected to when the unexpected
     * disconnect happened.
     *
     * Seeded as the FIRST candidate of the reconnect run so remaining enabled
     * protocols on that server are retried before moving to other servers.
     * A server whose retry allowance is exhausted is skipped as a whole. Set by
     * [onUnexpectedDisconnect] and consumed (and nulled) at the top of
     * [runAutoMode].
     */
    @Volatile
    private var pendingReconnectServer: AutoModeCandidate? = null

    /** Protocol whose established tunnel was lost; only its redial consumes retry budget. */
    @Volatile
    private var pendingReconnectProtocol: AutoModeProtocol? = null

    /** Candidate temporarily moved behind alternatives after an ambiguous loss. */
    @Volatile
    private var pendingReconnectAvoidServerKey: String? = null

    /**
     * How many reconnect dials have been consumed for each server/protocol pair,
     * keyed by stable server identity plus protocol id. Each enabled protocol
     * on the same server has an independent allowance.
     *
     * This is the per-server/protocol retry budget behind the "max attempts per server"
     * setting. It is deliberately NOT [AutoModeRecoveryPolicy]'s counter:
     * that one is a session-wide backoff ladder, while this one answers the
     * operator's question — "how many times am I willing to sit through this
     * particular server flapping before you try someone else?".
     *
     * A successful tunnel does NOT clear this counter: repeated drops of the
     * same protocol must consume its allowance. Cleared by [resetReconnectBudget],
     * i.e. on every user-initiated start and every stop.
     *
     * Guarded by [reconnectLock]: losses arrive from the OS callback, the 1 s
     * poll and the liveness watchdog, and two of those can fire for the same
     * loss.
     */
    private val attemptsPerServerProtocol = mutableMapOf<String, Int>()

    /** Stable retry-budget identity: one independent allowance per server and protocol. */
    private fun serverProtocolRetryKey(candidate: AutoModeCandidate, protocol: AutoModeProtocol): String =
        "${serverKey(candidate)}|${protocol.id}"


    /**
     * R8 (§11.13.3): the candidate the CURRENT connected tunnel was established
     * with, captured at the success transition.
     *
     * Held so an unexpected disconnect can name the exact server (its full
     * capability record, not just the hostname/ip the `Connected` state carries)
     * and re-seed it as the first reconnect candidate. Nulled by every path that
     * leaves the Connected state.
     */
    @Volatile
    private var connectedCandidate: AutoModeCandidate? = null

    /**
     * BLOCK v1.0.69 PART 1A — when the current tunnel was published Connected
     * (epoch ms). Bounds the quality-rejection window; reset to 0 by [setState]
     * whenever the state leaves Connected.
     */
    @Volatile
    private var connectedAt: Long = 0L

    /**
     * BLOCK v1.0.69 PART 1A — per-server 10 s dedup for quality rejections, so
     * Try Next and disconnect for the same server within the window count once.
     */
    private val qualityRejectWindow = vn.unlimit.vpngate.history.QualityRejectWindow()

    /**
     * F.29: the protocol the currently established tunnel was built over.
     *
     * Captured at the success transition and cleared by [reportArmedTunnelLoss],
     * so a `CONNECTION_LOST` record can name the transport it lost. Kept separate
     * from [connectedCandidate] because the loss path is reached from an OS
     * callback that has no access to the success block's locals.
     */
    @Volatile
    private var connectedProtocolForHistory: AutoModeProtocol? = null

    /** Immutable network identity of the active tunnel for later history events. */
    @Volatile
    private var connectedNetworkSnapshot: TrafficNetworkSnapshot? = null

    /** The immutable snapshot shared with AutoModeEngine's traffic monitor. */
    internal fun connectedSessionNetworkSnapshot(): TrafficNetworkSnapshot? =
        connectedNetworkSnapshot

    /**
     * F.29: monotonic run counter used only to build attempt tokens.
     *
     * An `AtomicLong` rather than a timestamp because two runs can start inside
     * the same millisecond, and a colliding token would make the idempotency
     * check drop a real success.
     */
    private val runSequence = java.util.concurrent.atomic.AtomicLong(0L)

    /** Independent identity space for every actual dial, including same-run retries. */
    private val attemptKeySequence = java.util.concurrent.atomic.AtomicLong(0L)
    private fun nextAttemptKey(): Long = attemptKeySequence.incrementAndGet().also {
        check(it > 0L) { "Auto Mode attempt-key sequence exhausted" }
    }

    private var connectedWatcher: kotlinx.coroutines.Job? = null

    /**
     * Probe for the currently connected tunnel, or null when the watchdog is
     * disabled or no tunnel is connected. Every path that ends a connection
     * must stop it, so a stopped probe can never keep proving life for a
     * tunnel that is gone.
     */
    private var livenessProbe: TunnelLivenessProbe? = null

    /**
     * Stop and forget the liveness probe. Idempotent, and used by every path
     * that ends a connection so no code path can leave a probe running.
     */
    /** Clear only the callback lease installed by this controller instance. */
    private fun clearOwnedTunnelLossHandler() {
        val lease = ownedTunnelLossHandlerLease.getAndSet(0L)
        if (lease != 0L) TunnelStateWatcher.clearTunnelLossHandler(lease)
    }

    /**
     * An explicit notification disconnect is a user Stop, not an unexpected
     * tunnel loss. Keep this handler installed across reconnect runs so it also
     * catches a notification tap while a replacement protocol is CONNECTING.
     */
    private fun installOwnedTunnelUserDisconnectHandler() {
        val lease = TunnelStateWatcher.installTunnelUserDisconnectHandler { handlerLease ->
            ownedTunnelUserDisconnectHandlerLease.set(handlerLease)
            val callback: () -> Unit = callback@{
                if (ownedTunnelUserDisconnectHandlerLease.get() != handlerLease) return@callback
                val current = _state.value
                if (current !is AutoModeState.Connecting && current !is AutoModeState.Connected &&
                    !isRunning && !skipInFlight && recoveryJob?.isActive != true &&
                    networkRetryJob?.isActive != true
                ) return@callback
                userDisconnectRequested.set(true)
                adapter.log("[AUTO] User requested disconnect from the VPN notification; stopping without reconnect")
                // Yield before taking transitionLock: the watcher dispatches this
                // callback while holding its own monitor.
                scope.launch {
                    kotlinx.coroutines.yield()
                    stop()
                }
            }
            callback
        }
        ownedTunnelUserDisconnectHandlerLease.set(lease)
    }

    private fun clearOwnedTunnelUserDisconnectHandler() {
        val lease = ownedTunnelUserDisconnectHandlerLease.getAndSet(0L)
        if (lease != 0L) TunnelStateWatcher.clearTunnelUserDisconnectHandler(lease)
    }

    private fun stopLivenessProbe() {
        livenessProbe?.stop()
        livenessProbe = null
    }

    fun start() {
        // v1.0.52 (§1.6.44) TASK B.3(a): the check and the assignment are one
        // atomic transition — see [transitionLock].
        synchronized(transitionLock) {
            userDisconnectRequested.set(false)
            startLocked()
        }
    }

    /** Â§12: cancel everything; the loop stops at the next suspension point. */
    fun stop() {
        synchronized(transitionLock) {
            userDisconnectRequested.set(true)
            connectedWatcher?.cancel()
            connectedWatcher = null
            clearOwnedTunnelLossHandler()
            clearOwnedTunnelUserDisconnectHandler()
            stopLivenessProbe()
            skipRequested.set(false)
            // v1.0.54 (§1.6.46) PART 1 / R-1: a stop ends any skip that was
            // still being prepared, so a later Connected skip is not coalesced
            // against a transition that no longer exists.
            skipInFlight = false
            overrideServers = null
            // R8: a user stop ends the ownership record; no reconnect may name it.
            connectedCandidate = null
            pendingReconnectServer = null
            pendingReconnectProtocol = null
            pendingReconnectAvoidServerKey = null
            // BLOCK v1.0.80: a user stop is the operator's "I disconnected" — the
            // pending connectivity retry must not resurrect the tunnel later.
            networkRetryJob?.cancel()
            networkRetryJob = null
            // Invalidate every in-flight recovery callback and clear its state.
            sessionEpoch.incrementAndGet()
            recoveryJob?.cancel()
            recoveryJob = null
            recoveryPolicy.reset()
            ambiguousLossBackoff.clear()
            // BLOCK v1.0.77 (REQ-ORIGIN-001): an ended run owns no tunnel, so the
            // persisted origin is cleared here rather than left to age into a lie.
            persistOrigin(null, null)
            // BLOCK v1.0.75 (D-2): a user stop ends the session as well.
            sessionTriedKeys.clear()
            if (!isRunning) {
                // A stale Connecting state may outlive its Auto Mode Job while
                // the VPN service still owns an attempt. A hero-button tap is an
                // explicit user cancellation, so enqueue teardown before clearing
                // the UI state instead of silently returning here.
                if (_state.value is AutoModeState.Connecting) {
                    adapter.requestDisconnect()
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        adapter.disconnect()
                    }
                }
                setState(AutoModeState.Disconnected)
                return
            }
            adapter.log("[AUTO] User requested stop")
            job?.cancel()
            job = null
            // Stage 2F-F.28 Fix E: request REAL teardown before publishing the
            // terminal state.
            //
            // stop() previously only cancelled the run coroutine and set
            // Disconnected. It never told any VPN service to tear down, so stopping
            // while Connecting could leave a half-established or fully established
            // tunnel running while the UI claimed Disconnected — exactly the
            // divergence reproduced on device in Stage 2F-F.26-ALT (F.27 RC-2).
            //
            // requestDisconnect() is non-suspending, so the teardown intents are
            // genuinely enqueued before setState runs. The ordering this stage
            // requires (request teardown, then publish Disconnected) therefore
            // holds, while the synchronous-state contract of onButtonPressed() is
            // preserved.
            adapter.requestDisconnect()
            setState(AutoModeState.Disconnected)
        }
    }

    /** Â§3 button semantics across the four states. */
    fun onButtonPressed() {
        // Stop / disconnect must stay synchronous: the caller asserts the state
        // right after the call returns. Only the "start" branch needs the
        // suspendable server-list check, and start() already resolves the list
        // inside the run coroutine, so the guard lives there instead of here.
        onButtonPressedWithoutGuard()
    }

    /**
     * Starts a run, unless the global tunnel state says a connection is already
     * in progress.
     *
     * The guard reads [GlobalVpnTracker], the same single source of truth the
     * services and the UI read, so a manual connection that is still coming up
     * cannot be duplicated by Auto Connect — and vice versa. Without it the
     * two subsystems could each believe they own the tunnel.
     *
     * The VpnM Phase 1.5 empty-list guard lives inside [runAutoMode], where
     * the candidate list is actually resolved, so there is no separate
     * pre-check here.
     *
     * @return true when a run was actually started.
     */
    fun startOrRefuseIfNoServers(): Boolean {
        synchronized(transitionLock) {
            if (_state.value !is AutoModeState.Disconnected && _state.value !is AutoModeState.Error) {
                // Already connecting or connected: the button means stop/disconnect.
                onButtonPressedWithoutGuard()
                return false
            }
            // Someone else is mid-connection (a manual connect, a service restart).
            // Refuse rather than race it; the tunnel state is not ours to change.
            if (isTunnelBusy()) {
                adapter.log("[AUTO] start refused: a connection is already in progress")
                return false
            }
            overrideServers = null
            resetReconnectBudget()
            runOrigin = ConnectionOrigin.AUTO_CONNECT
            start()
            return true
        }
    }

    private fun onButtonPressedWithoutGuard() {
        synchronized(transitionLock) {
            when (_state.value) {
                is AutoModeState.Disconnected, is AutoModeState.Error -> {
                    // v1.0.31 (D-4): a tunnel that this run does not own — a manual
                    // connection, or a manual connect that is still coming up — must
                    // not be raced. Before v1.0.31 this guard existed only in
                    // [startOrRefuseIfNoServers], which has no production caller, so
                    // the button dialled a second, competing tunnel while the first
                    // was live. Refusing is the fail-closed choice: the user can
                    // disconnect and press again. Spec §6.7 R2 / §6.8.
                    //
                    // v1.0.32 (AUTOCONNECT-FIX-2, BUG-A): this branch was already
                    // correct; the predicate it received was not. Production wired
                    // [isTunnelBusy] to `GlobalVpnTracker.isBusy`, which is
                    // CONNECTING||DISCONNECTING and therefore blind to CONNECTED —
                    // i.e. blind to a manual tunnel that had finished connecting,
                    // the exact hazard this guard exists for. Device evidence
                    // (DEVICE_VERIFY_AUTOCONNECT_FIX_REPORT.md §5) showed the run
                    // starting anyway and tearing the manual tunnel down. The
                    // engine now supplies `GlobalVpnTracker.isActiveOrBusy`.
                    // Note this guard covers ONLY the Disconnected/Error branch:
                    // the Connected branch below (OP-R6) is deliberately not gated.
                    if (isTunnelBusy()) {
                        adapter.log("[AUTO] start refused: a tunnel is already active")
                        return
                    }
                    overrideServers = null
                    // A fresh start always begins at the top of the list.
                    resumeFromServerKey = null
                    resetReconnectBudget()
                    runOrigin = ConnectionOrigin.AUTO_CONNECT
                    start()
                }
                is AutoModeState.Connecting -> stop()
                is AutoModeState.Connected -> {
                    // BLOCK v1.0.75 FIX (operator report 2026-10-27): the GREEN hero
                    // button means "disconnect", permanently — it must never start a
                    // new run. Before this fix the Connected branch moved on to the
                    // next candidate, so the user pressed the button, the tunnel
                    // dropped and immediately came back up — which is not a
                    // disconnect at all.
                    //
                    // "Move on" now lives ONLY on the dedicated "Try next server"
                    // button ([skipToNextServer]) — a different user intent that
                    // keeps the D-1/D-2 semantics.
                    //
                    // [stop] tears the tunnel down, ends ownership (R8: a deliberate
                    // user disconnect is never Auto-Reconnected) and publishes
                    // Disconnected. A press landing while a Next-Server skip is being
                    // prepared also stops — it cancels the pending continuation,
                    // which is exactly what "disconnect" means there (R-1).
                    if (skipInFlight) {
                        adapter.log("[AUTO] Skip in flight; button press treated as stop")
                    }
                    adapter.log("[AUTO] Disconnect requested from the connected state")
                    // [disconnectNow], NOT [stop]: a successful run has already
                    // finished, so `isRunning` is false and [stop] returns after
                    // publishing Disconnected WITHOUT tearing the tunnel down —
                    // device evidence 2026-10-27: the state read Disconnected while
                    // tun0 stayed up. [disconnectNow] always issues the teardown,
                    // ends ownership (R8: no Auto-Reconnect for a deliberate
                    // disconnect), clears the session tried-set and publishes
                    // Disconnected.
                    disconnectNow()
                }
            }
        }
    }

    /**
     * R8 (OQ-1): clear the reconnect loop guard.
     *
     * Called ONLY by the two user-initiated start branches, never by
     * [onUnexpectedDisconnect]'s own internal [start]. A reconnect must keep
     * accumulating against the window or the guard would never trip; a fresh
     * user press ("Reset the counter when the user manually starts Auto Mode
     * again", OQ-1) hands R8 a clean budget.
     */
    private fun resetReconnectBudget() {
        synchronized(reconnectLock) { reconnectTimestamps.clear() }
        // A user-initiated start or stop ends the per-protocol retry budget
        // session too. Without this, a server that had already used its
        // attempts would stay deprioritised after the user pressed the button
        // again, which is not what "start" means.
        synchronized(reconnectLock) { attemptsPerServerProtocol.clear() }
        // A fresh operator start begins a new Auto Mode session. Wedge history is
        // session-scoped too; retaining process-wide strikes made a server that
        // timed out in two earlier runs stay excluded after an explicit restart,
        // eventually producing a misleading ERROR_NO_SERVER. Internal recovery
        // runs do not pass through this method and retain the current exclusions.
        wedgeTracker.reset()
        recoveryPolicy.reset()
        ambiguousLossBackoff.clear()
        pendingReconnectServer = null
        pendingReconnectProtocol = null
        pendingReconnectAvoidServerKey = null
    }

    /** Â§3/Â§29-Test10: pressing while Connected disconnects via the normal flow. */
    fun disconnectNow() {
        // Serialize explicit disconnect with start/recovery admission. A
        // recovery must not pass its epoch check and then race this method's
        // epoch increment, publishing a new run after the user's disconnect.
        synchronized(transitionLock) {
            userDisconnectRequested.set(true)
            // BLOCK v1.0.69 PART 1A: capture the just-connected server before clearing it.
            recordQualityRejectIfEligible(connectedCandidate)
            connectedWatcher?.cancel()
            connectedWatcher = null
            clearOwnedTunnelLossHandler()
            clearOwnedTunnelUserDisconnectHandler()
            stopLivenessProbe()
            skipRequested.set(false)
            // v1.0.54 (§1.6.46) PART 1 / R-1: see [stop].
            skipInFlight = false
            overrideServers = null
            // R8: explicit user disconnect ends ownership; a later loss must not
            // reconnect a tunnel the user deliberately closed.
            connectedCandidate = null
            pendingReconnectServer = null
            pendingReconnectProtocol = null
            pendingReconnectAvoidServerKey = null
            // BLOCK v1.0.80: an explicit disconnect cancels a pending network retry.
            networkRetryJob?.cancel()
            networkRetryJob = null
            // A deliberate disconnect invalidates any stale reconnect callback.
            sessionEpoch.incrementAndGet()
            recoveryJob?.cancel()
            recoveryJob = null
            recoveryPolicy.reset()
            ambiguousLossBackoff.clear()
            // v1.0.87: an explicit disconnect ends the session, including its
            // quarantine memory. A user who stops Auto Mode and starts it again is
            // asking for a fresh attempt, not for the servers a previous session
            // cooled down.
            quarantine.clear()
            // BLOCK v1.0.77 (REQ-ORIGIN-001): the record ends with the tunnel.
            persistOrigin(null, null)
            // BLOCK v1.0.75 (D-2): a user disconnect ends the session — the next
            // Auto Connect run starts with a fresh tried-set.
            sessionTriedKeys.clear()
            if (isRunning) {
                // Cancel the active run, then clean up the tunnel.
                job?.cancel()
                job = null
                // Stage 2F-F.28 Fix E: request teardown synchronously so the request
                // is genuinely issued before the terminal state is published, then
                // await confirmation on a background coroutine.
                adapter.requestDisconnect()
                scope.launch(start = CoroutineStart.UNDISPATCHED) { adapter.disconnect() }
            } else {
                adapter.requestDisconnect()
                scope.launch(start = CoroutineStart.UNDISPATCHED) { adapter.disconnect() }
            }
            setState(AutoModeState.Disconnected)
        }
    }

    /** §7 filter + §8 ordering. Visible for tests. */
    fun compatibleServers(
        all: List<AutoModeCandidate>,
        protocol: AutoModeProtocol,
    ): List<AutoModeCandidate> = all
        .filter { protocol.supports(it) }
        .sortedForAutoConnect()

    /**
     * Stage 2F-F.13 (D2 + D8 + Y4): the protocols Auto Connect may actually
     * attempt for [candidate], in exactly the user's Protocol Priority order.
     *
     * This is the single place that answers "may Auto Connect use this protocol
     * for this server?". Three things must agree:
     *
     * 1. the data model supports it ([supports] — which already encodes the
     *    protocol-specific port validity, so a server that publishes no SoftEther
     *    TCP port, no OpenVPN port, or no resolvable SSTP port is not usable
     *    through that transport, and no port is ever fabricated for it);
     * 2. the app can drive it unattended ([isAutomatable]);
     * 3. it is in the user's priority list at all — that list is an attempt
     *    ORDER, so it contributes ordering, not a global eligibility filter.
     *
     * **D2 in one sentence:** a server is never rejected because its
     * highest-priority protocol is unusable. The highest-priority *usable* one is
     * tried first and the rest follow.
     */
    fun usableProtocols(
        candidate: AutoModeCandidate,
        priorities: List<AutoModeProtocol>,
    ): List<AutoModeProtocol> = priorities.filter { it.isUsableFor(candidate) }

    /** Supported by the model, automatable by the app, and carrying real connection info. */
    private fun AutoModeProtocol.isUsableFor(candidate: AutoModeCandidate): Boolean =
        supports(candidate) && isAutomatable()

    /**
     * Stage 2F-F.13 (D8): L2TP/IPsec is manual-only, so Auto Connect must not
     * select it.
     *
     * The rule is stated here, in the layer that owns Auto Connect eligibility,
     * instead of resting on the Android adapter alone. The adapter's
     * `canAutoConnect` is still consulted — it is where a future protocol's
     * automatability will be known — it is simply no longer the only thing
     * standing between an L2TP entry in the user's priority list and a background
     * attempt that could never succeed. Manual L2TP connections, the L2TP UI and
     * the published capability data are untouched.
     */
    private fun AutoModeProtocol.isAutomatable(): Boolean = when (this) {
        AutoModeProtocol.L2TP_IPSEC -> false
        else -> adapter.canAutoConnect(this)
    }

    /**
     * The endpoint to probe for [candidate] over [protocol], or **0** when this
     * protocol published nothing to probe.
     *
     * A missing endpoint is NOT a capability verdict: the protocol stays usable,
     * it simply cannot be pre-probed. This is why SoftEther UDP stays connectable
     * with `seUdpSupported` set and no published UDP port — the native stack
     * accelerates over the TCP control channel and learns the UDP endpoint at
     * runtime.
     *
     * Stage 2F-F.16 (Y2): such a server is still handed to the probe, which
     * reports UNKNOWN for it. "We had no endpoint to test" must be recorded as *no
     * conclusion* — not as an absent result that reads like success, and not as
     * UNREACHABLE, which would be a claim we cannot support. No port is ever
     * borrowed from another protocol to manufacture a probe.
     */
    private fun probeEndpoint(
        candidate: AutoModeCandidate,
        protocol: AutoModeProtocol,
    ): Int = protocol.endpointPort(candidate).coerceAtLeast(0)

    /**
     * Stage 2F-F.15 (D4 + Y1-b): the candidate's representative active RTT —
     * the **minimum valid** value among the RTTs of the protocols this
     * controller already deemed usable.
     *
     * Every rule the aggregation has to honour falls out of reusing
     * [usableProtocols] rather than inventing a second capability system:
     *
     * - a protocol the model does not support, or whose protocol-specific port is
     *   invalid (MS-SSTP with no resolvable port, a SoftEther server with no TCP
     *   port), is not usable and therefore contributes nothing;
     * - L2TP/IPsec is not automatable, so it never contributes even if a probe
     *   once recorded something for it;
     * - a protocol with no measured RTT contributes nothing — the TCP answer is
     *   never borrowed for UDP, and the Server List's protocol-less answer is
     *   never borrowed for Auto Connect.
     *
     * Only strictly positive values count (`0` and the `-1` that an unreachable
     * probe reports are "no measurement", not a measurement). No average, no
     * maximum, no priority weighting, and null when nothing is valid — never a
     * stand-in number.
     *
     * `internal` rather than `private` so the aggregation can be asserted
     * directly: a missing RTT deliberately does not move a candidate (Y1-a), so
     * the dial order cannot reveal whether an RTT was aggregated, ignored or
     * rejected. The value has to be checked at the source.
     */
    internal fun representativeRtt(
        candidate: AutoModeCandidate,
        priorities: List<AutoModeProtocol>,
    ): Long? = usableProtocols(candidate, priorities)
        .mapNotNull { protocol -> activeRttProvider(candidate.ip ?: return@mapNotNull null, protocol) }
        .filter { it > 0L }
        .minOrNull()

    /** [candidates] carrying their aggregated active RTT, ready for ranking. */
    /** Attach the best observed profile across the currently usable protocols. */
    internal fun List<AutoModeCandidate>.withMeasuredThroughput(
        priorities: List<AutoModeProtocol>,
        history: Map<String, ServerHistoryView>,
        samples: Map<String, ThroughputRankingSample>,
    ): List<AutoModeCandidate> = map { candidate ->
        val identity = candidate.hostname?.trim()?.takeIf { it.isNotEmpty() }
            ?: candidate.ip?.trim().orEmpty()
        val measured = if (identity.isNotEmpty()) {
            usableProtocols(candidate, priorities)
                .mapNotNull { protocol -> samples[throughputSampleKey(identity, protocol.id)] }
                .maxWithOrNull(
                    compareBy<ThroughputRankingSample> { it.successfulTrafficSessions }
                        .thenBy { it.totalTrafficBytes }
                        .thenBy { it.averageTrafficBps }
                        .thenBy { it.peakTrafficBps },
                )
        } else null
        candidate.copy(
            measuredTrafficBps = measured?.averageTrafficBps?.takeIf { it > 0L },
            peakTrafficBps = measured?.peakTrafficBps?.takeIf { it > 0L },
            successfulTrafficSessions = measured?.successfulTrafficSessions ?: 0,
            totalTrafficBytes = measured?.totalTrafficBytes ?: 0L,
        )
    }

    private fun List<AutoModeCandidate>.withActiveRtt(
        priorities: List<AutoModeProtocol>,
    ): List<AutoModeCandidate> = map { it.copy(activeRttMs = representativeRtt(it, priorities)) }

    /**
     * Stage 2F-F.15 (D4): Auto Connect's ranking — the Phase 1 primary keys
     * first, then active RTT as the final tie-break.
     *
     * RTT is applied as a *pass* over the already-primary-sorted list rather
     * than as one more `thenBy` key, because "missing RTT is neutral" (Y1-a) is
     * not expressible as a comparable key:
     *
     * - `thenBy { it.activeRttMs ?: Long.MAX_VALUE }` is banned by Y1-a and for a
     *   good reason: it would rank every unmeasured server below every measured
     *   one, which is exactly the implicit "missing is worse" penalty the stage
     *   forbids — and a server that simply has not been probed yet would be
     *   demoted for it.
     * - returning `0` from the comparator whenever either side is missing is
     *   neutral in the pairwise sense but is NOT a valid ordering: with
     *   `A(100ms) == B(unknown) == C(50ms)` and `C < A`, the relation is not
     *   transitive. `sortedWith` delegates to TimSort, which detects exactly this
     *   and throws `IllegalArgumentException: Comparison method violates its
     *   general contract!` on lists large enough to merge — i.e. on real server
     *   lists. Shipping that would turn a ranking nicety into a crash.
     *
     * So the tie-break is a stable insertion pass inside each run of
     * equal-primary candidates: candidates with a valid RTT are ordered ascending
     * among themselves, a candidate with no RTT never moves, and it never pushes
     * another candidate either. RTT therefore only ever orders two candidates
     * that both have a measurement — the semantics Y1-a asks for — with input
     * order preserved everywhere else, which keeps the result deterministic
     * without reaching for identity or hash codes.
     */
    internal fun List<AutoModeCandidate>.sortedForAutoConnect(
        history: Map<String, ServerHistoryView> = emptyMap(),
        network: NetworkType = NetworkType.UNKNOWN,
        now: Long = System.currentTimeMillis(),
        wifiSsidHistory: Map<String, ServerWifiSsidHistoryView> = emptyMap(),
    ): List<AutoModeCandidate> {
        val ordered = sortedWith(byQuality).toMutableList()
        // SSID evidence is deliberately applied only by applyHistoryTieBreak
        // inside each equal-byQuality window below. A same-SSID success must
        // never move a lower-quality server ahead of a better measured server.
        var runStart = 0
        while (runStart < ordered.size) {
            var runEnd = runStart + 1
            while (runEnd < ordered.size && byQuality.compare(ordered[runStart], ordered[runEnd]) == 0) {
                runEnd++
            }
            // Behavioural ranking is based only on real traffic; RTT is diagnostic, not a rank input.
            // F.29 §10.2: history runs LAST inside the same equal-quality window,
            // so it refines the RTT order instead of replacing it. The sort is
            // stable, which is what makes "RTT first, then history, ties keep
            // their order" true rather than merely intended.
            applyHistoryTieBreak(ordered, runStart, runEnd, history, network, wifiSsidHistory)
            runStart = runEnd
        }
        // Traffic-qualified observations are the ranking signal. History only
        // refines exact behavioural ties above; source-list omissions, quality
        // rejections, and old "known-good" flags must not override that ranking.
        // In particular, do not demote or promote a server using non-traffic
        // metadata: the next real attempts will refresh its behavioural record.
        return ordered
    }

    /**
     * BLOCK v1.0.75 (C1/D-4) — "known-good first".
     *
     * Promotes at most [KNOWN_GOOD_MAX] servers to the front of the run: a
     * verified success on the CURRENT network type inside [KNOWN_GOOD_WINDOW_MS],
     * no later server-attributable failure on that same network, and no quality
     * rejection (the schema carries no per-rejection timestamp, so ANY rejection
     * disqualifies — the conservative reading). The rest keep the quality order,
     * and a fresh install (no history) is bit-identical to today.
     */
    private fun promoteKnownGood(
        ordered: List<AutoModeCandidate>,
        history: Map<String, ServerHistoryView>,
        network: NetworkType,
        now: Long,
    ): List<AutoModeCandidate> {
        if (history.isEmpty() || network == NetworkType.UNKNOWN) return ordered
        val cutoff = now - KNOWN_GOOD_WINDOW_MS
        val knownGood = ordered.filter { isKnownGood(it, history, network, cutoff) }
            .take(KNOWN_GOOD_MAX)
        if (knownGood.isEmpty()) return ordered
        val rest = ordered.filterNot { c -> knownGood.any { it === c } }
        return knownGood + rest
    }

    private fun isKnownGood(
        c: AutoModeCandidate,
        history: Map<String, ServerHistoryView>,
        network: NetworkType,
        cutoff: Long,
    ): Boolean {
        val h = history.viewOf(c) ?: return false
        if (h.successesOn(network) <= 0) return false
        if (h.lastSuccessAt < cutoff) return false
        val lastFailure = h.lastFailureAtOn(network)
        if (lastFailure != null && lastFailure > h.lastSuccessAt) return false
        if (h.qualityRejectionCount > 0) return false
        return true
    }

    /**
     * BLOCK v1.0.75 (C2) — demote on evidence from the CURRENT network only:
     * its consecutive server-attributable failures, repeated quality rejections
     * with no success there, or absence from too many accepted fresh refreshes
     * with no success there. Stable partition; demoted servers stay available
     * (they are attempted after every healthy one, and remain the exploration
     * candidate pool). Fresh install: unchanged.
     */
    private fun demoteUnhealthy(
        ordered: List<AutoModeCandidate>,
        history: Map<String, ServerHistoryView>,
        network: NetworkType,
        now: Long,
    ): List<AutoModeCandidate> {
        if (history.isEmpty()) return ordered
        val healthy = ArrayList<AutoModeCandidate>(ordered.size)
        val demoted = ArrayList<AutoModeCandidate>()
        for (c in ordered) {
            if (isDemoted(c, history, network)) demoted.add(c) else healthy.add(c)
        }
        return if (demoted.isEmpty()) ordered else healthy + demoted
    }

    /** BLOCK v1.0.75 (C2/D-8): does the CURRENT network's evidence demote this host? */
    private fun isDemoted(
        c: AutoModeCandidate,
        history: Map<String, ServerHistoryView>,
        network: NetworkType,
    ): Boolean {
        val h = history.viewOf(c) ?: return false
        if (h.consecutiveFailuresOn(network) >= demoteAfterConsecutiveFailures) return true
        if (h.qualityRejectionCount >= QUALITY_REJECT_DEMOTE_AFTER && h.successesOn(network) == 0) return true
        if (h.missedRefreshCount >= MISSED_REFRESH_DEMOTE_AFTER && h.successesOn(network) == 0) return true
        return false
    }

    /** BLOCK v1.0.75 (D-7): is this host cooling down after a failure ON [network]? */
    internal fun inFailureCooldown(
        c: AutoModeCandidate,
        history: Map<String, ServerHistoryView>,
        network: NetworkType,
        now: Long,
    ): Boolean {
        val h = history.viewOf(c) ?: return false
        val failedAt = h.lastFailureAtOn(network) ?: return false
        return now - failedAt < FAILURE_COOLDOWN_MS
    }

    /**
     * BLOCK v1.0.75 (C3/D-5) — the single place a verified tunnel is published.
     *
     * Extracted from the attempt loop so the last-known-good fast path and the
     * normal walk share every consequence of a success: wedge clearance, the
     * remaining-candidates snapshot, ownership (R8), the Connected state (with
     * its origin), the connected watcher, and the durable CONNECTED record.
     */
    private suspend fun publishConnected(
        server: AutoModeCandidate,
        protocol: AutoModeProtocol,
        servers: List<AutoModeCandidate>,
        wedgeKey: String?,
        attemptProtocol: AutoModeProtocol?,
        attemptToken: String?,
        attemptNetwork: NetworkType,
        attemptStartedAt: Long?,
        attemptKey: Long,
        expectedRunEpoch: Int,
    ) {
        // Publication and Stop must have one ordering. The connect operation can
        // complete concurrently with Stop; cancellation alone is not an ownership
        // guarantee when a protocol stack returns from a non-cooperative callback.
        // If Stop won, reject this late success. If publication wins, Stop waits
        // for the lock and then tears down the just-published tunnel normally.
        synchronized(transitionLock) {
            if (!isRunEpochCurrentLocked(expectedRunEpoch)) {
                adapter.log("[AUTO] Ignoring late tunnel success from an ended run")
                return
            }
            // FIX-3: a verified tunnel proves this server does not wedge, so its record
            // is cleared. Without this, a server that wedged twice early in a session
            // could never be rehabilitated and the ledger would drift from "known bad"
            // to "once bad".
            if (wedgeKey != null) wedgeTracker.clear(wedgeKey)
            adapter.log("[AUTO] Tunnel established")
            adapter.log("[AUTO] Connected successfully")
            // A verified tunnel restores confidence without touching history.
            recoveryPolicy.recordSuccess()
            // Keep reconnect counters after a successful dial: a later unexpected
            // drop of this same protocol must consume its configured allowance.
            // A fresh user start/stop resets the counters.
            // ...and re-arms the once-per-tunnel loss guard for the new tunnel.
            lossReported.set(false)
            val tunnelGeneration = connectedTunnelGeneration.incrementAndGet()
            onSuccess(server, protocol)
            // The success hook is external synchronous code and may re-enter
            // stop()/start(). Revalidate before mutating any session-owned fields.
            if (!isRunEpochCurrentLocked(expectedRunEpoch)) {
                adapter.log("[AUTO] Tunnel success callback ended the owning run")
                return
            }
            rememberRemaining(servers, server)
            // A verified tunnel ends the previous failed-server demotion window.
            // R8: remember the exact candidate so an unexpected disconnect can
            // name it and re-seed it for a later reconnect decision.
            connectedCandidate = server
            // BLOCK v1.0.69 PART 1A: stamp the post-connect window start.
            connectedAt = System.currentTimeMillis()
            // BLOCK v1.0.77 (REQ-ORIGIN-001): persist the origin WITH the server it
            // belongs to, before the state is published. A reader that finds the app
            // restarted with this tunnel still up can then still say "started by
            // Auto Connect" instead of degrading to MANUAL — but only after matching
            // the stored key against the live tunnel, so a stale record is inert.
            persistOrigin(runOrigin, serverKey(server))
            connectedNetworkSnapshot = TrafficNetworkSnapshot.capture(
                networkType = { safeNetworkType() },
                wifiSsid = wifiSsidProvider,
            )
            setState(
                AutoModeState.Connected(
                    hostname = server.hostname,
                    ip = server.ip,
                    protocol = protocol,
                    speed = server.speed,
                    ping = server.ping,
                    origin = runOrigin,
                )
            )
            // setState invokes the synchronous onStateChange callback while this
            // monitor is re-entrant. That callback may call stop(), advance the
            // epoch, and tear down the tunnel before control returns here.
            // Never arm a watcher or restore Connected metadata for that ended run.
            if (
                !isRunEpochCurrentLocked(expectedRunEpoch) ||
                _state.value !is AutoModeState.Connected
            ) {
                adapter.log("[AUTO] Connected publication was superseded by its state callback")
                return
            }
            // Set BEFORE the watcher is armed: an OS-level loss can be
            // delivered the instant onTunnelLost is installed, and the loss
            // record needs this protocol.
            connectedProtocolForHistory = protocol
            startConnectedWatcher(protocol, tunnelGeneration, attemptKey)
            // A verified handshake is provisional, not a behavioural success.
            // AutoModeEngine records CONNECTED only after the traffic monitor
            // qualifies sustained real bidirectional traffic for this tunnel.
        }
    }

    /**
     * BLOCK v1.0.75 (C3/D-5) — the best known-good server and the protocol to
     * dial it with, or null when the fast path does not apply. "Best" is the
     * same quality comparator; the first usable protocol in the user's current priority list.
     */
    private fun knownGoodFastTarget(
        all: List<AutoModeCandidate>,
        history: Map<String, ServerHistoryView>,
        network: NetworkType,
        priorities: List<AutoModeProtocol>,
        now: Long,
        wifiSsidHistory: Map<String, ServerWifiSsidHistoryView> = emptyMap(),
    ): Pair<AutoModeCandidate, AutoModeProtocol>? {
        if (history.isEmpty() || network == NetworkType.UNKNOWN) return null
        val cutoff = now - KNOWN_GOOD_WINDOW_MS
        val best = all
            .filter { isKnownGood(it, history, network, cutoff) }
            .sortedForAutoConnect(history, network, now, wifiSsidHistory)
            .firstOrNull() ?: return null
        val usable = usableProtocols(best, priorities)
        if (usable.isEmpty()) return null
        // The user's current Wi-Fi/Cellular priority is authoritative.
        // Connection history may rank servers, but must never reorder protocols.
        return best to usable.first()
    }

    /**
     * The user-configured protocol order is authoritative on every run.
     * History may influence server ranking, but never protocol priority.
     */
    internal fun orderWithRememberedProtocol(
        supported: List<AutoModeProtocol>,
        view: ServerHistoryView?,
    ): List<AutoModeProtocol> = supported

    /**
     * F.29 §10: reorder **only within** `[from, to)` — one run of candidates the
     * quality comparator considers equal — using persisted history.
     *
     * A no-op when there is no history at all, which is what keeps the
     * pre-F.29 ordering bit-identical for a fresh install and for every existing
     * test that does not supply a map.
     */
    private fun applyHistoryTieBreak(
        ordered: MutableList<AutoModeCandidate>,
        from: Int,
        to: Int,
        history: Map<String, ServerHistoryView>,
        network: NetworkType,
        wifiSsidHistory: Map<String, ServerWifiSsidHistoryView>,
    ) {
        if ((history.isEmpty() && wifiSsidHistory.isEmpty()) || to - from < 2) return
        val slice = ordered.subList(from, to)
        val reordered = slice.sortedWith(historyComparator(history, network, wifiSsidHistory))
        for (i in reordered.indices) slice[i] = reordered[i]
    }

    /**
     * Insertion sort over [from, to) comparing only pairs where BOTH sides have a
     * valid RTT. A candidate without a measured RTT acts as a barrier: it is
     * neither moved nor moved past.
     */
    private fun applyRttTieBreak(
        ordered: MutableList<AutoModeCandidate>,
        from: Int,
        to: Int,
    ) {
        for (i in from + 1 until to) {
            val current = ordered[i]
            val rtt = current.activeRttMs
            if (rtt == null) continue
            var j = i - 1
            while (j >= 0) {
                val previous = ordered[j].activeRttMs ?: break
                if (previous <= rtt) break
                ordered[j + 1] = ordered[j]
                j--
            }
            ordered[j + 1] = current
        }
    }

    /**
     * Stage 2F-F.17 (D1): one probe target per **usable** protocol, per server.
     *
     * Phase 5 emitted only `usableProtocols(...).firstOrNull()` — one endpoint per
     * server. That was enough to keep a server whose first protocol was silent,
     * but it made D1's actual rule unrepresentable: "every usable protocol is
     * definitively UNREACHABLE" cannot be evaluated over one endpoint, and a server
     * whose highest-priority endpoint refused was removed on that evidence alone
     * while a healthy second protocol went untested.
     *
     * So every usable protocol is represented, and Protocol Priority stops being a
     * filter here. It remains what it has always been — the order protocols are
     * *attempted* in, decided by [usableProtocols] at dial time. Measuring a
     * protocol in order to decide whether the server is worth keeping is a
     * different question from choosing which protocol to try first, and
     * collapsing them is how a working UDP server once got deleted because its TCP
     * port was closed.
     */
    private fun probeTargets(
        servers: List<AutoModeCandidate>,
        priorities: List<AutoModeProtocol>,
    ): List<ReachabilityTarget> = servers.flatMap { server ->
        usableProtocols(server, priorities).map { protocol ->
            ReachabilityTarget(server, protocol, probeEndpoint(server, protocol))
        }
    }

    private suspend fun runAutoMode() {
        // Deferred network-retry decisions belong to this exact run. If a user
        // stops while an attempt/teardown is unwinding, the old run must not
        // capture the new epoch and schedule a fresh connection.
        val (runEpoch, runOriginForThisRun) = synchronized(transitionLock) {
            sessionEpoch.get() to runOrigin
        }
        val thisRunJob = currentCoroutineContext()[Job]
        // Last-resort terminalization: every admitted run must leave CONNECTING
        // if its coroutine completes exceptionally. Stop/Start invalidate the epoch
        // or replace the job first, so a stale completion cannot overwrite a newer run.
        thisRunJob?.invokeOnCompletion { cause ->
            terminalizeUnexpectedRunCompletion(runEpoch, thisRunJob, cause)
        }
        // v1.0.54 (§1.6.46) PART 1 / R-1: `skipInFlight` is NOT cleared here.
        // This coroutine is the replacement run a Connected-branch skip
        // published, and until its first `setState` the machine still reads
        // Connected — so the coalescing window must stay open until then.
        // `setState` owns the clear; see its comment.
        // Protocol priority profile: the user's ordered list of ENABLED
        // protocols, and the ONLY source of protocol order. There is no
        // default protocol and no implicit fallback — an empty profile means
        // the user switched every protocol off, so there is nothing we are
        // allowed to dial. Refuse before touching a single server.
        val priorities = protocolPriorityProvider()
        adapter.log("[AUTO] Started")
        if (priorities.isEmpty()) {
            adapter.log("[AUTO] No protocol enabled by the user; refusing to start")
            setStateForRunOrCancel(runEpoch, AutoModeState.Error(ERROR_NO_ENABLED_PROTOCOL))
            clearRunJobIfOwned(thisRunJob)
            return
        }
        // v1.0.42 (§1.6.35 / F2): stop before any attempt when the device has no
        // network at all. Placed here — after the protocol check, before the list
        // is resolved and before the continuation is consumed — so the run blames
        // no server, records no wedge, and does not spend the Next-Server position
        // it was handed. §6.8.4 terminal #8.
        if (!isNetworkAvailable()) {
            adapter.log("[AUTO] No network available; stopping before any attempt")
            setStateForRunOrCancel(runEpoch, AutoModeState.Error(ERROR_NO_NETWORK))
            clearRunJobIfOwned(thisRunJob)
            scheduleNetworkRetry(runEpoch)
            return
        }
        adapter.log("[AUTO] Protocols (priority) = ${priorities.joinToString(" > ") { it.id }}")
        // Stage 2F-F.13 (D8): say once, up front, which enabled protocols Auto
        // Connect will not dial — a priority entry that silently does nothing is
        // the hardest kind of protocol bug for a user to diagnose.
        val notAutomatable = priorities.filterNot { it.isAutomatable() }
        if (notAutomatable.isNotEmpty()) {
            adapter.log(
                "[AUTO] Protocol(s) ${notAutomatable.joinToString { it.id }} cannot be automated; " +
                    "skipping them instead of waiting for a timeout",
            )
        }
        adapter.log("[AUTO] Connection budget = ${attemptTimeoutMs() / 1000} seconds per protocol")

        val runOverrideServers = withCurrentRun(runEpoch) { overrideServers }
        val requested = runOverrideServers ?: serverProvider()
        // A provider may be non-cooperative and return after Stop + Start.
        // Do not consume the override slot or continue with a stale catalogue.
        ensureRunEpochCurrentOrCancel(runEpoch)
        // BLOCK v1.0.75 (C3): a Next/continuation run (overrideServers set) must
        // NOT take the fast path — the user asked for a specific place in the
        // list, not for the best-known-good server again.
        val wasOverride = runOverrideServers != null
        withCurrentRun(runEpoch) { overrideServers = null }

        // v1.0.87 — unstable-server quarantine.
        //
        // A server that reached CONNECTED and then died inside
        // ServerQuarantine.RAPID_DROP_MS, twice in a row, is taken out of this
        // run's rotation. Without this, the run's own "rotate away from the
        // dropped server" is defeated exactly when it matters: the recovery
        // path re-seeds a single-server override (or clears the tried-set after
        // an exhausted walk), the provider then ranks the same high-quality
        // server first again, and the user sees the connect/disconnect loop.
        //
        // Filtering is applied to the override list too, because an override
        // list built from `remainingCandidates` can still start with the server
        // that just flapped. When the override list is fully quarantined the
        // provider's own order is used instead, which is the "move on" the
        // recovery policy intended.
        //
        // Never returns an empty list: if EVERY candidate is quarantined, the
        // unfiltered list is used (with a log line). Refusing to start would
        // turn a transient condition into ERROR_NO_SERVER — the permanent stop
        // this pass is removing, not reintroducing.
        val requestedUsable = requested.filterNot { isCandidateQuarantined(it, priorities) }
        val all = if (requestedUsable.size == requested.size) {
            requested
        } else {
            val skipped = requested.size - requestedUsable.size
            val fallback = if (wasOverride) {
                val fallbackServers = serverProvider()
                ensureRunEpochCurrentOrCancel(runEpoch)
                fallbackServers.filterNot { isCandidateQuarantined(it, priorities) }
            } else {
                requestedUsable
            }
            val chosen = if (requestedUsable.isNotEmpty()) requestedUsable else fallback
            if (chosen.isNotEmpty()) {
                adapter.log(
                    "[AUTO] Quarantine: skipping $skipped unstable server(s) this run",
                )
                chosen
            } else {
                adapter.log(
                    "[AUTO] Quarantine: every candidate is cooling down; " +
                        "using the full list rather than refusing to start",
                )
                requested
            }
        }
        // R8 (OQ-7 second chance): a reconnect run must never race a manual
        // connect that began during the settle delay or the list resolution.
        // The seed is consumed here regardless of outcome so it cannot leak into
        // the next run.
        //
        // v1.0.88: this guard used the broad `isTunnelBusy()` (CONNECTED ||
        // CONNECTING || DISCONNECTING) and that made every recovery on an
        // unstable server a no-op. Device log 2026-11-25, public-vpn-102 over
        // OpenVPN:
        //
        //   10:23:24.704  GlobalVpnTracker confirmed disconnected
        //   10:23:24.714  reconnecting (attempt 1/5, delay 2204ms)
        //   10:23:26.921  Started
        //   10:23:26.924  Tunnel owned elsewhere; aborting Auto-Reconnect run
        //   10:23:35.259  setting state=DISCONNECTED, reason=agentDisconnect
        //
        // The tracker still reported our OWN dying tunnel as active for the
        // 10.5 s the OS needed to remove the VPN network, so the run aborted
        // 2 s in and Auto Mode stopped for good. The identity-based predicate
        // [isConnectingToAnotherServer] is exactly the question this guard
        // needs — it blocks only when a DIFFERENT server is being dialled —
        // and it was already used by the loss handler above.
        //
        // The run is a reconnect whenever it was seeded by one OR its origin
        // says so: a rotate-away run deliberately clears the seed, and a
        // catalogue retry after exhaustion has no seed at all, yet both must
        // still refuse to race a manual connect that started during the delay.
        val reconnectTarget = withCurrentRun(runEpoch) {
            pendingReconnectServer.also { pendingReconnectServer = null }
        }
        val reconnectProtocolForRun = withCurrentRun(runEpoch) {
            pendingReconnectProtocol.also { pendingReconnectProtocol = null }
        }
        val reconnectAvoidServerKey = withCurrentRun(runEpoch) {
            pendingReconnectAvoidServerKey.also { pendingReconnectAvoidServerKey = null }
        }
        val wasReconnect = reconnectTarget != null ||
            runOriginForThisRun == ConnectionOrigin.AUTO_RECONNECT
        if (wasReconnect && isConnectingToAnotherServer(reconnectTarget)) {
            adapter.log("[AUTO] Another server is connecting; aborting Auto-Reconnect run")
            setStateForRunOrCancel(runEpoch, AutoModeState.Disconnected)
            return
        }
        // VpnM Phase 1.5: refuse an empty list up-front. Without this the run
        // would fall through to the generic ERROR_NO_SERVER, telling the user
        // to retry a connection that can never start.
        if (all.isEmpty()) {
            adapter.log("[AUTO] Server list is empty; refusing to start")
            setStateForRunOrCancel(runEpoch, AutoModeState.Error(emptyServerListMessage()))
            return
        }
        // Server ordering is independent of protocol ordering (quality DESC).
        // Stage 2F-F.15 (D4): each candidate first collects its representative
        // active RTT (minimum valid RTT over its usable protocols), then the
        // whole list is ranked by the primary keys with RTT as the final
        // tie-break.
        //
        // NOTE — this happens BEFORE this run's own probe below, exactly where
        // quality ranking has always happened. So the RTT used here is whatever
        // earlier probes in this process already recorded, never an RTT this run
        // has not measured. A first-ever run therefore ranks without the
        // tie-break (every candidate null) and subsequent runs benefit. Nothing
        // is fabricated and no ordering was deferred to make this work.
        // F.29 §10.3/§10.4: history is read ONCE per run, as one bounded map, and
        // a failed read is not a failure — the run proceeds on the existing
        // quality order. Nothing here can remove a candidate, and nothing here
        // runs per server.
        val runNetworkSnapshot = TrafficNetworkSnapshot.capture(
            networkType = { safeNetworkType() },
            wifiSsid = wifiSsidProvider,
        )
        val runNetworkType = runNetworkSnapshot.networkType
        val history = loadHistory()
        ensureRunEpochCurrentOrCancel(runEpoch)
        val runWifiSsid = runNetworkSnapshot.wifiSsid
        val exactWifiHistory = if (runNetworkType == NetworkType.WIFI) loadWifiSsidHistory(runWifiSsid) else emptyMap()
        ensureRunEpochCurrentOrCancel(runEpoch)
        val throughputHistory = loadThroughputHistory(runNetworkType)
        ensureRunEpochCurrentOrCancel(runEpoch)
        val throughputRanked = all.withMeasuredThroughput(
            priorities = priorities,
            history = history,
            samples = throughputHistory,
        )

        // BLOCK v1.0.75 (C3/D-5) — the last-known-good fast path. A USER-STARTED
        // run (not a Next continuation, not a reconnect override) first dials the
        // best known-good server with its first user-priority usable protocol, BEFORE the quality
        // sort and the reachability probe. One attempt, the normal per-attempt
        // timeout; on failure the server is marked attempted and the normal
        // pipeline runs. The log names the path and the elapsed time.
        var fastFailedProtocol: Pair<String, AutoModeProtocol>? = null
        var fastSkippedKey: String? = null
        if (runOriginForThisRun == ConnectionOrigin.AUTO_CONNECT && !wasOverride && !wasReconnect) {
            val fastTarget = knownGoodFastTarget(
                throughputRanked, history, runNetworkType, priorities, System.currentTimeMillis(), exactWifiHistory,
            )
            if (fastTarget != null) {
                val (fastServer, fastProtocol) = fastTarget
                val fastStart = System.currentTimeMillis()
                adapter.log(
                    "[AUTO] Fast path: known-good ${fastServer.hostname ?: fastServer.ip} via ${fastProtocol.id}",
                )
                val fastToken = historyToken(runSequence.incrementAndGet(), fastServer, fastProtocol)
                val fastNetworkSnapshot = TrafficNetworkSnapshot.capture(
                    networkType = { safeNetworkType() },
                    wifiSsid = wifiSsidProvider,
                )
                setStateForRunOrCancel(runEpoch, 
                    AutoModeState.Connecting(
                        hostname = fastServer.hostname,
                        ip = fastServer.ip,
                        protocol = fastProtocol,
                        speed = fastServer.speed,
                        ping = fastServer.ping,
                        attempt = 1,
                        total = all.size,
                        origin = runOriginForThisRun,
                    )
                )
                val fastAttemptKey = nextAttemptKey()
                adapter.armTunnelWatch(fastAttemptKey, fastProtocol)
                if (!isNetworkAvailable()) {
                    stopForNetworkLoss("before fast-path dial", runEpoch)
                    return
                }
                // Match the normal protocol loop: read the configured budget
                // before starting the clock, then exclude local state publication
                // and watcher setup from the endpoint's dial timeout.
                val fastTimeoutMs = attemptTimeoutMs()
                val fastStartedAt = System.currentTimeMillis()
                val fastDeadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(fastTimeoutMs)
                var fastOutcome: AttemptOutcome? = null
                try {
                    val fastConnectCompleted = withTimeoutOrNull(
                        java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                            (fastDeadlineNanos - System.nanoTime()).coerceAtLeast(0L),
                        ),
                    ) {
                        adapter.connect(fastServer, fastProtocol, fastAttemptKey)
                        true
                    } ?: false
                    ensureRunEpochCurrentOrCancel(runEpoch)
                    val fastRemainingMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                        (fastDeadlineNanos - System.nanoTime()).coerceAtLeast(0L),
                    )
                    fastOutcome = if (fastConnectCompleted && fastRemainingMs > 0L) {
                        adapter.awaitArmedOutcome(fastAttemptKey, fastProtocol, fastRemainingMs).also {
                            ensureRunEpochCurrentOrCancel(runEpoch)
                        }
                    } else {
                        AttemptOutcome.TIMED_OUT
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    adapter.log("[AUTO] Fast path connect threw ${e.javaClass.simpleName}")
                    withContext(NonCancellable) { adapter.disconnect() }
                    ensureRunEpochCurrentOrCancel(runEpoch)
                }
                // BLOCK v1.0.77 (fast-path hardening): a press during the fast
                // attempt is a USER SKIP, exactly like a press during the normal
                // walk. Before this, `skipRequested` was only consumed at the top
                // of the per-server loop (`skipRequested.set(false)`), so a press
                // that landed inside the fast attempt was silently swallowed by
                // that reset — the operator's tap did nothing at all. The press
                // now cancels the fast attempt (neutral history), and the server
                // is skipped for this run as an explicit user request.
                if (!isNetworkAvailable()) {
                    stopForNetworkLoss("during fast-path connection", runEpoch)
                    return
                }
                val fastSkipped = withCurrentRun(runEpoch) {
                    skipRequested.get().also { if (it) skipRequested.set(false) }
                }
                if (!fastSkipped && fastOutcome == AttemptOutcome.TUNNEL_UP) {
                    adapter.log("[AUTO] Fast path succeeded in ${System.currentTimeMillis() - fastStart} ms")
                    withCurrentRun(runEpoch) { sessionTriedKeys.add(serverKey(fastServer)) }
                    publishConnected(
                        server = fastServer,
                        protocol = fastProtocol,
                        servers = all,
                        wedgeKey = wedgeKey(fastServer),
                        attemptProtocol = fastProtocol,
                        attemptToken = fastToken,
                        attemptNetwork = runNetworkType,
                        attemptStartedAt = fastStartedAt,
                        attemptKey = fastAttemptKey,
                        expectedRunEpoch = runEpoch,
                    )
                    return
                }
                if (fastSkipped) {
                    adapter.log(
                        "[AUTO] Fast path skipped by user; continuing with the normal pipeline",
                    )
                } else {
                    adapter.log(
                        "[AUTO] Fast path failed in ${System.currentTimeMillis() - fastStart} ms; " +
                            "continuing with the normal pipeline",
                    )
                }
                withContext(NonCancellable) { adapter.disconnect() }
                ensureRunEpochCurrentOrCancel(runEpoch)
                withCurrentRun(runEpoch) { sessionTriedKeys.add(serverKey(fastServer)) }
                // A failed fast attempt is not a server verdict. Continue on the
                // same server with its next enabled protocol; only the protocol
                // already tested by the fast path is excluded from this run.
                // A user skip remains a server-level skip for this run.
                if (fastSkipped) {
                    recordHistory(
                        server = fastServer,
                        protocol = fastProtocol,
                        eventType = HistoryEventType.ATTEMPT_CANCELLED,
                        outcome = HistoryOutcome.NEUTRAL,
                        reason = HistoryFailureReason.USER_CANCELLED,
                        networkType = fastNetworkSnapshot.networkType,
                        wifiSsid = fastNetworkSnapshot.wifiSsid,
                        token = fastToken,
                        startedAt = fastStartedAt,
                    )
                    ensureRunEpochCurrentOrCancel(runEpoch)
                } else {
                    recordHistory(
                        server = fastServer,
                        protocol = fastProtocol,
                        eventType = HistoryEventType.PROTOCOL_ATTEMPT,
                        outcome = HistoryOutcome.NEUTRAL,
                        reason = HistoryFailureReason.NO_VERDICT,
                        networkType = fastNetworkSnapshot.networkType,
                        wifiSsid = fastNetworkSnapshot.wifiSsid,
                        token = fastToken,
                        startedAt = fastStartedAt,
                    )
                    ensureRunEpochCurrentOrCancel(runEpoch)
                }
                if (fastSkipped) fastSkippedKey = wedgeKey(fastServer)
                else fastFailedProtocol = serverKey(fastServer) to fastProtocol
            }
        }

        val qualitySortedByQuality = throughputRanked
            .withActiveRtt(priorities)
            .sortedForAutoConnect(history, runNetworkType, wifiSsidHistory = exactWifiHistory)
        // Recovery ordering is applied AFTER quality sorting: confirmed server
        // faults prioritize the dropped server; ambiguous losses move it behind
        // alternatives without removing it from the global allowance check.
        val qualitySorted = when {
            runOriginForThisRun == ConnectionOrigin.AUTO_RECONNECT && reconnectTarget != null -> {
                val targetKey = serverKey(reconnectTarget)
                val targetIndex = qualitySortedByQuality.indexOfFirst { serverKey(it) == targetKey }
                if (targetIndex > 0) {
                    adapter.log("[AUTO] Recovery target ${reconnectTarget.hostname ?: reconnectTarget.ip} moved ahead of quality-ranked servers")
                    listOf(qualitySortedByQuality[targetIndex]) +
                        qualitySortedByQuality.filterIndexed { index, _ -> index != targetIndex }
                } else {
                    qualitySortedByQuality
                }
            }
            reconnectAvoidServerKey != null -> {
                val avoidIndex = qualitySortedByQuality.indexOfFirst {
                    serverKey(it) == reconnectAvoidServerKey
                }
                if (avoidIndex >= 0 && avoidIndex < qualitySortedByQuality.lastIndex) {
                    adapter.log("[AUTO] Ambiguously dropped server moved behind alternatives for this recovery pass")
                    qualitySortedByQuality.filterIndexed { index, _ -> index != avoidIndex } +
                        qualitySortedByQuality[avoidIndex]
                } else {
                    qualitySortedByQuality
                }
            }
            else -> qualitySortedByQuality
        }
        adapter.log("[AUTO] Servers available = ${all.size}")
        adapter.log("[AUTO] Sorted by quality")

        // The configured reconnect allowance is a hard bound for each
        // server/protocol pair throughout this Auto Mode session. Do NOT clear
        // counters and start another cycle when every pair is exhausted: that
        // silently re-admits the same unstable endpoint forever.
        if (runOriginForThisRun == ConnectionOrigin.AUTO_RECONNECT) {
            val allAllowancesExhausted = withCurrentRun(runEpoch) {
                val retryLimit = maxAttemptsPerServer().coerceAtLeast(1)
                qualitySorted.none { candidate ->
                    usableProtocols(candidate, priorities).isNotEmpty() &&
                        synchronized(reconnectLock) {
                            usableProtocols(candidate, priorities).any { protocol ->
                                (attemptsPerServerProtocol[serverProtocolRetryKey(candidate, protocol)] ?: 0) < retryLimit
                            }
                        }
                }
            }
            if (allAllowancesExhausted) {
                adapter.log(
                    "[AUTO] Reconnect allowance exhausted for every server; " +
                        "stopping instead of starting an unbounded fresh cycle",
                )
                setStateForRunOrCancel(runEpoch, AutoModeState.Error(ERROR_RECONNECT_LIMIT))
                clearRunJobIfOwned(thisRunJob)
                return
            }
        }

        // The server retry allowance is enforced before its protocol loop below.
        // Keep the server quality ranking unchanged.
        val ranked = qualitySorted

        // Reachability is lazy: test only the server about to be dialled.
        // The first connection no longer waits for probes across the full catalogue.
        var servers = ranked
        adapter.log("[AUTO] Reachability checks will run just-in-time per server")

        if (servers.isEmpty()) {
            adapter.log("[AUTO] No compatible server found")
            setStateForRunOrCancel(runEpoch, AutoModeState.Error(ERROR_NO_SERVER))
            return
        }

        val attempted = mutableSetOf<String>()
        // BLOCK v1.0.75 (C3): a server the fast path already dialled and lost is
        // not re-dialled by this run's normal walk.
        fastSkippedKey?.let { attempted.add(it) }
        var attempt = 0
        // BLOCK v1.0.81: a continuation run (Try Next / Auto-Reconnect) keeps the
        // session position; only a fresh start begins a new one.
        val continuesSession = skipInFlight ||
            runOriginForThisRun == ConnectionOrigin.AUTO_RECONNECT
        withCurrentRun(runEpoch) {
            if (!continuesSession) {
                sessionAttempts = 0
                sessionTotal = 0
            }
            if (servers.size > sessionTotal) sessionTotal = servers.size
        }
        // F.29: the run's identity for history tokens. One run visits each
        // (server, protocol) pair at most once, so this plus the pair is a
        // collision-free token.
        val runToken = runSequence.incrementAndGet()

        // v1.0.31 (OP-R6 / D-5), identity-based in v1.0.42 (§1.6.35 / F6): a
        // press taken while Connected asked this run to continue after the server
        // that connected. The value is consumed HERE, once, and cleared
        // immediately — see [resumeFromServerKey] for why consumption happens at
        // read time rather than at a terminal branch (an internal R8 reconnect
        // calls start() directly and must never inherit a stale position).
        //
        // The key is looked up in the list THIS run resolved, so a re-sort cannot
        // shift the start position. If the server has left the dataset, the run
        // starts from the top and says so — it never restarts silently.
        val resumeKey = withCurrentRun(runEpoch) {
            resumeFromServerKey.also { resumeFromServerKey = null }
        }
        val matchedAt = resumeKey?.let { key ->
            servers.indexOfFirst { serverKey(it) == key }
        } ?: -1
        val startAt = if (matchedAt >= 0) {
            val pos = matchedAt + 1
            adapter.log(
                "[AUTO] Continuing after $resumeKey; starting at index $pos of ${servers.size}",
            )
            pos
        } else {
            if (resumeKey != null) {
                adapter.log("[AUTO] Previous connected server no longer in the list; starting from the top")
            }
            0
        }
        // BLOCK v1.0.69 PART 2 (Option A) — exactly one exploration candidate,
        // placed SECOND (startAt+1) so it runs only if the first pick fails. The
        // candidate is a previously-failed/uncertain server (tier >= INCONCLUSIVE,
        // never a proven current-network success) and never the first pick; if none
        // is eligible the ranked list is unchanged. Reachability, protocol
        // eligibility, IPv4 dedup and VPN-first routing are untouched.
        // BLOCK v1.0.75 (C7) — exactly ONE exploration candidate per run: a
        // previously attempted server with no success on this network, chosen by
        // the OLDEST attempt. Never a never-attempted server, never the first
        // pick; SECOND by default (EXPLORATION_FIRST_EVERY_K_RUNS = 0).
        servers = servers.withSingleExploration(
            startAt = startAt,
            key = { serverKey(it) },
            eligible = { c ->
                val h = history.viewOf(c)
                h != null && h.hasHistory && h.successesOn(runNetworkType) == 0 && h.lastAttemptAt != null
            },
            ageKey = { c -> history.viewOf(c)?.lastAttemptAt },
            firstEveryK = EXPLORATION_FIRST_EVERY_K_RUNS,
            runIndex = runSequence.get().toInt(),
        )

        // BLOCK v1.0.75 (C5/D-7) — a server that failed on THIS network cools
        // down for FAILURE_COOLDOWN_MS. It is not dropped: it is moved behind
        // every non-cooling candidate (stable), so it is still tried when
        // nothing else remains — never skipped forever.
        val coolingDown = servers.filter { inFailureCooldown(it, history, runNetworkType, now = System.currentTimeMillis()) }
        if (coolingDown.isNotEmpty() && coolingDown.size < servers.size) {
            adapter.log("[AUTO] Cooldown: deferring ${coolingDown.size} server(s) that failed on this network")
            servers = servers.filterNot { inFailureCooldown(it, history, runNetworkType, System.currentTimeMillis()) } +
                coolingDown
        }

        for (i in startAt until servers.size) {
            val server = servers[i]
            if (!currentCoroutineContext().isActive) return
            if (!adapter.lastEngineTeardownConfirmed()) {
                adapter.log("[AUTO] Stopping Auto Mode: previous VPN engine teardown is UNCONFIRMED")
                setStateForRunOrCancel(runEpoch, AutoModeState.Error(ERROR_TEARDOWN_UNCONFIRMED))
                clearRunJobIfOwned(thisRunJob)
                return
            }

            // v1.0.42 (§1.6.35 / F2): the network can drop mid-run. Re-checked
            // before every server so a lost connection stops the run instead of
            // marking the rest of the list TIMED_OUT — each of which would earn a
            // WedgeTracker strike for a failure the server did not cause.
            if (!isNetworkAvailable()) {
                adapter.log("[AUTO] Network lost; stopping before the next attempt")
                setStateForRunOrCancel(runEpoch, AutoModeState.Error(ERROR_NO_NETWORK))
                clearRunJobIfOwned(thisRunJob)
                scheduleNetworkRetry(runEpoch)
                return
            }

            val key = wedgeKey(server)
            if (!attempted.add(key)) continue

            // BLOCK v1.0.75 (D-2): everything the walk visits counts as tried
            // for the session — attempted, rejected, wedge-excluded or
            // connected — so Try Next never re-offers it.
            withCurrentRun(runEpoch) { sessionTriedKeys.add(serverKey(server)) }

            // FIX-3: a server that has already wedged this process twice is skipped for the
            // rest of the session. Checked here — after de-duplication and before any dial —
            // so an excluded server consumes no retry budget, no attempt counter and, above
            // all, no native admission.
            if (wedgeTracker.isExcluded(key)) {
                adapter.log(
                    "[AUTO] Skipping ${server.hostname ?: server.ip}: excluded for this " +
                            "session after ${wedgeTracker.countFor(key)} wedges",
                )
                continue
            }

            // VpnM Phase 3 "Cursor": the absolute position of the server being
            // tried, counted over the whole (post-filter) list, so the UI can say
            // "server #5 of 20" rather than only "attempt 1 of 3".
            // v1.0.31: the loop index IS that position, so it is used directly
            // instead of a linear `indexOf` search (which also mis-reported the
            // first of two equal candidates).
            withCurrentRun(runEpoch) {
                currentServerIndex = i
                totalServerCount = servers.size
            }

            // Stage 2F-F.13 (D2 + D8 + Y4): the protocols to try for THIS server,
            // in the user's Protocol Priority order, via the one capability decision
            // the controller owns. A server stays eligible as long as one protocol is
            // usable — the highest-priority protocol being unusable never disqualifies
            // it. Protocols the app cannot drive unattended (L2TP/IPsec) and protocols
            // with no valid protocol-specific connection information are dropped here,
            // before the attempt, instead of being entered and then waited out.
            val supported = usableProtocols(server, priorities).filterNot { protocol ->
                val alreadyTriedByFastPath = fastFailedProtocol == (serverKey(server) to protocol)
                val reconnectAllowanceSpent = if (runOriginForThisRun != ConnectionOrigin.AUTO_RECONNECT) {
                    false
                } else {
                    val retryKey = serverProtocolRetryKey(server, protocol)
                    withCurrentRun(runEpoch) {
                        synchronized(reconnectLock) {
                            (attemptsPerServerProtocol[retryKey] ?: 0) >= maxAttemptsPerServer().coerceAtLeast(1)
                        }
                    }
                }
                alreadyTriedByFastPath || reconnectAllowanceSpent
            }
            if (supported.isEmpty()) {
                adapter.log("[AUTO] Skipping ${server.hostname ?: server.ip}: no supported protocol with remaining reconnect allowance")
                continue
            }
            val serverTargets = probeTargets(listOf(server), priorities)
            if (reachabilityFilter != null && serverTargets.isNotEmpty()) {
                val probeStartedAt = System.currentTimeMillis()
                val gate = try {
                    adapter.log(
                        "[AUTO] Checking ${server.hostname ?: server.ip} reachability " +
                            "(${serverTargets.size} usable endpoint(s))",
                    )
                    reachabilityFilter.invoke(serverTargets)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    adapter.log(
                        "[AUTO] Reachability check failed for ${server.hostname ?: server.ip}: " +
                            "${e.javaClass.simpleName}; keeping candidate",
                    )
                    null
                }
                ensureRunEpochCurrentOrCancel(runEpoch)
                if (gate != null && gate.kept.isEmpty() && gate.allUnreachable) {
                    adapter.log(
                        "[AUTO] Skipping ${server.hostname ?: server.ip}: all usable endpoints " +
                            "unreachable (${System.currentTimeMillis() - probeStartedAt}ms)",
                    )
                    continue
                }
                adapter.log(
                    "[AUTO] Reachability accepted ${server.hostname ?: server.ip} " +
                        "in ${System.currentTimeMillis() - probeStartedAt}ms",
                )
            }
            // The enabled protocol list already follows the user's saved
            // Wi-Fi/Cellular priority; history must not reorder this sequence.
            val protocolOrder = orderWithRememberedProtocol(supported, history.viewOf(server))
            attempt++
            withCurrentRun(runEpoch) { sessionAttempts++ }
            adapter.log("[AUTO] Trying #$attempt ${server.hostname ?: server.ip}")
            withCurrentRun(runEpoch) {
                rememberRemaining(servers, server)
                skipRequested.set(false)
            }

            // AUTOCONNECT-AUDIT D-2: the per-server cumulative NATIVE_BUSY retry-delay
            // budget that used to be accumulated here is gone. A refusal is no longer
            // answered with a fixed number of blind retries; the controller waits for the
            // observable slot release instead (see the NATIVE_BUSY branch below).

            var connectedProtocol: AutoModeProtocol? = null
            var connectedAttemptKey: Long? = null
            // AUTOCONNECT-AUDIT D-5: at most one wedge per server per run. The ledger
            // counts "runs in which this server produced no tunnel", so trying a second
            // protocol on the same server must not count as a second strike.
            var wedgedThisServer = false
            // F.29 §8.2: whether at least one protocol on THIS server was rejected
            // at the endpoint layer. Only then may the server be abandoned as a
            // server-attributable failure; timeouts alone never qualify.
            var sawEndpointRejection = false
            // F.29 §8.4: a user skip ends this server's turn without saying
            // anything about the server, so it must not be recorded as abandonment.
            var skippedByUser = false
            // F.29: the attempt context of the protocol iteration currently
            // running, mirrored to function scope. The authoritative success
            // point (§8.1) sits AFTER the protocol loop has closed, so the
            // loop's own locals are already out of scope there — and their
            // final values are exactly what the success record must carry.
            // Reset per server so a previous server's context can never leak.
            var lastAttemptProtocol: AutoModeProtocol? = null
            var lastAttemptToken: String? = null
            var lastAttemptNetwork: NetworkType = NetworkType.UNKNOWN
            var lastAttemptWifiSsid: String? = null
            var lastAttemptStartedAt: Long? = null
            for (protocol in protocolOrder) {
                if (!currentCoroutineContext().isActive) return
                // A local connect exception can continue to the next protocol
                // without passing through the post-await network check below.
                // Re-check physical connectivity at the protocol boundary too,
                // so one failed local dial cannot cause remaining protocols to
                // be attempted while the device is already offline.
                if (!isNetworkAvailable()) {
                    stopForNetworkLoss("before ${protocol.id} protocol attempt", runEpoch)
                    return
                }
                // The configured timeout is a PER-PROTOCOL attempt budget.
                // Do not share one deadline across the server's protocols: with
                // three usable protocols and T=10s, each protocol receives its
                // own 10s window (up to 30s total, excluding probe/teardown time).
                val protocolTimeoutMs = attemptTimeoutMs()

                // F.29: measured from here, so `durationMs` describes the attempt
                // rather than the run. The network type is read per attempt — the
                // user can move between Wi-Fi and mobile data mid-run, and the
                // record should say which one this attempt actually used.
                val attemptToken = historyToken(runToken, server, protocol)
                val attemptNetworkSnapshot = TrafficNetworkSnapshot.capture(
                    networkType = { safeNetworkType() },
                    wifiSsid = wifiSsidProvider,
                )
                val attemptNetwork = attemptNetworkSnapshot.networkType
                val attemptWifiSsid = attemptNetworkSnapshot.wifiSsid
                // Mirrored for the success funnel, which runs after this loop
                // has closed (see the declarations above).
                lastAttemptProtocol = protocol
                lastAttemptToken = attemptToken
                lastAttemptNetwork = attemptNetwork
                lastAttemptWifiSsid = attemptWifiSsid

                setStateForRunOrCancel(runEpoch, 
                    AutoModeState.Connecting(
                        hostname = server.hostname,
                        ip = server.ip,
                        protocol = protocol,
                        speed = server.speed,
                        ping = server.ping,
                        // BLOCK v1.0.81: the session position, not this run's.
                        attempt = sessionAttempts.coerceAtLeast(1),
                        total = maxOf(sessionTotal, servers.size),
                        origin = runOriginForThisRun,
                    )
                )

                // Stage 2F-F.28 Fix D: arm the tunnel watcher BEFORE the connect
                // request. Previously the watcher was armed inside awaitTunnel(),
                // i.e. after connect() had already been issued, so a fast
                // CONNECTED could arrive with nobody listening and be lost.
                val attemptKey = nextAttemptKey()
                adapter.armTunnelWatch(attemptKey, protocol)

                // The per-protocol budget starts at the actual dial boundary,
                // not while publishing UI state or arming the watcher. Those
                // preparation steps are local work; if they consume the budget,
                // withTimeoutOrNull(0) skips connect() entirely and the controller
                // can falsely record a server wedge for an endpoint never dialled.
                val attemptStartedAt = System.currentTimeMillis()
                val protocolDeadlineNanos = System.nanoTime() +
                    java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(protocolTimeoutMs)
                fun remainingProtocolBudgetMs(): Long =
                    java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                        (protocolDeadlineNanos - System.nanoTime()).coerceAtLeast(0L),
                    )
                lastAttemptStartedAt = attemptStartedAt

                // Reconnect allowance is consumed at the actual protocol dial,
                // not when the tunnel-loss callback fires. If the network is
                // unavailable during backoff, no retry has happened yet.
                if (runOriginForThisRun == ConnectionOrigin.AUTO_RECONNECT &&
                    protocol == reconnectProtocolForRun &&
                    (reconnectTarget == null || serverKey(server) == serverKey(reconnectTarget))
                ) {
                    val retryKey = serverProtocolRetryKey(server, protocol)
                    val retryLimit = maxAttemptsPerServer().coerceAtLeast(1)
                    val dialNumber = withCurrentRun(runEpoch) {
                        synchronized(reconnectLock) {
                            val used = attemptsPerServerProtocol[retryKey] ?: 0
                            if (used < retryLimit) attemptsPerServerProtocol[retryKey] = used + 1
                            used + 1
                        }
                    }
                    adapter.log("[AUTO] Reconnect dial $dialNumber/$retryLimit for ${server.hostname ?: server.ip} (${protocol.id})")
                }

                var connectCompleted = false
                try {
                    connectCompleted = withTimeoutOrNull(remainingProtocolBudgetMs()) {
                        adapter.connect(server, protocol, attemptKey)
                        true
                    } ?: false
                } catch (e: VpnPermissionMissingException) {
                    adapter.log("[AUTO] VPN permission missing; stopping Auto Mode")
                    // F.29 §8.4: a local failure. Recorded so the attempt is not
                    // invisible, but it is NEUTRAL — the server was never tried.
                    withContext(NonCancellable) {
                        recordHistory(
                            server = server,
                            protocol = protocol,
                            eventType = HistoryEventType.PROTOCOL_ATTEMPT,
                            outcome = HistoryOutcome.NEUTRAL,
                            reason = HistoryFailureReason.PERMISSION_DENIED,
                            networkType = attemptNetwork,
                            wifiSsid = attemptWifiSsid,
                            token = attemptToken,
                            startedAt = attemptStartedAt,
                        )
                    }
                    ensureRunEpochCurrentOrCancel(runEpoch)
                    adapter.disconnect()
                    ensureRunEpochCurrentOrCancel(runEpoch)
                    setStateForRunOrCancel(runEpoch, AutoModeState.Error(ERROR_VPN_PERMISSION))
                    clearRunJobIfOwned(thisRunJob)
                    return
                } catch (e: CancellationException) {
                    // v1.0.52 (§1.6.44) TASK B.3(b): a cancelled connect is not a
                    // protocol failure. Rethrowing lets the run unwind as
                    // cancelled instead of being reported as "this protocol
                    // threw" and rotating to the next one.
                    throw e
                } catch (e: Exception) {
                    adapter.log("[AUTO] Connect threw ${e.javaClass.simpleName}: ${e.message}")
                    // v1.0.52 TASK B.3(b): teardown must survive the cancellation
                    // that caused this catch — `disconnect()` suspends, and a
                    // cancelled context would abort it before the teardown ran,
                    // leaving the half-established attempt behind.
                    withContext(NonCancellable) { adapter.disconnect() }
                    ensureRunEpochCurrentOrCancel(runEpoch)
                    if (!adapter.lastTeardownWasResolved()) {
                        adapter.log("[AUTO] Stopping protocol rotation: previous engine teardown is UNCONFIRMED")
                        break
                    }
                    // v1.0.31 (AUTOCONNECT-FIX, D-2 / OP-R4): a thrown exception
                    // is one (server, protocol) failing, so it advances to the
                    // NEXT PROTOCOL — the same transition as every other
                    // non-timeout outcome. Before v1.0.31 this was `break`,
                    // which skipped the server's remaining protocols and jumped
                    // to the next server: two failures with identical meaning
                    // rotated at different granularity, so a server that threw
                    // on its first protocol never got a chance at its second.
                    //
                    // F.29 §8.4: a throw with no verdict is a LOCAL event. It is
                    // recorded, and it is NEUTRAL — the endpoint was never shown
                    // to be at fault.
                    recordHistory(
                        server = server,
                        protocol = protocol,
                        eventType = HistoryEventType.PROTOCOL_ATTEMPT,
                        outcome = HistoryOutcome.NEUTRAL,
                        reason = HistoryFailureReason.CONNECT_THREW,
                        networkType = attemptNetwork,
                        wifiSsid = attemptWifiSsid,
                        token = attemptToken,
                        startedAt = attemptStartedAt,
                    )
                    ensureRunEpochCurrentOrCancel(runEpoch)
                    continue
                }
                ensureRunEpochCurrentOrCancel(runEpoch)
                val remainingAfterConnectMs = remainingProtocolBudgetMs()
                val outcome = if (connectCompleted && remainingAfterConnectMs > 0L) {
                    adapter.awaitArmedOutcome(attemptKey, protocol, remainingAfterConnectMs).also {
                        ensureRunEpochCurrentOrCancel(runEpoch)
                    }
                } else {
                    AttemptOutcome.TIMED_OUT
                }

                if (!currentCoroutineContext().isActive) return
                if (!isNetworkAvailable()) {
                    stopForNetworkLoss("during protocol attempt", runEpoch)
                    return
                }

                val protocolSkippedByUser = withCurrentRun(runEpoch) {
                    skipRequested.get().also { if (it) skipRequested.set(false) }
                }
                if (protocolSkippedByUser) {
                    adapter.log("[AUTO] Protocol skipped by user; trying the next protocol of this server")
                    adapter.disconnect()
                    ensureRunEpochCurrentOrCancel(runEpoch)
                    connectedProtocol = null
                    // F.29 §8.4: the user cancelled. Nothing about the server was
                    // learned, so this is NEUTRAL and the server is not abandoned.
                    skippedByUser = true
                    recordHistory(
                        server = server,
                        protocol = protocol,
                        eventType = HistoryEventType.ATTEMPT_CANCELLED,
                        outcome = HistoryOutcome.NEUTRAL,
                        reason = HistoryFailureReason.USER_CANCELLED,
                        networkType = attemptNetwork,
                        wifiSsid = attemptWifiSsid,
                        token = attemptToken,
                        startedAt = attemptStartedAt,
                    )
                    ensureRunEpochCurrentOrCancel(runEpoch)
                    if (!adapter.lastTeardownWasResolved()) {
                        adapter.log("[AUTO] User skip teardown is UNCONFIRMED; stopping protocol rotation")
                        break
                    }
                    // BLOCK v1.0.75 (D-1): ONE press skips the CURRENT PROTOCOL
                    // attempt (cancelled through the adapter, stale-callback safe
                    // via the attempt token) and continues with the next enabled
                    // protocol of the SAME server. The next server is reached
                    // only when this server's protocols are exhausted — the
                    // cancel itself is recorded NEUTRAL above.
                    continue
                }

                if (outcome == AttemptOutcome.TUNNEL_UP) {
                    connectedProtocol = protocol
                    connectedAttemptKey = attemptKey
                    break
                }

                // v1.0.53 (§1.6.45) TASK B.6: the data does not carry what this
                // protocol needs, so nothing was dialled and nothing was waited for.
                //
                // Handled before the NATIVE_BUSY branch because it is a distinct,
                // cheap verdict: there is no slot to wait for (no native attempt was
                // started) and no own-tunnel re-check to do (nothing could have come
                // up). It rotates to the NEXT PROTOCOL on the same server — the
                // server itself may be perfectly reachable over SSTP or SoftEther —
                // and it records NO wedge, because a stripped config says nothing
                // about the endpoint. That is the same transition as every other
                // non-timeout failure (v1.0.31 D-2), so the no-terminal contract of
                // v1.0.37 is untouched.
                if (outcome == AttemptOutcome.MISSING_CONFIG) {
                    adapter.log(
                        "[AUTO] MISSING_CONFIG on ${server.hostname ?: server.ip}/" +
                                "${protocol.id}; no profile bytes for this protocol, " +
                                "moving to the next protocol (no wedge, no wait)",
                    )
                    // F.29 §8.4: a data defect, never the endpoint's fault.
                    recordHistory(
                        server = server,
                        protocol = protocol,
                        eventType = HistoryEventType.PROTOCOL_ATTEMPT,
                        outcome = HistoryOutcome.NEUTRAL,
                        reason = HistoryFailureReason.DATA_MISSING_CONFIG,
                        networkType = attemptNetwork,
                        wifiSsid = attemptWifiSsid,
                        token = attemptToken,
                        startedAt = attemptStartedAt,
                    )
                    ensureRunEpochCurrentOrCancel(runEpoch)
                    continue
                }

                // Stage 2F-F.28AA: the start was refused because this application's own
                // previous native operation is still unresolved.
                //
                // The selected server was never contacted, so there is nothing to conclude
                // about it. Advancing the protocol or server cursor here is what made Auto
                // Mode walk a healthy server list and finish with ERROR_NO_SERVER while the
                // only fault was our own stuck native operation.
                //
                // Fail-closed: the registry still holds the slot and nothing here may
                // circumvent that.
                //
                // AUTOCONNECT-AUDIT D-2 (supersedes the F.28AL-Y retry-after-refusal policy):
                // the previous policy spent two fixed 2 s retries and then terminated the
                // whole run. Device evidence on 2026-10-17 showed that premise was wrong —
                // the "previous cleanup completes within ~1.1 s" figure describes a teardown
                // of an operation that has ALREADY finished, not the lifetime of one still
                // inside nativeConnectWithHub, which is bounded by 5 x attemptTimeoutMs and
                // measured 18.9 s. The run therefore died 27 ms before the native operation
                // returned on its own. The slot release is observable, so it is waited for.
                var ownershipAttemptKey = attemptKey
                if (outcome == AttemptOutcome.NATIVE_BUSY) {
                    // F.29 §8.4: our own previous native operation still held the
                    // slot, so the server was never contacted. NEUTRAL, no counter,
                    // no matter how many times this branch runs.
                    recordHistory(
                        server = server,
                        protocol = protocol,
                        eventType = HistoryEventType.PROTOCOL_ATTEMPT,
                        outcome = HistoryOutcome.NEUTRAL,
                        reason = HistoryFailureReason.NATIVE_SLOT_BUSY,
                        networkType = attemptNetwork,
                        wifiSsid = attemptWifiSsid,
                        token = attemptToken,
                        startedAt = attemptStartedAt,
                    )
                    ensureRunEpochCurrentOrCancel(runEpoch)
                    // v1.0.36 (AUTOCONNECT-FIX-6, Fix-1): before treating NATIVE_BUSY as a
                    // failure, check whether our OWN tunnel is actually up.
                    //
                    // awaitArmedOutcome's timeout can fire a few hundred milliseconds before
                    // the CONNECTED notification arrives, which makes isNativeSlotBusy() true
                    // because OUR OWN operation is still running. Entering the wait in that
                    // state keeps the controller holding the slot that the very tunnel it
                    // just established needs, and the terminal then destroys a live tunnel.
                    //
                    // Device evidence (DEVICE_VERIFY_AUTOCONNECT_FIX_4_UNFILTERED_REPORT.md
                    // §5.3): 3 of 4 runs destroyed a WORKING tunnel — `DHCP SUCCESS` and
                    // `SLOT_UNRELEASED_DIAG … tracker=CONNECTED ownTunnel=true` were logged
                    // by the very code that then destroyed it — and 1 run excluded a healthy
                    // server after two false wedges.
                    //
                    // This is the same check the post-attempt branch already performs (the
                    // `ownTunnelUp` block below). It was simply missing from this branch, so a
                    // healthy tunnel racing the timeout took the failure path. Exiting through
                    // `break` reuses the existing success path: the `connectedProtocol != null`
                    // block after the protocol loop sets Connected, calls onSuccess and starts
                    // the connected watcher. No wedge is recorded, because the endpoint did
                    // not fail — our own operation succeeded.
                    if (adapter.isOwnTunnelEstablishedForAttempt(attemptKey, protocol)) {
                        adapter.log(
                            "[AUTO] Exact attempt owner is established despite NATIVE_BUSY; treating attempt as " +
                                    "connected",
                        )
                        connectedProtocol = protocol
                        connectedAttemptKey = attemptKey
                        break
                    }
                    // NATIVE_BUSY is an application-wide admission refusal: the selected
                    // endpoint was not contacted by this attempt. Repeated refusals do not
                    // improve attribution because the occupied slot may belong to any earlier
                    // server or an unresolved operation. Never turn this local condition into
                    // a server wedge; only a timed-out attempt that actually entered the
                    // connection path may contribute to the wedge ledger.
                    //
                    // The release of the process-wide slot is directly observable, so wait
                    // for the real event instead of paying a fixed number of blind retries
                    // and then abandoning the run.
                    //
                    // The old code spent two fixed 2 s retries and then returned from
                    // runAutoMode() with ERROR_NATIVE_UNRESOLVED. On the 2026-10-17 device
                    // run that killed the whole Auto Mode cycle while the native operation
                    // was in fact finishing normally 27 ms later (native exit 18,915 ms at
                    // 16:18:43.191, give-up at 16:18:43.218) and the slot was released
                    // 313 ms after the run had already been abandoned. Rotation (next
                    // protocol, then next server) is the documented recovery and must not
                    // be pre-empted by a wait that can be observed directly.
                    //
                    // Safety: no new native attempt is started during the wait, so the
                    // fail-closed admission policy is not circumvented — we simply wait for
                    // it. The refusal is detected BEFORE
                    // NativeLifetimeRegistry.tryAcquire() allocates an attempt ID, so this
                    // path still consumes no new ID.
                    // v1.0.33 (AUTOCONNECT-FIX-3): timing and the diagnostic line are
                    // additions only; the wait condition and every branch below are
                    // unchanged. The device run of v1.0.32 terminated the whole run from
                    // THIS site three times and never reached the post-attempt site that
                    // carried the diagnostic, so the one log line the v1.0.32 phase needed
                    // was never emitted (DEVICE_VERIFY_AUTOCONNECT_FIX_2_REPORT.md §7).
                    val slotWaitStartedAt = System.currentTimeMillis()
                    // v1.0.36 (AUTOCONNECT-FIX-6, Fix-2): cap the slot wait to the
                    // per-attempt budget T.
                    //
                    // The uncapped 30 s figure pushed one (server, protocol) pair to
                    // 5 s attempt + 30 s wait + 5 s retry = 7×T with T=5 s, so a single
                    // refused endpoint could consume a seventh of a minute before the
                    // rotation even started. Capping to min(nativeSlotAwaitMs, T) bounds the
                    // wait to the same budget the attempt itself already had: at most
                    // 1×T wait, hence at most 3×T for the whole pair (attempt + wait +
                    // retry) instead of 7×T.
                    //
                    // The retry mechanism is deliberately KEPT (Option A). The v1.0.35
                    // `lastTeardownWasResolved` gate below still skips it when the previous
                    // teardown was unresolved, which is the common device case, so most
                    // pairs stay at 2×T — and a pair whose own tunnel came up never reaches
                    // this line at all (Fix-1 above), i.e. 1×T.
                    //
                    // The healthy path is unchanged: awaitNativeSlotRelease returns as soon
                    // as the slot is free, so a normal rotation pays nothing for the cap.
                    // Only an actually-held slot hits the budget, and the cap makes the
                    // "stuck" verdict arrive sooner rather than later.
                    // Cleanup has its own bounded budget. The dial deadline may already
                    // be exhausted; reusing its remaining time can collapse this wait to
                    // zero and falsely rotate into a globally occupied native engine.
                    val slotWaitBudget = nativeSlotAwaitMs()
                    val released = adapter.awaitNativeSlotRelease(slotWaitBudget)
                    ensureRunEpochCurrentOrCancel(runEpoch)
                    if (!released) {
                        // v1.0.37 (AUTOCONNECT-FIX-7, Fix-2): a slot-wait timeout no longer
                        // terminals the run.
                        //
                        // Operator contract (§6.8.4 lead): "AutoConnect never stops for
                        // NATIVE_BUSY." The v1.0.36 device run proved why that matters —
                        // twice the run died on the FIRST server with
                        // `ERROR_NATIVE_UNRESOLVED`, 431 ms after a native attempt had just
                        // started and 7.7 s before the stack produced its own verdict
                        // (DEVICE_VERIFY_AUTOCONNECT_FIX_6_REPORT.md §7.1). The endpoint was
                        // never given the chance the native layer was still working towards.
                        //
                        // No wedge is recorded here. NATIVE_BUSY means the start was
                        // refused because an earlier operation owns the process-wide slot.
                        // The selected endpoint was not contacted, so repeated refusals remain
                        // local admission failures. Only a timed-out attempt that entered the
                        // connection path can add a server wedge.
                        val waitedMs = System.currentTimeMillis() - slotWaitStartedAt
                        adapter.log(
                            "[AUTO] Slot-wait expired on ${protocol.id}; moving on " +
                                    "(no terminal, per §6.8.4)",
                        )
                        adapter.log(
                            "[AUTO] Native slot not released within " +
                                    "${slotWaitBudget}ms " +
                                    "(${NativeLifetimeRegistry.process.describe()}); moving on",
                        )
                        // v1.0.33 diagnostics: same body as the post-attempt site, so the
                        // two sites are comparable line for line. `outcome` is not in scope
                        // in this branch — it can only ever be NATIVE_BUSY here.
                        adapter.log(
                            "[AUTO] SLOT_UNRELEASED_DIAG waited=${waitedMs}ms " +
                                    "budget=${slotWaitBudget}ms " +
                                    "outcome=${AttemptOutcome.NATIVE_BUSY.name} " +
                                    "protocol=${protocol.id} " +
                                    "server=${server.hostname ?: server.ip} " +
                                    "tracker=${adapter.tunnelTrackerStatus()} " +
                                    "ownTunnel=${adapter.isOwnTunnelEstablished()} " +
                                    "registry=${NativeLifetimeRegistry.process.describe()}",
                        )
                        // Ask the still-held operation to stop before the next protocol is
                        // dialled; nothing of ours is connecting in this branch, so this is
                        // a request to the previous operation, not a teardown of a tunnel.
                        adapter.disconnect()
                        ensureRunEpochCurrentOrCancel(runEpoch)
                        // The native engine is still owned by an unresolved operation.
                        // This is a local engine failure, not evidence against this server;
                        // do not rotate and do not release the registry lease by force.
                        adapter.log(
                            "[AUTO] Stopping rotation: native engine remains unresolved; " +
                                    "no endpoint verdict was recorded",
                        )
                        setStateForRunOrCancel(
                            runEpoch,
                            AutoModeState.Error(ERROR_NATIVE_UNRESOLVED),
                        )
                        clearRunJobIfOwned(thisRunJob)
                        return
                    }
                    // v1.0.35 (AUTOCONNECT-FIX-5): skip the retry when the teardown that
                    // preceded this refusal was unresolved.
                    //
                    // Device evidence (DEVICE_VERIFY_AUTOCONNECT_FIX_4_REPORT.md §15): across
                    // one session the controller performed 12 post-slot-release retries —
                    // 10 ended instantly with NATIVE_ERROR (0.1 s), 2 with NATIVE_BUSY
                    // (~5 s), and ZERO reached TUNNEL_UP. In 11 of the 12 the preceding
                    // teardown was NATIVE_UNRESOLVED, which is precisely the state in which
                    // the registry retains ownership and refuses every later start
                    // (see TeardownCompletion.Outcome.NATIVE_UNRESOLVED). The retry could
                    // not have been admitted, yet it cost the retry's own disconnect plus
                    // the slot wait that follows it (~6 s per failed protocol).
                    //
                    // Skipping it advances straight to the next protocol with the slot
                    // already confirmed free (`released` is true here), so the next attempt
                    // is a real one rather than a re-dial of a protocol that just failed.
                    // The wedge ledger is unaffected: the NATIVE_BUSY accounting above has
                    // already run for this refusal.
                    //
                    // `continue` targets the `for (protocol in protocolOrder)` loop this branch
                    // sits inside, so the shared post-attempt cleanup is skipped too. That
                    // is safe in this specific state: NATIVE_BUSY means the registry refused
                    // the start before any native attempt was admitted, so there is no
                    // tunnel of ours for the own-tunnel re-check below to adopt.
                    if (!adapter.lastTeardownWasResolved()) {
                        adapter.log(
                            "[AUTO] Skipping retry on ${protocol.id}: previous teardown " +
                                    "was unresolved",
                        )
                        continue
                    }
                    adapter.log(
                        "[AUTO] Native slot released; retrying ${protocol.id} on " +
                                "${server.hostname ?: server.ip}",
                    )
                    // Slot release can take seconds. Connectivity may disappear
                    // while waiting, so do not issue the recovery dial until the
                    // physical-network guard has been re-evaluated.
                    if (!isNetworkAvailable()) {
                        stopForNetworkLoss("before native-slot recovery dial", runEpoch)
                        return
                    }
                    val retryAttemptKey = nextAttemptKey()
                    ownershipAttemptKey = retryAttemptKey
                    adapter.armTunnelWatch(retryAttemptKey, protocol)
                    val retryConnectCompleted: Boolean
                    try {
                        retryConnectCompleted = withTimeoutOrNull(remainingProtocolBudgetMs()) {
                            adapter.connect(server, protocol, retryAttemptKey)
                            true
                        } ?: false
                    } catch (e: VpnPermissionMissingException) {
                        adapter.log("[AUTO] VPN permission missing; stopping Auto Mode")
                        ensureRunEpochCurrentOrCancel(runEpoch)
                        adapter.disconnect()
                        ensureRunEpochCurrentOrCancel(runEpoch)
                        setStateForRunOrCancel(runEpoch, AutoModeState.Error(ERROR_VPN_PERMISSION))
                        clearRunJobIfOwned(thisRunJob)
                        return
                    } catch (e: CancellationException) {
                        // v1.0.52 (§1.6.44) TASK B.3(b): same rule as the first
                        // dial — cancellation is not a protocol failure.
                        throw e
                    } catch (e: Exception) {
                        adapter.log("[AUTO] Connect threw ${e.javaClass.simpleName}: ${e.message}")
                        // v1.0.52 TASK B.3(b): teardown under NonCancellable, or a
                        // cancelled context would skip it.
                        withContext(NonCancellable) { adapter.disconnect() }
                        ensureRunEpochCurrentOrCancel(runEpoch)
                        // v1.0.31 (D-2): same transition as the first dial above
                        // — the exception belongs to this (server, protocol)
                        // pair, so the next protocol on this server still gets
                        // its turn rather than being skipped.
                        continue
                    }
                    // The native-slot retry shares the remaining deadline of
                    // this protocol; it never receives a fresh timeout window.
                    val retryBudgetMs = remainingProtocolBudgetMs()
                    ensureRunEpochCurrentOrCancel(runEpoch)
                    val retryOutcome = if (retryConnectCompleted && retryBudgetMs > 0L) {
                        adapter.awaitArmedOutcome(retryAttemptKey, protocol, retryBudgetMs).also {
                            ensureRunEpochCurrentOrCancel(runEpoch)
                        }
                    } else {
                        AttemptOutcome.TIMED_OUT
                    }
                    if (!currentCoroutineContext().isActive) return
                    if (!isNetworkAvailable()) {
                        stopForNetworkLoss("during native-slot recovery attempt", runEpoch)
                        return
                    }
                    if (retryOutcome == AttemptOutcome.TUNNEL_UP) {
                        connectedProtocol = protocol
                        connectedAttemptKey = retryAttemptKey
                        break
                    }
                    // The slot was free and the attempt still did not come up. That IS a
                    // genuine failure of this protocol, so fall through to the normal
                    // failure path and let the rotation continue.
                    adapter.log(
                        "[AUTO] Attempt after the slot was released did not come up " +
                                "(${retryOutcome.name}); moving on",
                    )
                }

                // Stage 2F-F.28 Fix C + H: before declaring failure, check
                // whether this application's OWN VPN is in fact established.
                //
                // awaitTunnel is a notification wait, not proof the tunnel is
                // down: it can expire after Builder.establish() already
                // succeeded if the CONNECTED notification was late or lost.
                // Treating that as "Protocol failed" is what previously caused
                // Auto Connect to report failure and move on while a real,
                // traffic-carrying VPN was live.
                //
                // Ownership is verified by the adapter, so a third-party VPN is
                // never adopted as this app's success.
                // v1.0.32 (AUTOCONNECT-FIX-2, INSTRUMENTATION ONLY — no behaviour
                // change): the ownership re-check stays exactly where it was. What is
                // new is a log line for the case where ownership answers `false` even
                // though the tracker says a tunnel is CONNECTED — the contradiction
                // suspected in the device run of 2026-10-18, where `DHCP success` was
                // reported and yet the attempt was classified as failed
                // (DEVICE_VERIFY_AUTOCONNECT_FIX_REPORT.md §7). Root cause STILL
                // UNKNOWN; these lines exist so the next device run can place it.
                val ownTunnelUp = adapter.isOwnTunnelEstablishedForAttempt(ownershipAttemptKey, protocol)
                if (ownTunnelUp) {
                    adapter.log("[AUTO] Exact attempt tunnel is established (notification missed); treating attempt as connected")
                    connectedProtocol = protocol
                    connectedAttemptKey = ownershipAttemptKey
                    break
                }
                if (adapter.tunnelTrackerStatus() == "CONNECTED") {
                    adapter.log(
                        "[AUTO] isOwnTunnelEstablished returned false despite native " +
                                "state CONNECTED (server=${server.hostname ?: server.ip}, " +
                                "protocol=${protocol.id}, outcome=${outcome.name}); " +
                                "investigation instrumentation, see v1.0.32",
                    )
                }

                // A dial timeout is only attributable to the endpoint after the native
                // operation has exited and released its process-wide slot. Defer wedge
                // and history accounting until cleanup is proven.
                if (outcome == AttemptOutcome.TIMED_OUT) {
                    adapter.log(
                        "[AUTO] TIMED_OUT after ${protocolTimeoutMs}ms on " +
                                "${server.hostname ?: server.ip}; waiting for native cleanup " +
                                "before assigning any endpoint verdict",
                    )
                }

                if (outcome == AttemptOutcome.LOCAL_ERROR ||
                    outcome == AttemptOutcome.UNATTRIBUTED_ERROR
                ) {
                    val detail = if (outcome == AttemptOutcome.LOCAL_ERROR) {
                        "local client/runtime failure"
                    } else {
                        "SSTP terminal error without endpoint attribution"
                    }
                    adapter.log(
                        "[AUTO] ${outcome.name} on ${protocol.id}: $detail; " +
                                "recording neutral history and moving to the next candidate",
                    )
                    recordHistory(
                        server = server,
                        protocol = protocol,
                        eventType = HistoryEventType.PROTOCOL_ATTEMPT,
                        outcome = HistoryOutcome.NEUTRAL,
                        reason = HistoryFailureReason.UNKNOWN,
                        networkType = attemptNetwork,
                        wifiSsid = attemptWifiSsid,
                        token = attemptToken,
                        startedAt = attemptStartedAt,
                    )
                    ensureRunEpochCurrentOrCancel(runEpoch)
                }

                // AUTOCONNECT-AUDIT D-4 + D-6: the stack delivered a terminal failure
                // before the budget expired, so this endpoint is not usable over this
                // protocol (a refused port, a rejected handshake, or an answer to the
                // VPNCONNECT watermark that is not a SoftEther Hello). Logged as its own
                // cause because it is a verdict, not a slow connect, and it must not be
                // mistaken for either a timeout or a wedge.
                if (outcome == AttemptOutcome.NATIVE_ERROR) {
                    adapter.log(
                        "[AUTO] NATIVE_ERROR on ${server.hostname ?: server.ip}/" +
                                "${protocol.id}; the stack rejected this endpoint, " +
                                "moving to the next protocol",
                    )
                    // F.29 §8.2: the ONE outcome that is defensible evidence about
                    // this endpoint over this protocol — a refused port, a rejected
                    // handshake, an answer that is not a SoftEther Hello, or an auth
                    // rejection. It is recorded per protocol, and it arms
                    // `sawEndpointRejection` so abandoning the server afterwards can
                    // be counted as a server failure. It does not condemn the server
                    // on its own: another protocol may still work.
                    sawEndpointRejection = true
                    recordHistory(
                        server = server,
                        protocol = protocol,
                        eventType = HistoryEventType.PROTOCOL_ATTEMPT,
                        outcome = HistoryOutcome.FAILURE,
                        reason = HistoryFailureReason.SERVER_REJECTED,
                        networkType = attemptNetwork,
                        wifiSsid = attemptWifiSsid,
                        token = attemptToken,
                        startedAt = attemptStartedAt,
                    )
                    ensureRunEpochCurrentOrCancel(runEpoch)
                }

                adapter.log("[AUTO] Protocol failed: ${protocol.id}")
                adapter.disconnect() // cleanup before the next protocol attempt
                ensureRunEpochCurrentOrCancel(runEpoch)

                // AUTOCONNECT-AUDIT D-3: a failed attempt may have left the previous
                // native operation running, and nothing above waits for it to end. The
                // next protocol would then be refused (NATIVE_BUSY) before it ever reached
                // the server — which is exactly the cascade that made a healthy list look
                // exhausted.
                //
                // The teardown above asked the operation to stop; this waits for the
                // process-wide slot to actually be free. It returns immediately when the
                // slot is already free, so the healthy path pays nothing. An operation
                // that never releases is the one genuine terminal.
                //
                // v1.0.32 (AUTOCONNECT-FIX-2, INSTRUMENTATION ONLY): the loop's
                // control flow here is unchanged. `waitedMs` and the extra diagnostic
                // line exist because the device run of 2026-10-18 left this branch as
                // the whole-run terminal without any record of what the app believed
                // about the tunnel it had just given up on. Root cause STILL UNKNOWN.
                val slotWaitStartedAt = System.currentTimeMillis()
                // v1.0.36 (AUTOCONNECT-FIX-6, Fix-3): same cap as Fix-2, applied to the
                // post-attempt branch. The contract is per (server, protocol) time of at
                // most 2×T here — the attempt plus a wait that cannot outlast it — instead
                // of the 6×T the uncapped 30 s figure allowed with T=5 s.
                //
                // NATIVE_ERROR short-circuits the wait entirely (no slot was ever
                // acquired), so the cap only affects the outcomes that really hold the slot.
                // Cleanup has a separate bounded deadline; the per-protocol dial budget
                // has already been consumed and must not reduce this wait to zero.
                val postWaitBudget = nativeSlotAwaitMs()
                val slotReleased =
                    outcome == AttemptOutcome.NATIVE_ERROR ||
                            outcome == AttemptOutcome.LOCAL_ERROR ||
                            outcome == AttemptOutcome.UNATTRIBUTED_ERROR ||
                            adapter.awaitNativeSlotRelease(postWaitBudget).also {
                                ensureRunEpochCurrentOrCancel(runEpoch)
                            }
                if (!slotReleased) {
                    // v1.0.37 (AUTOCONNECT-FIX-7, Fix-2): the post-attempt slot-wait
                    // timeout no longer terminals the run either. This was the last of the
                    // two sites that could end a whole run on a NATIVE_BUSY-shaped event;
                    // §6.8.4 now holds at both of them.
                    //
                    // The same reasoning as the NATIVE_BUSY branch applies: an operation
                    // that outlives 1×T of extra waiting is a reason to move to the next
                    // (server, protocol) pair, not a reason to abandon the remaining list.
                    // A server that really is unreachable accumulates strikes through
                    // TIMED_OUT and is excluded by the wedge ledger after
                    // EXCLUSION_THRESHOLD consecutive failures; the only terminal that
                    // survives is ERROR_NO_SERVER once every candidate has been tried.
                    val waitedMs = System.currentTimeMillis() - slotWaitStartedAt
                    adapter.log(
                        "[AUTO] Slot-wait expired on ${protocol.id}; moving on " +
                                "(no terminal, per §6.8.4)",
                    )
                    adapter.log(
                        "[AUTO] Native slot not released within ${postWaitBudget}ms " +
                                "after ${outcome.name} on ${protocol.id} " +
                                "(${NativeLifetimeRegistry.process.describe()}); moving on",
                    )
                    // v1.0.32 diagnostics: everything needed to place the race is on
                    // one line, so a single device log is enough to decide whether the
                    // tunnel was in fact up (ownership) while the slot stayed held.
                    adapter.log(
                        "[AUTO] SLOT_UNRELEASED_DIAG waited=${waitedMs}ms " +
                                "budget=${postWaitBudget}ms outcome=${outcome.name} " +
                                "protocol=${protocol.id} " +
                                "server=${server.hostname ?: server.ip} " +
                                "tracker=${adapter.tunnelTrackerStatus()} " +
                                "ownTunnel=${adapter.isOwnTunnelEstablished()} " +
                                "registry=${NativeLifetimeRegistry.process.describe()}",
                    )
                    // The plain `disconnect()` above ran BEFORE this wait; this second
                    // request is addressed to the operation that outlived it. No recovery
                    // teardown and no ERROR_NATIVE_UNRESOLVED: the run continues, and
                    // `giveUpWithUnresolvedNativeOperation()` is now unreferenced (kept
                    // for the contract note in its KDoc, not called).
                    adapter.disconnect()
                    ensureRunEpochCurrentOrCancel(runEpoch)
                    adapter.log(
                        "[AUTO] Stopping rotation: native cleanup is unconfirmed; " +
                                "server ${server.hostname ?: server.ip} remains unclassified",
                    )
                    setStateForRunOrCancel(
                        runEpoch,
                        AutoModeState.Error(ERROR_NATIVE_UNRESOLVED),
                    )
                    clearRunJobIfOwned(thisRunJob)
                    return
                }

                // A timed-out endpoint is counted only after its native operation has
                // exited. An unresolved local engine must never poison server ranking.
                if (outcome == AttemptOutcome.TIMED_OUT) {
                    if (!wedgedThisServer) {
                        withCurrentRun(runEpoch) {
                            recordWedge(server, key)
                            wedgedThisServer = true
                        }
                    }
                    recordHistory(
                        server = server,
                        protocol = protocol,
                        eventType = HistoryEventType.PROTOCOL_ATTEMPT,
                        outcome = HistoryOutcome.NEUTRAL,
                        reason = HistoryFailureReason.TIMEOUT_UNATTRIBUTED,
                        networkType = attemptNetwork,
                        wifiSsid = attemptWifiSsid,
                        token = attemptToken,
                        startedAt = attemptStartedAt,
                    )
                    ensureRunEpochCurrentOrCancel(runEpoch)
                }
            }

            if (connectedProtocol != null) {
                publishConnected(
                    server = server,
                    protocol = connectedProtocol,
                    servers = servers,
                    wedgeKey = key,
                    attemptProtocol = lastAttemptProtocol,
                    attemptToken = lastAttemptToken,
                    attemptNetwork = lastAttemptNetwork,
                    attemptStartedAt = lastAttemptStartedAt,
                    attemptKey = requireNotNull(connectedAttemptKey) { "Connected tunnel missing attempt identity" },
                    expectedRunEpoch = runEpoch,
                )
                return
            }

            adapter.log("[AUTO] Connection failed: ${server.hostname ?: server.ip}")
            // F.29 §8.2: this server produced no verified tunnel across every
            // supported protocol. FAILURE only when at least one protocol was
            // rejected by the server itself; otherwise the abandonment is
            // inconclusive (NEUTRAL) and must not look like a server fault.
            // A user skip is never a server abandonment — the ATTEMPT_CANCELLED
            // records above already carry it.
            if (!skippedByUser) {
                recordHistory(
                    server = server,
                    protocol = null,
                    eventType = HistoryEventType.SERVER_ABANDONED,
                    outcome = if (sawEndpointRejection) HistoryOutcome.FAILURE else HistoryOutcome.NEUTRAL,
                    reason = if (sawEndpointRejection) HistoryFailureReason.SERVER_REJECTED else HistoryFailureReason.NO_VERDICT,
                    networkType = lastAttemptNetwork,
                    wifiSsid = lastAttemptWifiSsid,
                    token = null,
                    startedAt = null,
                )
                ensureRunEpochCurrentOrCancel(runEpoch)
            }
        }

        adapter.log("[AUTO] All compatible servers failed")
        // BLOCK v1.0.86 — a RECONNECT run must not become a dead end.
        //
        // The reported symptom was "it connects and disconnects for a while and
        // then just stops". The path is: a live tunnel is lost, recovery
        // re-runs over the session tail, that run finds nothing left to dial,
        // and this terminal ends Auto Mode until somebody presses the button.
        //
        // A run that Auto Mode started by itself therefore starts a NEW CYCLE
        // instead, paced by the same recovery policy as an unexpected
        // disconnect (exponential backoff with jitter, 60 s pause after a run
        // of failures). A run the USER started still ends here: "I tried
        // everything and it failed" is a real answer to an explicit press, and
        // the operator can press again. A user Stop never reaches this line at
        // all, because stop() cancels the run.
        withCurrentRun(runEpoch) { resumeFromServerKey = null }
        if (runOriginForThisRun == ConnectionOrigin.AUTO_RECONNECT && autoReconnectEnabled()) {
            scheduleFreshCycle("Every compatible server failed", runEpoch)
        } else {
            setStateForRunOrCancel(runEpoch, AutoModeState.Error(ERROR_NO_SERVER))
        }
        clearRunJobIfOwned(thisRunJob)
    }

    @androidx.annotation.VisibleForTesting
    internal fun scheduleFreshCycleForTests(expectedEpoch: Int) {
        synchronized(transitionLock) {
            if (isRunEpochCurrentLocked(expectedEpoch)) {
                runOrigin = ConnectionOrigin.AUTO_RECONNECT
            }
        }
        scheduleFreshCycle("test fresh cycle", expectedEpoch)
    }

    @androidx.annotation.VisibleForTesting
    internal fun recoveryJobForTests(): Job? =
        synchronized(transitionLock) { recoveryJob }

    /**
     * BLOCK v1.0.86 — restart Auto Mode over a **new cycle** instead of ending.
     *
     * Used when a run exhausts the list without establishing a tunnel. The
     * session's tried-set is cleared so the next cycle starts from the top of
     * the ordering again, which is what "keep me connected" means for a list of
     * volunteer servers that changes quality minute to minute.
     *
     * Paced by [recoveryPolicy], owned by [recoveryJob] (so [stop] and
     * [disconnectNow] cancel it), and re-validated after the delay exactly like
     * [onUnexpectedDisconnect].
     */
    private fun scheduleFreshCycle(reason: String, expectedEpoch: Int) {
        // Match network-retry ownership: reject stale schedulers before they can
        // cancel a recovery Job belonging to a newer session.
        val cycleJob = synchronized(transitionLock) {
            val epoch = expectedEpoch
            if (
                sessionEpoch.get() != epoch ||
                runOrigin != ConnectionOrigin.AUTO_RECONNECT
            ) {
                adapter.log("[AUTO] Fresh-cycle scheduling rejected: session is no longer eligible")
                return
            }
            recoveryJob?.cancel()
            scope.launch(start = CoroutineStart.LAZY) {
                // The first state/policy mutation is also epoch-guarded under the
                // transition lock. Stop may have won after publication but before
                // this lazy coroutine was started.
                val plan = synchronized(transitionLock) {
                    if (sessionEpoch.get() != epoch) {
                        adapter.log("[AUTO] Fresh-cycle restart cancelled by session transition")
                        return@launch
                    }
                    recoveryPolicy.recordFailure().also {
                        setState(AutoModeState.Disconnected)
                    }
                }
                adapter.log(
                    "[AUTO] $reason; starting a fresh cycle in ${plan.delayMs}ms " +
                        "(attempt ${plan.consecutiveFailures}/$RECONNECT_MAX_ATTEMPTS" +
                        (if (plan.paused) ", paused" else "") + ")",
                )
                delay(plan.delayMs)

                if (epoch != sessionEpoch.get()) {
                    adapter.log("[AUTO] Fresh-cycle restart cancelled by user")
                    return@launch
                }
                if (isRunning) {
                    adapter.log("[AUTO] A run started during the fresh-cycle delay; not stacking one")
                    return@launch
                }
                if (!autoReconnectEnabled() || !isNetworkAvailable()) {
                    adapter.log("[AUTO] Fresh cycle deferred: auto-reconnect disabled or no network")
                    scheduleNetworkRetry(epoch)
                    return@launch
                }
                val admitted = startRecoveryIfCurrent(epoch) {
                    // A new cycle: nothing is "already tried" any more.
                    sessionTriedKeys.clear()
                    resumeFromServerKey = null
                    overrideServers = null
                    pendingReconnectServer = null
                    pendingReconnectProtocol = null
                    pendingReconnectAvoidServerKey = null
                    runOrigin = ConnectionOrigin.AUTO_RECONNECT
                }
                if (!admitted) {
                    when {
                        epoch != sessionEpoch.get() -> adapter.log("[AUTO] Fresh-cycle admission rejected: session ended")
                        !autoReconnectEnabled() -> adapter.log("[AUTO] Fresh-cycle admission rejected: Auto-Reconnect disabled")
                        !isNetworkAvailable() -> {
                            adapter.log("[AUTO] Fresh-cycle admission deferred: network unavailable")
                            scheduleNetworkRetry(epoch)
                        }
                        else -> adapter.log("[AUTO] Fresh-cycle admission rejected: another run owns the transition")
                    }
                }
            }.also { recoveryJob = it }
        }
        // Publish the handle before execution. If Stop wins now, it cancels this
        // lazy Job and start() cannot resurrect the ended session.
        cycleJob.start()
    }

    /**
     * F.29: the token that makes a success record idempotent.
     *
     * `run|ip|hostname|protocol` — unique per attempt because one run visits each
     * `(server, protocol)` pair at most once (`attempted` guarantees it) and
     * [runSequence] guarantees two runs never share a token. It is a
     * **correlation** string for duplicate suppression, not a connection-attempt
     * model: nothing reads it back, and no behaviour depends on its shape.
     */
    private fun historyToken(
        run: Long,
        server: AutoModeCandidate,
        protocol: AutoModeProtocol?,
    ): String = "$run|${serverKey(server.ip, server.hostname)}|${protocol?.id ?: "-"}"

    /** The physical network type, or `UNKNOWN`. Never throws, never blocks. */
    private fun safeNetworkType(): NetworkType = try {
        networkTypeProvider()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NetworkType.UNKNOWN
    }

    /**
     * The summaries for this run, or an empty map.
     *
     * F.29 §10.4: history is **advisory**. A database that will not answer costs
     * the user a better ordering, never a connection — so a read failure logs and
     * returns nothing rather than failing the run.
     *
     * v1.0.61 (§1.6.59): the read is **bounded** as well as guarded. The bound lives
     * here rather than inside the production provider because this is the single
     * choke point every provider passes through — production, test fake, or a future
     * one — so "history can never delay a run" is a property of the class and not of
     * one wiring. The blocking Room query itself is not interruptible; the coroutine
     * stops waiting at the suspension boundary, so the run continues on time even if
     * the underlying call returns later.
     */
    private suspend fun loadThroughputHistory(network: NetworkType): Map<String, ThroughputRankingSample> = try {
        val samples = withTimeoutOrNull(1_500L) { throughputHistoryProvider(network) }
            ?: run {
                adapter.log("[THROUGHPUT] read timed out; using advertised server speeds")
                emptyMap()
            }
        adapter.log("[THROUGHPUT] loaded ${samples.size} measured server/protocol rates for ${network.name}")
        samples
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        adapter.log(
            "[THROUGHPUT] read failed: ${e.javaClass.simpleName}: ${e.message}; " +
                "using advertised server speeds",
        )
        emptyMap()
    }

    private suspend fun loadWifiSsidHistory(ssid: String?): Map<String, ServerWifiSsidHistoryView> {
        val exactSsid = ssid?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyMap()
        return try {
            withTimeoutOrNull(HISTORY_READ_TIMEOUT_MS) { wifiSsidHistoryProvider(exactSsid) }
                ?: run {
                    adapter.log("[HISTORY] exact Wi-Fi history read timed out; using general Wi-Fi history")
                    emptyMap()
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            adapter.log("[HISTORY] exact Wi-Fi history read failed: ${e.javaClass.simpleName}; using general Wi-Fi history")
            emptyMap()
        }
    }

    private suspend fun loadHistory(): Map<String, ServerHistoryView> = try {
        withTimeoutOrNull(HISTORY_READ_TIMEOUT_MS) { historyProvider() }
            ?: run {
                adapter.log(
                    "[HISTORY] read timed out after $HISTORY_READ_TIMEOUT_MS ms; " +
                        "using the quality order",
                )
                emptyMap()
            }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        adapter.log(
            "[HISTORY] read failed: ${e.javaClass.simpleName}: ${e.message}; " +
                "using the quality order",
        )
        emptyMap()
    }

    /**
     * Persists one terminal outcome, **awaited** at a defined point.
     *
     * Three guarantees, in order of importance:
     *
     *  1. it cannot change the connection result — every failure is caught, logged
     *     and dropped (F.29 §9/§17). A statistics write must never turn a live
     *     tunnel into an error, never increment a server failure, never disconnect;
     *  2. it cannot hang the run — [HISTORY_WRITE_TIMEOUT_MS] bounds a database
     *     that is locked by a concurrent refresh, and the timeout is a *safety*
     *     bound, not a quality threshold;
     *  3. it is not fire-and-forget, except where the caller has no coroutine to
     *     wait in (see [recordLoss]).
     */
    /**
     * BLOCK v1.0.69 PART 1A — record ONE quality rejection for [server] when the
     * user abandons a just-established tunnel.
     *
     * Semantics (grounded in the real lifecycle): a quality rejection is the user
     * leaving a **Connected** server within [QualityRejectWindow.QUALITY_REJECT_WINDOW_MS]
     * of the connection, via Try Next or disconnect. It is NOT a network failure
     * and does NOT touch any failure/timeout/consecutive counter — only
     * `qualityRejectionCount` (HistoryCounters.QUALITY_REJECTED).
     *
     * Dedup key = the server identity (`hostName`): Try Next and disconnect for the
     * same server within the window produce at most one record; a different server
     * is never suppressed.
     *
     * The Connecting case is deliberately NOT recorded: the controller exposes no
     * attempt-server identity field (only `currentServerIndex`), so it cannot be
     * attributed safely without an architectural change. Reported as a limitation.
     */
    private fun recordQualityRejectIfEligible(server: AutoModeCandidate?) {
        if (server == null) return
        val host = server.hostname?.trim().orEmpty()
        if (host.isEmpty()) return
        val connectedAtMs = connectedAt
        if (connectedAtMs <= 0L) return
        val now = System.currentTimeMillis()
        if (now - connectedAtMs > vn.unlimit.vpngate.history.QualityRejectWindow.QUALITY_REJECT_WINDOW_MS) return
        if (!qualityRejectWindow.shouldRecord(host)) return
        val protocol = connectedProtocolForHistory
        val networkSnapshot = connectedNetworkSnapshot
        scope.launch {
            recordHistory(
                server = server,
                protocol = protocol,
                eventType = HistoryEventType.QUALITY_REJECTED,
                outcome = HistoryOutcome.NEUTRAL,
                reason = null,
                networkType = networkSnapshot?.networkType ?: NetworkType.UNKNOWN,
                wifiSsid = networkSnapshot?.wifiSsid,
                token = null,
                startedAt = connectedAtMs.takeIf { it > 0L },
            )
        }
    }

    private suspend fun recordHistory(
        server: AutoModeCandidate,
        protocol: AutoModeProtocol?,
        eventType: HistoryEventType,
        outcome: HistoryOutcome,
        reason: String?,
        networkType: NetworkType,
        token: String?,
        startedAt: Long?,
        wifiSsid: String? = null,
        maxAttempts: Int = 1,
    ): Boolean {
        val sink = historySink ?: return false
        val now = System.currentTimeMillis()
        val record = HistoryRecord(
            hostName = server.hostname?.trim().orEmpty(),
            ip = server.ip,
            eventType = eventType,
            outcome = outcome,
            networkType = networkType,
            protocol = protocol?.id,
            token = token,
            durationMs = startedAt?.let { (now - it).coerceAtLeast(0L) },
            failureReason = reason,
            at = now,
            wifiSsid = wifiSsid?.trim()?.takeIf { networkType == NetworkType.WIFI && it.isNotEmpty() },
        )
        val attempts = maxAttempts.coerceAtLeast(1)
        var attempt = 0
        while (attempt < attempts) {
            attempt++
            val ok = try {
                withTimeoutOrNull(HISTORY_WRITE_TIMEOUT_MS) {
                    sink.record(record)
                    true
                } ?: false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                adapter.log(
                    "[HISTORY] write failed for ${eventType.name} " +
                        "(attempt $attempt/$attempts): ${e.javaClass.simpleName}: ${e.message}",
                )
                false
            }
            if (ok) return true
            if (attempt < attempts) {
                // OD-9: bounded linear backoff. This runs inside the caller's
                // NonCancellable block; stop() never awaits it, so teardown is
                // not delayed by the backoff.
                delay(HISTORY_RETRY_BACKOFF_MS * attempt)
            }
        }
        adapter.log("[HISTORY] final write failed for ${eventType.name} after $attempt attempt(s)")
        return false
    }

    /**
     * F.29 §8.5: records a post-connect loss.
     *
     * This is the one write that is **not** awaited, and the reason is structural
     * rather than a shortcut: [reportArmedTunnelLoss] is reached from
     * `TunnelStateWatcher.onTunnelLost`, an OS callback with no coroutine to
     * suspend in. It is dispatched onto [scope] so it still leaves the callback
     * thread, and it cannot affect anything — the tunnel is already gone.
     */
    private fun recordLoss(
        dropped: AutoModeCandidate?,
        reason: String,
        protocol: AutoModeProtocol?,
        networkSnapshot: TrafficNetworkSnapshot?,
    ) {
        if (historySink == null || dropped == null) return
        scope.launch {
            recordHistory(
                server = dropped,
                protocol = protocol,
                eventType = HistoryEventType.CONNECTION_LOST,
                outcome = HistoryOutcome.NEUTRAL,
                reason = reason,
                networkType = networkSnapshot?.networkType ?: NetworkType.UNKNOWN,
                wifiSsid = networkSnapshot?.wifiSsid,
                token = null,
                startedAt = null,
            )
        }
    }

    /** Store the not-yet-attempted tail so user skip continues from the next server. */
    private fun rememberRemaining(servers: List<AutoModeCandidate>, current: AutoModeCandidate) {
        // v1.0.52 (§1.6.44) TASK B.3(c): use the SAME identity the continuation
        // and the wedge ledger use. The previous comparison was
        // `it.ip == current.ip && it.hostname == current.hostname`, which
        // disagrees with [serverKey] whenever a hostname is null in one source
        // and "" in the other (`null != ""`), so the cursor could silently land
        // on the wrong entry — or on none, making the skip fall back to the
        // whole list and re-try servers already attempted.
        val key = serverKey(current)
        val idx = servers.indexOfFirst { serverKey(it) == key }
        remainingCandidates = if (idx in 0 until servers.lastIndex) {
            servers.subList(idx + 1, servers.size)
        } else {
            emptyList()
        }
    }

    /**
     * v1.0.42 (§1.6.35 / F1): the live per-attempt timeout.
     *
     * Read at attempt time, never cached, so a Settings change applies to the
     * next attempt.
     *
     * The guard is `coerceAtLeast(1L)` — positivity only, deliberately **not** a
     * second floor. Production's provider is
     * `du.getAutoModeTimeoutSeconds().toLong() * 1000`, and that getter already
     * clamps to 5..30 s at the source (`DataUtil.getAutoModeTimeoutSeconds()`), so a corrupt
     * preference cannot reach this class. A hard floor here would therefore be
     * invisible in production while silently overriding every test double that
     * asks for a deliberately short budget (the two `…IsCappedToTheAttemptBudget`
     * tests use 300 ms to keep the cap assertion cheap and exact).
     */
    private fun attemptTimeoutMs(): Long =
        attemptTimeoutMsProvider().coerceAtLeast(1L)

    /**
     * v1.0.42 (§1.6.35 / B-3): the live native-slot wait budget.
     *
     * Floored at 1 ms and capped at [NATIVE_SLOT_AWAIT_MAX_MS]. Production's
     * lambda owns the v1.0.36 floor ([NATIVE_SLOT_AWAIT_MS], 30 s) and the D-2
     * cap, so this helper only has to reject a non-positive value: a second
     * hard floor here would be invisible in production yet would override every
     * test double that deliberately asks for a short wait (for example
     * `AutoModeNativeBusyTest`, whose 200 ms slot wait exists to keep the
     * "genuinely stuck" cases inside their 15 s bounds). The cap stays because
     * a provider that ignores it could make the terminal give-up unreachable.
     */
    private fun nativeSlotAwaitMs(): Long =
        nativeSlotAwaitMsProvider().coerceIn(1L, NATIVE_SLOT_AWAIT_MAX_MS)

    /**
     * FIX-3: the ledger key for a candidate.
     *
     * Same shape as the run's de-duplication key (`ip|hostname`), defined once so the ledger
     * and the attempt loop can never disagree about what "this server" means.
     */
    private fun wedgeKey(server: AutoModeCandidate): String =
        serverKey(server.ip, server.hostname)

    /**
     * v1.0.42 (§1.6.35 / F6): the stable identity used by the Next-Server
     * continuation and by the skip filter.
     *
     * Delegates to the same formatter as [wedgeKey] so the continuation, the
     * skip filter and the wedge ledger can never disagree about what "this
     * server" means. See [resumeFromServerKey] for why the continuation moved
     * from an index to an identity.
     */
    private fun serverKey(candidate: AutoModeCandidate): String =
        serverKey(candidate.ip, candidate.hostname)

    /** The one place the `ip|hostname` identity string is formatted. */
    private fun serverKey(ip: String?, hostname: String?): String = "$ip|${hostname ?: ""}"

    /**
     * FIX-3 test seam: the wedge count this controller's ledger holds for [candidate].
     * Nothing in main source calls it.
     */
    @androidx.annotation.VisibleForTesting
    internal fun wedgeCountFor(candidate: AutoModeCandidate): Int =
        wedgeTracker.countFor(wedgeKey(candidate))

    /**
     * Legacy recovery hook retained for source compatibility; the current Auto Mode flow
     * does not call it. A NATIVE_BUSY slot-wait expiry is a local admission failure and
     * must never be converted into a server wedge or a server-attributable verdict.
     *
     * Server wedges are recorded only after a timed-out attempt has entered the connection
     * path. See [recordWedge].
     */
    private fun giveUpWithUnresolvedNativeOperation() {
        adapter.log(
            "[AUTO] Requesting recovery teardown so the unresolved native operation can be " +
                    "released and a later attempt admitted",
        )
        adapter.requestRecoveryTeardown()
    }

    /**
     * FIX-3 (rewritten by AUTOCONNECT-AUDIT D-5; extended by v1.0.32 BUG-B): record a
     * wedge against [server] and, at [WedgeTracker.EXCLUSION_THRESHOLD], exclude it from
     * the rest of the session.
     *
     * Called only for an attempt that actually reached the connection path and
     * timed out without establishing a tunnel. NATIVE_BUSY is an application-wide
     * admission refusal, not evidence about the selected endpoint; NATIVE_ERROR is a
     * fast terminal response and has its own protocol-level history classification.
     */
    private fun recordWedge(server: AutoModeCandidate, key: String) {
        val wedges = wedgeTracker.record(key)
        if (wedges >= WedgeTracker.EXCLUSION_THRESHOLD) {
            adapter.log(
                "[AUTO] Excluding ${server.hostname ?: server.ip} from this session " +
                        "after $wedges wedges.",
            )
        }
    }
    /**
     * Â§8: Speed DESC first, ping/sessions/score as tie-breakers; Â§23 zero-speed demoted.
     *
     * Stage 2F-F.11 (D3): `ping == 0` is UNKNOWN, not "the fastest". Sorting it by raw
     * value first would let every unknown-ping candidate outrank every candidate that
     * actually reported a measurement, purely because absence is cheaper than a
     * positive number. The known/unknown split is therefore its own key, evaluated
     * before the raw ping value, so a measured ping always wins and unknown ping
     * sorts last. Among unknowns the raw `ping` key still applies (all zero in
     * practice), so the tie-breakers below decide deterministically.
     *
     * Stage 2F-F.11 (D5): `sources` is excluded from production ranking. It is not a
     * quality signal (the controller hardcodes it to 1 from an adapter payload that
     * carries no real value), so ranking on it only added noise that could not change
     * any decision. It remains a field on the candidate for diagnostics.
     */
    private val byQuality =
        compareByDescending<AutoModeCandidate> { it.successfulTrafficSessions }
            .thenByDescending { it.totalTrafficBytes }
            .thenByDescending { it.rankingTrafficBps }
            .thenByDescending { it.peakTrafficBps ?: 0L }

    /**
     * v1.0.67 feature 4: after this many consecutive failures with no success, a
     * host is demoted behind every healthy server for the rest of the run.
     */
    private val demoteAfterConsecutiveFailures = 2

    /** Â§7 capability rules. */
    private fun AutoModeProtocol.supports(c: AutoModeCandidate): Boolean = when (this) {
        AutoModeProtocol.SOFTETHER_TCP -> c.seTcpPort > 0
        // Stage 2F-F.28AL-AUTOCONNECT-BUG-FIX (BUG 1): a server with
        // SETcpPort = 0 ("UDP-only") must NOT be selected for SOFTETHER_UDP.
        //
        // The R-UDP/NAT-T transport is broken for SETcpPort = 0 servers: the
        // UDP path still needs a TCP control channel, so registration fails and
        // the server is unreachable (RUDP_IMPLEMENTATION_PLAN.md — 0% success
        // across 30+ UDP-only servers; SERVER_SOURCE_ARCHITECTURE.md §3.5
        // mandates "do not surface SoftEther-UDP as a viable protocol" when
        // seTcpPort = 0). Trusting seUdpSupported alone therefore dialled a
        // transport that could never succeed.
        //
        // This does not make the server unusable: it remains selectable via
        // OPENVPN_UDP when it carries a valid OpenVPN config, and its UDP
        // capability data is untouched. See PROJECT_SPECIFICATION.md §6.7
        // R4/R6.
        AutoModeProtocol.SOFTETHER_UDP ->
            (c.seUdpSupported || c.seUdpPort > 0) && c.seTcpPort > 0
        // v1.0.53 (§1.6.45) TASK A: a port is not a transport. OpenVPN needs
        // the `.ovpn` profile bytes, and a server whose config was stripped
        // (the emergency publisher drops configs to stay under the 1 MiB body
        // cap — the great majority of published rows: 166 of 229, 72.5%, in the
        // snapshot this was audited against) advertises a port it cannot dial.
        // The adapter then had nothing to build a profile from and returned
        // silently, so the attempt burned a full per-attempt timeout and was
        // recorded as TIMED_OUT — a dead-server signal for a data problem.
        //
        // This mirrors the rule the manual path has always used
        // (`DetailActivity.protocolOptions`: `openVpnConfigData != null &&
        // tcpPort > 0`). Port facts stay in the record; only usability is
        // gated. A `do_openvpn` link is NOT a config: nothing downloads it.
        AutoModeProtocol.OPENVPN_TCP -> c.openVpnConfigAvailable && c.openVpnTcpPort > 0
        AutoModeProtocol.OPENVPN_UDP -> c.openVpnConfigAvailable && c.openVpnUdpPort > 0
        AutoModeProtocol.L2TP_IPSEC -> c.l2tpSupported
        // Stage 2F-F.2 (Q-6): capability alone is not enough. A server that
        // confirms SSTP but publishes no port, and carries no DEFAULT
        // provenance to fall back on, has nothing to dial — sstpConnectPort is
        // 0 exactly in that state, because it is resolved from the connection's
        // existing provenance rule rather than re-derived here.
        //
        // A DEFAULT-port server is still supported: 443 is a real, dialable
        // port and is not the same claim as "the port is unknown".
        AutoModeProtocol.MS_SSTP -> c.sstpSupported && c.sstpConnectPort > 0
    }
}

/**
 * Session-scoped ledger of servers whose connection attempt timed out without
 * establishing a tunnel ("wedged" for this Auto Mode session).
 *
 * A strike is recorded only for TIMED_OUT, and at most once per server per run.
 * NATIVE_BUSY is an app-wide admission refusal and NATIVE_ERROR is a fast protocol
 * verdict; neither is treated as evidence that the server itself wedged.
 *
 * Two timeout strikes exclude that server for the remainder of the ACTIVE Auto Mode
 * session. Internal recovery/continuation runs retain the ledger so the same unstable
 * endpoint is not selected repeatedly. An explicit user start begins a new session and
 * clears the ledger; a verified tunnel also clears the corresponding server's strike.
 *
 * The production controller receives the shared [process] instance. Tests may inject
 * isolated instances. This collaborator is public because it appears in the public
 * AutoModeController constructor signature.
 */
class WedgeTracker {
    private val wedges =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    /** Record one wedge for [key]; returns the new total. */
    fun record(key: String): Int = wedges
        .computeIfAbsent(key) { java.util.concurrent.atomic.AtomicInteger(0) }
        .incrementAndGet()

    /** How many wedges [key] has accumulated (0 when it has never wedged). */
    fun countFor(key: String): Int = wedges[key]?.get() ?: 0

    /** True once [key] has reached [EXCLUSION_THRESHOLD] wedges. */
    fun isExcluded(key: String): Boolean = countFor(key) >= EXCLUSION_THRESHOLD

    /** Forget [key]'s record — a verified tunnel proves it does not wedge. */
    fun clear(key: String) {
        wedges.remove(key)
    }

    /** Clear all exclusions when the operator explicitly starts a fresh Auto Mode session. */
    fun reset() {
        wedges.clear()
    }

    companion object {
        /**
         * Two timeout wedges exclude a server only for the CURRENT Auto Mode session.
         * A fresh user start clears the ledger; internal reconnect/continuation runs do not.
         * One strike can be caused by a leftover native operation, so a single timeout
         * is not enough evidence to quarantine the endpoint.
         */
        const val EXCLUSION_THRESHOLD = 2

        /**
         * Shared production ledger for the active controller session. It deliberately
         * survives internal Auto-Reconnect runs, but resetReconnectBudget() clears it
         * when the user explicitly starts Auto Mode again.
         */
        val process: WedgeTracker = WedgeTracker()
    }
}

