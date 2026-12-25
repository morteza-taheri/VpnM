package vn.unlimit.vpngate.automode

import androidx.annotation.VisibleForTesting
import de.blinkt.openvpn.core.ConnectionStatus
import de.blinkt.openvpn.core.VpnStatus
import de.blinkt.openvpn.core.VpnStatus.IdentityStateListener
import kittoku.osc.service.SstpVpnService
import vn.unlimit.softether.SoftEtherVpnService
import vn.unlimit.softether.TeardownCompletion
import vn.unlimit.routing.SessionEventIdentity
import vn.unlimit.routing.UserInitiatedDisconnectRegistry

internal fun isCurrentUserDisconnectOwner(
    currentOwnerToken: String?,
    requestedOwnerToken: String?,
): Boolean = !currentOwnerToken.isNullOrBlank() && currentOwnerToken == requestedOwnerToken

/**
 * Lease-based ownership for the process-wide tunnel-loss callback.
 *
 * A stale controller may finish teardown after a replacement callback has
 * been installed. Clearing is therefore conditional on the exact lease that
 * was returned to the installer; a stale owner cannot erase a newer handler.
 */
internal class TunnelLossHandlerRegistry {
    private val lock = Any()
    private var nextLease = 0L
    private var current: Pair<Long, (() -> Unit)>? = null

    fun install(handlerFactory: (Long) -> (() -> Unit)): Long = synchronized(lock) {
        nextLease += 1L
        val lease = nextLease
        current = lease to handlerFactory(lease)
        lease
    }

    fun clear(lease: Long): Boolean = synchronized(lock) {
        if (lease == 0L || current?.first != lease) return@synchronized false
        current = null
        true
    }

    fun currentHandler(): (() -> Unit)? = synchronized(lock) { current?.second }

    fun clearAll() = synchronized(lock) { current = null }
}

/**
 * Exact, fail-closed comparison used for SoftEther connected-session ownership.
 * The engine key, owner token and generation all participate through value equality;
 * protocol-name equality is deliberately insufficient for a terminal event.
 */
internal fun matchesSessionEventIdentity(
    connected: SessionEventIdentity?,
    event: SessionEventIdentity?,
): Boolean = connected != null && event != null && connected == event

/**
 * Bridges the three existing VPN stacks' "tunnel is genuinely up"
 * signals (§14) into a single suspend wait used by Auto Mode:
 * - SoftEther: [SoftEtherVpnService.StateListener] STATE_CONNECTED
 * - OpenVPN:   [VpnStatus.StateListener] LEVEL_CONNECTED
 * - SSTP:      identity-bearing SstpVpnService session-state event
 *
 * Register/unregister with [attach]/[detach] from an app-scoped
 * context (not an Activity).
 */
object TunnelStateWatcher : SoftEtherVpnService.StateListener, IdentityStateListener, SstpVpnService.SessionStateListener,
    SoftEtherVpnService.TeardownListener, SoftEtherVpnService.NativeBusyListener {

    @Volatile
    private var watching: AutoModeProtocol? = null

    /**
     * BLOCK v1.0.81 (review finding #4): which stack the *connected* session
     * actually belongs to.
     *
     * [onTunnelLost] used to be invoked by every stack's terminal event with no
     * identity check: a SoftEther `STATE_DISCONNECTED`, an OpenVPN
     * `LEVEL_NOTCONNECTED` and an SSTP `ROOT_STATE = false` all reported "the
     * tunnel is gone", even when the live session was carried by a different
     * stack. Terminal events are routinely delivered late — a teardown of the
     * previous attempt completes after the next tunnel is already up — so a
     * stale report from stack A could tear down a freshly connected stack B.
     * That is one of the ways "connect, immediately disconnect" appears.
     *
     * Recording the stack that reported CONNECTED makes the check exact: a loss
     * is reported only by the stack that is actually carrying the session.
     * Cleared when the attempt begins (nothing is connected yet) and when a
     * loss has been reported.
     */
    @Volatile
    private var connectedStack: Stack? = null

    /** Exact engine session that produced the currently connected signal. */
    @Volatile
    private var connectedSessionIdentity: SessionEventIdentity? = null
    // Retain the just-lost owner's token through Auto Mode's reconnect backoff.
    // A notification tap after the terminal callback must still be attributable
    // to that exact session until a replacement attempt is armed.
    private var lastDisconnectedOwnerToken: String? = null
    private var expectedSessionOwner: Pair<String, String>? = null
    private var expectedSessionIdentity: SessionEventIdentity? = null
    private var sessionOwnerBindingRequired: Boolean = false

    /** The three VPN stacks this watcher bridges. */
    private enum class Stack { SOFTETHER, OPENVPN, SSTP }

    @Volatile
    private var onTunnelUp: ((AutoModeProtocol) -> Unit)? = null

    // Lifecycle registration uses a separate monitor. VpnStatus calls listeners
    // while holding its own class monitor; holding this object's monitor while
    // registering/unregistering would create a lock-order inversion.
    private val lifecycleLock = Any()
    private val lossHandlerRegistry = TunnelLossHandlerRegistry()
    private val userDisconnectHandlerRegistry = TunnelLossHandlerRegistry()
    @Volatile
    private var attached: Boolean = false

    /** Read-only current handler for the OS tracker; owners must clear by lease. */
    val onTunnelLost: (() -> Unit)?
        get() = lossHandlerRegistry.currentHandler()

    /** Handler for explicit user disconnects; it must stop Auto Mode, not reconnect. */
    val onTunnelUserDisconnected: (() -> Unit)?
        get() = userDisconnectHandlerRegistry.currentHandler()

    fun installTunnelLossHandler(handlerFactory: (Long) -> (() -> Unit)): Long =
        synchronized(lifecycleLock) { lossHandlerRegistry.install(handlerFactory) }

    fun installTunnelUserDisconnectHandler(handlerFactory: (Long) -> (() -> Unit)): Long =
        synchronized(lifecycleLock) { userDisconnectHandlerRegistry.install(handlerFactory) }

    // Do not acquire this object's monitor here. Tunnel-loss callbacks run
    // under that monitor and may enter AutoModeController.transitionLock;
    // stop() takes transitionLock before clearing this lease. The registry
    // already serializes lease access with its own private lock.
    fun clearTunnelLossHandler(lease: Long): Boolean =
        lossHandlerRegistry.clear(lease)

    fun clearTunnelUserDisconnectHandler(lease: Long): Boolean =
        userDisconnectHandlerRegistry.clear(lease)

    /**
     * Consume a one-shot user-stop marker. Dispatch the stop callback only when
     * the marked owner is still the watcher’s current/expected session; a stale
     * delayed network event must never stop a replacement tunnel.
     */
    @Synchronized
    fun consumeUserInitiatedDisconnect(ownerToken: String?): Boolean {
        if (!UserInitiatedDisconnectRegistry.consume(ownerToken)) return false
        val currentOwnerToken = connectedSessionIdentity?.ownerToken
            ?: expectedSessionIdentity?.ownerToken
            ?: expectedSessionOwner?.second
            ?: lastDisconnectedOwnerToken
        if (!isCurrentUserDisconnectOwner(currentOwnerToken, ownerToken)) return false
        connectedStack = null
        connectedSessionIdentity = null
        expectedSessionIdentity = null
        expectedSessionOwner = null
        sessionOwnerBindingRequired = false
        lastDisconnectedOwnerToken = null
        onTunnelUserDisconnected?.invoke()
        return true
    }

    /**
     * Fallback for the controller's liveness poll when the service terminal
     * callback and OS network callback are delayed. The exact current/expected
     * owner is used; a marker for another session cannot stop this run.
     */
    @Synchronized
    fun consumeCurrentUserInitiatedDisconnect(): Boolean {
        val ownerToken = connectedSessionIdentity?.ownerToken ?: expectedSessionIdentity?.ownerToken
            ?: expectedSessionOwner?.second ?: lastDisconnectedOwnerToken
        return consumeUserInitiatedDisconnect(ownerToken)
    }


    /**
     * Report a tunnel loss, but only for the stack that is actually connected.
     *
     * Single funnel for every stack's terminal event, so the identity rule
     * cannot be forgotten at one call site. Clears [connectedStack] before
     * dispatching, so a duplicated terminal event from the same stack cannot
     * report the same loss twice.
     */
    @Synchronized
    private fun reportLost(stack: Stack, identity: SessionEventIdentity? = null) {
        val isConnectedSession = connectedStack == stack &&
            matchesSessionEventIdentity(connectedSessionIdentity, identity)
        val expectedOwnerMatches = identity != null && expectedSessionOwner?.let { (engineKey, ownerToken) ->
            identity.engineKey == engineKey && identity.ownerToken == ownerToken
        } == true
        val isExpectedAttempt = connectedStack == null &&
            (matchesSessionEventIdentity(expectedSessionIdentity, identity) || expectedOwnerMatches)
        if (!isConnectedSession && !isExpectedAttempt) return

        val ownerToken = (connectedSessionIdentity ?: expectedSessionIdentity)?.ownerToken
            ?: identity?.ownerToken
            ?: expectedSessionOwner?.second
        if (consumeUserInitiatedDisconnect(ownerToken)) return

        // A terminal event during CONNECTING is handled by the attempt-failure
        // callback; it is not an unexpected loss of an established tunnel.
        if (!isConnectedSession) return
        lastDisconnectedOwnerToken = connectedSessionIdentity?.ownerToken
        connectedStack = null
        connectedSessionIdentity = null
        onTunnelLost?.invoke()
    }

    fun attach(context: android.content.Context) {
        synchronized(lifecycleLock) {
            if (attached) return
            attached = true
            SstpVpnService.addSessionStateListener(this)
            SoftEtherVpnService.addStateListener(this)
            SoftEtherVpnService.addTeardownListener(this)
            SoftEtherVpnService.addNativeBusyListener(this)
            VpnStatus.addStateListener(this)
        }
    }

    fun detach() {
        synchronized(lifecycleLock) {
            if (!attached) return
            attached = false
            SstpVpnService.removeSessionStateListener(this)
            SoftEtherVpnService.removeStateListener(this)
            SoftEtherVpnService.removeNativeBusyListener(this)
            SoftEtherVpnService.removeTeardownListener(this)
            VpnStatus.removeStateListener(this)
            lossHandlerRegistry.clearAll()
            userDisconnectHandlerRegistry.clearAll()
            // A detached watcher must not retain the connected-stack identity.
            synchronized(this@TunnelStateWatcher) {
                connectedStack = null
                connectedSessionIdentity = null
                lastDisconnectedOwnerToken = null
                expectedSessionOwner = null
                expectedSessionIdentity = null
                sessionOwnerBindingRequired = false
                currentAttemptId = 0L
                watching = null
                onTunnelUp = null
                onNativeBusy = null
                onAttemptFailed = null
                onLocalFailure = null
                onUnattributedFailure = null
                armedTeardown = null
                lastTeardownAttemptId = 0
            }
        }
    }

    /** Arm the watcher for one attempt of [protocol]. */
    private var nextAttemptId = 0L
    private var currentAttemptId = 0L

    @Synchronized
    fun beginAttempt(
        protocol: AutoModeProtocol,
        onUp: (AutoModeProtocol) -> Unit,
        onBusy: (() -> Unit)? = null,
        onFailed: (() -> Unit)? = null,
        onLocal: (() -> Unit)? = null,
        onUnattributed: (() -> Unit)? = null,
        replayExistingState: Boolean = true,
    ): Long {
        nextAttemptId += 1L
        val attemptId = nextAttemptId
        currentAttemptId = attemptId
        watching = protocol
        onTunnelUp = onUp
        onNativeBusy = onBusy
        onAttemptFailed = onFailed
        onLocalFailure = onLocal
        onUnattributedFailure = onUnattributed
        // A new attempt means no session is connected yet; a terminal event
        // arriving from the previous one must not be attributed to it.
        connectedStack = null
        connectedSessionIdentity = null
        lastDisconnectedOwnerToken = null
        expectedSessionOwner = null
        expectedSessionIdentity = null
        sessionOwnerBindingRequired = false
        // Stage 2F-F.28 Fix D: replay a state that is ALREADY terminal.
        //
        // Auto Connect now arms this watcher BEFORE issuing the connect
        // request, which closes the window in which a fast CONNECTED could
        // arrive with `watching == null` and be dropped forever. Arming early
        // introduces the mirror-image risk: the tunnel may already have been up
        // before the arm. Replaying the last known state here means neither
        // ordering loses the event.
        //
        // Replay is safe to repeat — every consumer completes a
        // CompletableDeferred, which ignores a second completion.
        if (replayExistingState && shouldReplayConnectedOnArm(protocol, currentServiceState())) {
            onUp(protocol)
        }
        return attemptId
    }

    /**
     * Stage 2F-F.28: indirection over `SoftEtherVpnService.currentState`.
     *
     * Reading that static forces the service class to initialise, which builds a
     * `Handler(Looper.getMainLooper())` and therefore fails in a plain JVM unit
     * test. The indirection lets tests drive the replay decision without an
     * Android runtime, and defaults to the real static in production.
     */
    @VisibleForTesting
    internal var stateProvider: () -> String? = { SoftEtherVpnService.currentState }

    private fun currentServiceState(): String? =
        try {
            stateProvider()
        } catch (e: Throwable) {
            null
        }

    /**
     * End only the attempt that owns [expectedAttemptId]. The id is mandatory:
     * an unscoped cleanup cannot prove ownership and must never clear callbacks
     * installed by a newer attempt.
     */
    @Synchronized
    fun endAttempt(expectedAttemptId: Long): Boolean {
        if (currentAttemptId != expectedAttemptId) return false
        if (currentAttemptId == 0L) return false
        currentAttemptId = 0L
        watching = null
        onTunnelUp = null
        onNativeBusy = null
        onAttemptFailed = null
        onLocalFailure = null
        onUnattributedFailure = null
        expectedSessionOwner = null
        expectedSessionIdentity = null
        sessionOwnerBindingRequired = false
        return true
    }

    /**
     * Require a service admission receipt before accepting this attempt's tunnel
     * events. This closes the interval between arming the watcher and the engine
     * publishing its admitted owner token.
     */
    @Synchronized
    fun requireSessionOwnerBinding(expectedAttemptId: Long): Boolean {
        if (currentAttemptId != expectedAttemptId || expectedAttemptId == 0L) return false
        sessionOwnerBindingRequired = true
        expectedSessionOwner = null
        expectedSessionIdentity = null
        return true
    }

    /** Bind the owner token delivered by the matching engine-admission receipt. */
    @Synchronized
    fun bindExpectedSessionOwner(
        expectedAttemptId: Long,
        engineKey: String,
        ownerToken: String,
    ): Boolean {
        if (currentAttemptId != expectedAttemptId || expectedAttemptId == 0L) return false
        if (engineKey.isBlank() || ownerToken.isBlank()) return false
        val newOwner = engineKey to ownerToken
        if (expectedSessionOwner != newOwner) expectedSessionIdentity = null
        expectedSessionOwner = newOwner
        return true
    }

    private fun bindAttemptSessionIdentity(identity: SessionEventIdentity?): Boolean {
        if (!matchesExpectedSessionOwner(
                identity = identity,
                expectedEngineKey = expectedSessionOwner?.first,
                expectedOwnerToken = expectedSessionOwner?.second,
                bindingRequired = sessionOwnerBindingRequired,
            )
        ) return false
        if (!sessionOwnerBindingRequired) return identity != null
        val previous = expectedSessionIdentity
        if (previous == null) {
            expectedSessionIdentity = identity
            return true
        }
        return previous == identity
    }

    private fun acceptsAttemptSession(identity: SessionEventIdentity?): Boolean {
        if (identity == null) return false
        if (!sessionOwnerBindingRequired) return true
        return matchesExactSessionIdentity(identity, expectedSessionIdentity)
    }

    // ---- Teardown completion (Stage 2F-F.28 Fix G) ----

    /**
     * Stage 2F-F.28AD-B: an armed teardown waiter, tagged with the arm that created it and
     * with the one teardown attempt it is waiting for.
     *
     * F.28Z found two ways a waiter could be satisfied by the wrong event:
     *
     *  1. `armTeardown` stored a bare lambda, so a waiter armed for attempt *B* could be
     *     completed by a signal belonging to attempt *A*.
     *  2. `disarmTeardown()` cleared whatever was stored, so a waiter unwinding from *A*
     *     could disarm the waiter that *B* had already armed.
     *
     * [token] closed both: a disarm only clears the waiter it armed, and each waiter is
     * delivered to at most once.
     *
     * Stage 2F-F.28AD-B closes a third, which [token] cannot reach. F.28AD-A proved that a
     * *newer, unrelated* completion still satisfied an older waiter, because the only test
     * applied was monotonic recency: "newer than the last thing I accepted" says nothing
     * about "belongs to this teardown". A re-entrant `stopVpn` emits a `NOOP_REENTRANT`
     * completion with a higher id while the real teardown is still pending, so it won the
     * recency test, satisfied the waiter, and then made the real completion look stale and
     * get discarded — destroying the only authoritative answer the consumer would ever get.
     *
     * [expectedAttemptId] makes the test exact. Recency is no longer evidence of identity
     * and is not used as such anywhere in delivery.
     */
    private class TeardownWaiter(
        val token: Long,
        val expectedAttemptId: Int,
        val onResult: (TeardownCompletion) -> Unit,
    )

    @Volatile
    private var armedTeardown: TeardownWaiter? = null

    /**
     * Highest teardown attempt id already **accepted into a waiter**.
     *
     * Stage 2F-F.28AD-B: this is now a *secondary* defence, not the identity mechanism. It
     * is advanced only when a completion has already been matched to a waiter exactly and is
     * about to be delivered, so a completion that nobody wanted can no longer move it. Before
     * that change it was advanced by every sequenced completion, including ones with no armed
     * waiter at all, which let an unconsumed teardown (e.g. one triggered by a "next server"
     * skip, which arms nothing) make a later legitimate completion look stale.
     *
     * It is never reset while attached, because a reset would re-admit exactly the stale
     * signals the check exists to reject.
     */
    @Volatile
    private var lastTeardownAttemptId = 0

    private val armSeq = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * Stage 2F-F.28AA: rewind [lastTeardownAttemptId] to zero. **Test use only.**
     *
     * The high-water mark is a process-global monotonic sequence, which is exactly what makes
     * a stale completion harmless — and exactly what makes it untestable in a shared JVM. A
     * single Gradle test JVM runs every teardown test against the *same* singleton, so once
     * any test has consumed an attempt id, no later test can ever be accepted again: its
     * first delivery is rejected as stale and it fails while asserting something unrelated.
     * A test cannot pick an id guaranteed to exceed every id the JVM has already seen, and
     * `Int.MAX_VALUE` leaves no headroom to do it with.
     *
     * Production has no reason to call this. [attach] is the real lifecycle, [detach] already
     * rewinds the mark for a genuine teardown of watcher state, and rewinding while a waiter
     * is live would re-admit the stale signals the filter exists to reject — so the guard
     * makes a stray production call a no-op rather than a correctness hole.
     */
    @Synchronized
    fun rewindTeardownSequenceForTests() {
        if (armedTeardown == null) lastTeardownAttemptId = 0
    }

    /**
     * Arm a teardown waiter for one specific teardown attempt. Any previous waiter is
     * replaced.
     *
     * Stage 2F-F.28AD-B: [expectedAttemptId] must be the identity of the teardown this caller
     * is about to request — obtained from `SoftEtherVpnService.nextTeardownAttemptId()` and
     * handed back to the service through `EXTRA_TEARDOWN_ATTEMPT_ID`. It has to exist before
     * this call, because the service allocates its own id only once the disconnect intent
     * arrives, which is strictly after the waiter would be armed.
     *
     * A non-positive id arms nothing. That is deliberate: `0` is what a foreign stack's
     * terminal report carries, so arming for it would let that report — which asserts nothing
     * about native cleanup — satisfy a native teardown waiter. Arming nothing leaves the
     * caller on its existing bounded wait, which reports "not confirmed" rather than
     * inventing an answer.
     *
     * @return the arm token, which must be passed back to [disarmTeardown] so that this
     *   waiter alone can be disarmed.
     */
    @Synchronized
    fun armTeardown(expectedAttemptId: Int, onResult: (TeardownCompletion) -> Unit): Long {
        val token = armSeq.incrementAndGet()
        // The refusal is deliberately silent on this path. `android.util.Log` is not mocked
        // in a JVM unit test, so logging here would make the identity contract untestable —
        // the same reason [stateProvider] exists. The refusal is still observable: the caller
        // receives no completion and reports its existing "not confirmed" outcome.
        if (expectedAttemptId <= 0) return token
        armedTeardown = TeardownWaiter(token, expectedAttemptId, onResult)
        return token
    }

    /**
     * Disarm the teardown waiter armed with [token].
     *
     * Token-scoped on purpose: a waiter that is unwinding must not disarm a newer waiter
     * that has since been armed.
     */
    @Synchronized
    fun disarmTeardown(token: Long) {
        val current = armedTeardown
        if (current != null && current.token == token) {
            armedTeardown = null
        }
    }

    /**
     * Deliver a completion to the armed waiter — but only if it is the completion that waiter
     * asked for.
     *
     * Stage 2F-F.28AD-B. The gate is **exact identity**: `completion.attemptId ==
     * waiter.expectedAttemptId`. It is deliberately not `>=`, not `>`, and not "newer than
     * [lastTeardownAttemptId]" — recency is not ownership, and using it here is what allowed a
     * re-entrant `NOOP_REENTRANT` to end a wait for a teardown that had not finished, and then
     * made the real completion get discarded as stale.
     *
     * Because the comparison is against the **currently armed** waiter, a completion queued
     * before the waiter was replaced cannot satisfy the replacement: the queued completion
     * still carries its own immutable id, which no longer matches.
     *
     * Single-shot, unchanged: the waiter is cleared *before* the callback runs, so a callback
     * that re-arms cannot be satisfied twice by the same signal.
     */
    @Synchronized
    private fun deliver(result: TeardownCompletion) {
        val waiter = armedTeardown ?: return

        // Identity. Everything else below is a secondary filter; this is the gate.
        if (result.attemptId != waiter.expectedAttemptId) return

        // Secondary stale protection, kept because it remains logically valid: a waiter is
        // only ever armed for an id the service has not emitted yet, so this can only reject
        // a replay of something already delivered. Advancing the mark here — and only here —
        // is what stops an unconsumed completion from poisoning a future waiter.
        if (TeardownCompletion.isSequenced(result)) {
            if (result.attemptId <= lastTeardownAttemptId) return
            lastTeardownAttemptId = result.attemptId
        }

        armedTeardown = null
        waiter.onResult(result)
    }

    /**
     * Stage 2F-F.28A-REVIEW: the SoftEther teardown-completion signal.
     *
     * This is the ONLY thing that satisfies a teardown waiter for the SoftEther
     * stack. `STATE_DISCONNECTED` / `STATE_ERROR` are published the moment
     * teardown *starts*, so completing on them made `disconnect()` return while
     * `destroyResources()` was still running.
     *
     * Stage 2F-F.28AA: the result is forwarded verbatim rather than being flattened into a
     * boolean, because the outcomes are not equivalent — `NATIVE_UNRESOLVED` means a connect
     * flow may still be executing, and a caller that cannot tell the difference will start
     * another native operation against a slot the registry is still holding.
     *
     * Stage 2F-F.28AD-B: this no longer filters on recency and no longer advances
     * [lastTeardownAttemptId]. It only forwards, and [deliver] decides: a completion is
     * accepted only for the waiter that named its attempt, so an unrelated one — newer or
     * older — is rejected and that waiter stays armed for the teardown it is actually
     * waiting on.
     */
    override fun onSoftEtherTeardownComplete(result: TeardownCompletion) {
        deliver(result)
    }

    /**
     * Stage 2F-F.28AA: this application's previous native operation is still unresolved,
     * so a start request was refused.
     *
     * Delivered only while a SoftEther attempt is being watched, because it is only then
     * that a refusal changes what the watcher should do: it means "do not blame this
     * server, the slot is ours" rather than "this server did not come up".
     */
    @Synchronized
    override fun onSoftEtherNativeBusy(sessionId: Int, owner: String) {
        // BLOCK v1.0.81 (review finding #3): read the volatile ONCE.
        //
        // `if (watching != null && isSoftEtherProtocol(watching!!))` reads the
        // field twice, and `endAttempt()` — which runs on another thread —
        // can null it between the two reads, throwing an NPE out of a
        // framework callback. A captured local cannot change under us.
        val armed = watching
        if (armed != null && isSoftEtherProtocol(armed)) {
            onNativeBusy?.invoke()
        }
    }

    /**
     * Stage 2F-F.28AA: callback for a start refused because the native slot is busy.
     * Armed by [beginAttempt] and cleared by [endAttempt].
     */
    @Volatile
    var onNativeBusy: (() -> Unit)? = null
        @Synchronized set(value) {
            field = value
        }

    /**
     * AUTOCONNECT-AUDIT D-4: the armed attempt reached a terminal failure.
     *
     * [onTunnelLost] cannot serve this purpose: it is the *connected* session's signal
     * (it is what makes Auto-Reconnect fire) and it is delivered for every
     * `STATE_DISCONNECTED`/`STATE_ERROR` regardless of whether an attempt is armed. What
     * the attempt needs is narrower — "the thing I am waiting for has already failed" —
     * so it can stop waiting instead of burning the rest of its budget on an operation
     * that is over.
     *
     * Armed by [beginAttempt]'s caller, cleared by [endAttempt], and delivered only while
     * an attempt is being watched, so it can never end a wait that belongs to someone else.
     */
    @Volatile
    var onAttemptFailed: (() -> Unit)? = null
        @Synchronized set(value) {
            field = value
        }

    @Volatile
    var onLocalFailure: (() -> Unit)? = null

    @Volatile
    var onUnattributedFailure: (() -> Unit)? = null

    @Synchronized
    override fun onSoftEtherStateChanged(state: String, assignedIp: String) {
        // Legacy callback has no session proof; route it through the identity-aware
        // path, where it may update neither connected ownership nor terminal loss.
        onSoftEtherSessionStateChanged(state, assignedIp, null)
    }

    @Synchronized
    override fun onSoftEtherSessionStateChanged(
        state: String,
        assignedIp: String,
        identity: SessionEventIdentity?,
    ) {
        val armed = watching
        if (armed != null && isSoftEtherProtocol(armed)) {
            if (state == SoftEtherVpnService.STATE_CONNECTING ||
                state == SoftEtherVpnService.STATE_TLS_HANDSHAKE ||
                state == SoftEtherVpnService.STATE_PROTOCOL_HANDSHAKE
            ) bindAttemptSessionIdentity(identity)
            if (state == SoftEtherVpnService.STATE_CONNECTED && acceptsAttemptSession(identity)) {
                connectedStack = Stack.SOFTETHER
                connectedSessionIdentity = identity
                onTunnelUp?.invoke(armed)
            }
            // A terminal attempt failure is accepted only when the publisher
            // supplied the immutable identity of the session that emitted it.
            if (state == SoftEtherVpnService.STATE_ERROR && acceptsAttemptSession(identity)) {
                onAttemptFailed?.invoke()
            }
        }
        if (state == SoftEtherVpnService.STATE_DISCONNECTED || state == SoftEtherVpnService.STATE_ERROR) {
            reportLost(Stack.SOFTETHER, identity)
        }
    }

    @Synchronized
    override fun onSstpSessionStateChanged(
        state: SstpVpnService.SessionState,
        assignedIp: String,
        identity: SessionEventIdentity,
    ) {
        val armed = watching
        if (armed == AutoModeProtocol.MS_SSTP) {
            when (state) {
                SstpVpnService.SessionState.CONNECTING -> bindAttemptSessionIdentity(identity)
                SstpVpnService.SessionState.CONNECTED -> {
                    if (acceptsAttemptSession(identity)) {
                        connectedStack = Stack.SSTP
                        connectedSessionIdentity = identity
                        onTunnelUp?.invoke(AutoModeProtocol.MS_SSTP)
                    }
                }
                SstpVpnService.SessionState.ERROR -> {
                    if (acceptsAttemptSession(identity)) onUnattributedFailure?.invoke()
                }
                else -> Unit
            }
        }
        if (state == SstpVpnService.SessionState.DISCONNECTED ||
            state == SstpVpnService.SessionState.ERROR
        ) {
            reportLost(Stack.SSTP, identity)
        }
    }

    override fun setConnectedVPN(uuid: String?) {
        // Not used
    }

    @Synchronized
    override fun updateState(
        state: String,
        logmessage: String,
        localizedResId: Int,
        status: ConnectionStatus,
        intent: android.content.Intent?,
    ) {
        // Legacy publishers carry no proof of which OpenVPN service session emitted
        // the callback. Fail closed through the identity-aware path.
        updateState(state, logmessage, localizedResId, status, intent, null)
    }

    @Synchronized
    override fun updateState(
        state: String,
        logmessage: String,
        localizedResId: Int,
        status: ConnectionStatus,
        intent: android.content.Intent?,
        identity: SessionEventIdentity?,
    ) {
        val armed = watching
        if (armed != null && isOpenVpnProtocol(armed)) {
            if (status == ConnectionStatus.LEVEL_START ||
                status == ConnectionStatus.LEVEL_CONNECTING_NO_SERVER_REPLY_YET ||
                status == ConnectionStatus.LEVEL_CONNECTING_SERVER_REPLIED
            ) bindAttemptSessionIdentity(identity)
            if (status == ConnectionStatus.LEVEL_CONNECTED && acceptsAttemptSession(identity)) {
                connectedStack = Stack.OPENVPN
                connectedSessionIdentity = identity
                onTunnelUp?.invoke(armed)
            }
            // An unscoped/stale failure must not fail the currently armed attempt.
            if (state == "LOCAL_PROTECTFD_FAILED" && acceptsAttemptSession(identity)) {
                onLocalFailure?.invoke()
            } else if (status == ConnectionStatus.LEVEL_AUTH_FAILED && acceptsAttemptSession(identity)) {
                onAttemptFailed?.invoke()
            }
        }
        if (status == ConnectionStatus.LEVEL_NOTCONNECTED ||
            status == ConnectionStatus.LEVEL_AUTH_FAILED
        ) {
            reportLost(Stack.OPENVPN, identity)
            // Preserve the existing foreign-stack teardown notification. This event
            // is not an ownership proof and cannot satisfy a SoftEther teardown waiter.
            deliver(TeardownCompletion.foreignStackTerminal())
        }
    }
}

/** Full immutable identity comparison; generation reuse is not accepted. */
internal fun matchesExactSessionIdentity(
    event: SessionEventIdentity?,
    expected: SessionEventIdentity?,
): Boolean = event != null && expected != null && event == expected

/** Pure owner-token gate used before accepting Auto Mode engine events. */
internal fun matchesExpectedSessionOwner(
    identity: SessionEventIdentity?,
    expectedEngineKey: String?,
    expectedOwnerToken: String?,
    bindingRequired: Boolean,
): Boolean {
    if (identity == null) return false
    if (!bindingRequired) return true
    return !expectedEngineKey.isNullOrBlank() &&
        !expectedOwnerToken.isNullOrBlank() &&
        identity.engineKey == expectedEngineKey &&
        identity.ownerToken == expectedOwnerToken
}

/** Stage 2F-F.28 Fix D: is [protocol] carried by the SoftEther stack? */
internal fun isSoftEtherProtocol(protocol: AutoModeProtocol): Boolean =
    protocol == AutoModeProtocol.SOFTETHER_TCP || protocol == AutoModeProtocol.SOFTETHER_UDP

/** Stage 2F-F.28 Fix D: is [protocol] carried by the OpenVPN stack? */
internal fun isOpenVpnProtocol(protocol: AutoModeProtocol): Boolean =
    protocol == AutoModeProtocol.OPENVPN_TCP || protocol == AutoModeProtocol.OPENVPN_UDP

/**
 * Stage 2F-F.28 Fix D: should arming for [protocol] immediately replay success?
 *
 * Arming the watcher before issuing the connect request closes the window in
 * which a fast `CONNECTED` arrives with nobody listening. It introduces the
 * mirror-image risk that the tunnel was ALREADY up before the arm, so an
 * already-terminal state must be replayed rather than missed.
 *
 * Pure, so it is unit testable without touching Android framework statics.
 *
 * Scope note: replay is implemented for the SoftEther stack, the subject of
 * this stage. OpenVPN replay is deliberately not added.
 */
internal fun shouldReplayConnectedOnArm(
    protocol: AutoModeProtocol,
    currentState: String?,
): Boolean = isSoftEtherProtocol(protocol) &&
    currentState == SoftEtherVpnService.STATE_CONNECTED
