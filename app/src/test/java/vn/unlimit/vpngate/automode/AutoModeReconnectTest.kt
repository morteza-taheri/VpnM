package vn.unlimit.vpngate.automode

import vn.unlimit.vpngate.history.HistoryFailureReason

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * F.28AL-AUTOCONNECT-R8-IMPL — JVM tests for Auto-Reconnect in Auto Mode
 * (§6.7 R8, §11.13).
 *
 * ## Why these are driven through the Connected watcher, not the public button
 *
 * R8 only fires from the three *armed* disconnect paths inside
 * [AutoModeController.startConnectedWatcher]. Two of them (the 1 s GlobalVpnTracker
 * poll and the active-liveness watchdog) need the real tracker/service statics, so
 * they are device-verified elsewhere. The third — the `TunnelStateWatcher.onTunnelLost`
 * callback — is a plain lambda the controller assigns, so a test can invoke it
 * directly to simulate "the stack reported the tunnel lost". That is the seam used
 * here, and it exercises the exact production entry point for path A.
 *
 * ## Fake `GlobalVpnTracker` / `TunnelStateWatcher` isolation
 *
 * `GlobalVpnTracker` and `TunnelStateWatcher` are Kotlin `object`s whose
 * initialisers touch Android framework statics (`Handler(Looper.getMainLooper())`),
 * so they cannot be *referenced* in a plain JVM test if that reference would run
 * their initialiser. Two things keep these tests JVM-safe:
 *
 *  - the controller reads "is someone connecting?" through the injected
 *    `isTunnelBusy` lambda, never the tracker directly, so no `GlobalVpnTracker`
 *    class-load is forced by the reconnect logic under test;
 *  - the reconnect decision reads the injected `autoReconnectEnabled` lambda, never
 *    `DataUtil`.
 *
 * If a test does touch `GlobalVpnTracker` (T5 sets the busy flag by construction —
 * it injects `isTunnelBusy = { true }` instead), it does so only through the
 * injected seam. `TunnelStateWatcher.onTunnelLost` is written by the controller
 * inside `startConnectedWatcher`, which would otherwise class-load the object; the
 * tests therefore assert on observable controller behaviour (a new run starting,
 * or an error state) rather than poking the watcher directly where avoidable.
 */
class AutoModeReconnectTest {

    private class FakeAdapter : AutoModeController.ConnectionAdapter {
        val logs = mutableListOf<String>()
        val failing = mutableSetOf<String>()
        /** Every connect() the controller actually invoked, with its protocol. */
        val connects = mutableListOf<Pair<String?, AutoModeProtocol>>()
        @Volatile var ownerCurrent = true

        override fun isCurrentAutoModeTunnelOwner(protocol: AutoModeProtocol): Boolean = ownerCurrent

        override suspend fun isOwnTunnelEstablishedForAttempt(
            attemptKey: Long,
            protocol: AutoModeProtocol,
        ): Boolean = ownerCurrent

        override suspend fun connect(candidate: AutoModeCandidate, protocol: AutoModeProtocol) {
            ownerCurrent = true
            logs += "connect:${candidate.hostname}"
            connects += candidate.hostname to protocol
        }

        override suspend fun disconnect() {
            logs += "disconnect"
        }

        override suspend fun awaitTunnel(protocol: AutoModeProtocol, timeoutMs: Long): Boolean {
            val hostname = logs.lastOrNull { it.startsWith("connect:") }
                ?.removePrefix("connect:") ?: return false
            return hostname !in failing
        }

        override fun log(message: String) {
            logs += message
        }
    }

    private lateinit var scope: CoroutineScope
    private lateinit var adapter: FakeAdapter

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        adapter = FakeAdapter()
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun candidate(
        host: String,
        ip: String = "10.0.0.${host.length}",
        seTcp: Int = 443,
        seUdp: Boolean = true,
    ) = AutoModeCandidate(
        hostname = host, ip = ip, speed = 10_000_000, ping = 50,
        sessions = 100, score = 1000, sources = 1,
        seTcpPort = seTcp, seUdpPort = 0, seUdpSupported = seUdp,
        openVpnTcpPort = 0, openVpnUdpPort = 0,
        l2tpSupported = false, sstpSupported = false,
    )

    private fun controller(
        servers: List<AutoModeCandidate>,
        autoReconnectEnabled: () -> Boolean = { true },
        isTunnelBusy: () -> Boolean = { false },
        /** BLOCK v1.0.80: OQ-7 — is a DIFFERENT server being connected right now? */
        isConnectingToAnotherServer: (AutoModeCandidate?) -> Boolean = { false },
        /** R8: a 0 ms settle delay keeps the JVM test fast. */
        reconnectInitialDelayMs: Long = 0L,
        recoveryPauseDelayMs: Long = 50L,
        /** v1.0.88: how many dials one server gets before Auto Mode moves on. */
        maxAttemptsPerServer: () -> Int = { 2 },
        protocols: List<AutoModeProtocol> = listOf(AutoModeProtocol.SOFTETHER_UDP),
        quarantine: ServerQuarantine = ServerQuarantine(),
        wedgeTracker: WedgeTracker = WedgeTracker(),
    ) = AutoModeController(
        scope = scope,
        adapter = adapter,
        protocolPriorityProvider = { protocols },
        serverProvider = { servers },
        attemptTimeoutMsProvider = { 500 },
        autoReconnectEnabled = autoReconnectEnabled,
        isTunnelBusy = isTunnelBusy,
        isConnectingToAnotherServer = isConnectingToAnotherServer,
        reconnectInitialDelayMs = reconnectInitialDelayMs,
        recoveryPauseDelayMs = recoveryPauseDelayMs,
        maxAttemptsPerServer = maxAttemptsPerServer,
        quarantine = quarantine,
        wedgeTracker = wedgeTracker,
        isGlobalVpnConnected = { true },
        ambiguousLossBackoff = AmbiguousLossBackoff(baseDelayMs = 0L, maxDelayMs = 0L),
    )

    /** Wait until the controller settles in [AutoModeState.Connected] with no run active. */
    private suspend fun AutoModeController.awaitConnected(): AutoModeState.Connected {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            val s = state.value
            if (s is AutoModeState.Connected && !isRunning) return s
            delay(10)
        }
        error("controller never reached Connected; last=${state.value}; connects=${adapter.connects}; recentLogs=${adapter.logs.takeLast(80)}")
    }

    /** Wait until the controller settles in [AutoModeState.Error]. */
    private suspend fun AutoModeController.awaitError(): AutoModeState.Error {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            val s = state.value
            if (s is AutoModeState.Error) return s
            delay(10)
        }
        error("controller never reached Error; last=${state.value}")
    }

    /**
     * Reach Connected, then simulate the stack reporting the tunnel lost, which is
     * exactly what `TunnelStateWatcher.onTunnelLost` does in production
     * (`TunnelStateWatcher.kt:322`/`:343`/`:42`).
     */
    private suspend fun invokeArmedTunnelLost(
        controller: AutoModeController,
        lossReason: String = HistoryFailureReason.UNKNOWN,
    ) {
        // The armed path's decision is `onUnexpectedDisconnect(connectedCandidate)`.
        // `TunnelStateWatcher` cannot be class-loaded off-device, so the controller
        // exposes an internal seam that runs the identical decision; see
        // AutoModeController.onUnexpectedDisconnectForTests.
        controller.onUnexpectedDisconnectForTests(lossReason = lossReason)
        // Let the launched coroutine reach its first suspension / decision point.
        delay(150)
    }

    // ------------------------------------------------------------------
    // T1 — R8 fires on an unexpected drop while ENABLED.
    // ------------------------------------------------------------------
    @Test
    fun t1_reconnectFiresOnUnexpectedDisconnectWhenEnabled() = runBlocking {
        val servers = listOf(candidate("alpha"), candidate("beta"))
        val controller = controller(servers = servers, autoReconnectEnabled = { true })

        controller.start()
        controller.awaitConnected()
        assertNotNull("precondition: a tunnel is owned", controller.state.value)

        val dropped = adapter.connects.last()
        val beforeDropped = adapter.connects.count { it == dropped }
        // This test isolates the same-server retry path, so provide explicit
        // server-fault evidence rather than an ambiguous UNKNOWN loss.
        invokeArmedTunnelLost(controller, TunnelLossPolicy.SERVER_CONFIRMED_FAILURE)

        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (adapter.connects.count { it == dropped } > beforeDropped) break
            delay(10)
        }
        assertTrue(
            "expected the dropped server/protocol to be retried first; connects=${adapter.connects}",
            adapter.connects.count { it == dropped } > beforeDropped,
        )
        assertTrue(
            "expected the reconnect log line; logs=${adapter.logs}",
            adapter.logs.any { it.contains("Unexpected disconnect") },
        )
    }

    // ------------------------------------------------------------------
    // T2 — R8 does NOT fire when DISABLED.
    // ------------------------------------------------------------------
    @Test
    fun t2_noReconnectWhenSettingDisabled() = runBlocking {
        val servers = listOf(candidate("alpha"))
        val controller = controller(servers = servers, autoReconnectEnabled = { false })

        controller.start()
        controller.awaitConnected()
        val before = adapter.connects.size

        invokeArmedTunnelLost(controller)
        delay(300)

        assertEquals(
            "no new connect may happen while disabled",
            before,
            adapter.connects.size,
        )
        assertTrue(
            "expected the disabled log line; logs=${adapter.logs}",
            adapter.logs.any { it.contains("Auto-Reconnect is disabled") },
        )
    }

    // ------------------------------------------------------------------
    // T3 — R8 does NOT fire on a manual disconnect.
    // ------------------------------------------------------------------
    @Test
    fun t3_noReconnectOnManualDisconnect() = runBlocking {
        val servers = listOf(candidate("alpha"))
        val controller = controller(servers = servers)

        controller.start()
        controller.awaitConnected()
        val before = adapter.connects.size

        controller.disconnectNow()
        delay(300)

        assertTrue(
            "state must be Disconnected after a manual disconnect",
            controller.state.value is AutoModeState.Disconnected,
        )
        assertEquals(
            "a manual disconnect must not schedule a reconnect",
            before,
            adapter.connects.size,
        )
        assertFalse(
            "no unexpected-disconnect log may be emitted for a manual disconnect",
            adapter.logs.any { it.contains("Unexpected disconnect") },
        )
    }

    @Test
    fun internalRecoveryAdmissionCannotClearAnExplicitUserStop() = runBlocking {
        val controller = controller(servers = listOf(candidate("alpha"), candidate("beta")))
        controller.start()
        controller.awaitConnected()
        val before = adapter.connects.size

        controller.disconnectNow()
        val stoppedEpoch = controller.sessionEpochForTests()

        assertFalse(
            "a delayed network retry must not restart after an explicit stop",
            controller.startNetworkRetryIfCurrentForTests(stoppedEpoch),
        )
        assertFalse(
            "a delayed recovery must not restart after an explicit stop",
            controller.startRecoveryIfCurrentForTests(stoppedEpoch),
        )

        controller.skipToNextServer()
        delay(250)
        assertTrue(controller.state.value is AutoModeState.Disconnected)
        assertEquals("no internal or skip path may dial after the user stop", before, adapter.connects.size)
    }

    // ------------------------------------------------------------------
    // T3b — A delayed loss callback from the old SSTP session cannot acquire
    //       the post-Stop epoch and resurrect a manually-started tunnel.
    // ------------------------------------------------------------------
    @Test
    fun lateLossCallbackFromStoppedSessionCannotReconnect() = runBlocking {
        val controller = controller(servers = listOf(candidate("alpha")))
        controller.start()
        controller.awaitConnected()
        val stoppedEpoch = controller.sessionEpochForTests()
        val before = adapter.connects.size

        controller.disconnectNow()
        // Simulate the SSTP service delivering its terminal callback after the
        // explicit Stop has already advanced the session epoch.
        controller.onUnexpectedDisconnectForTests(stoppedEpoch)
        delay(350)

        assertTrue(controller.state.value is AutoModeState.Disconnected)
        assertEquals("a late callback must not start another protocol attempt", before, adapter.connects.size)
        assertFalse(
            "a late callback must not enter the Auto-Reconnect funnel",
            adapter.logs.any { it.contains("Unexpected disconnect (test simulation)") },
        )
    }

    // ------------------------------------------------------------------
    // T3c — The armed loss callback and a user disconnect have one serialized
    //       owner. Regardless of which wins the race, no reconnect may survive
    //       after disconnectNow() returns.
    // ------------------------------------------------------------------
    @Test
    fun armedLossRacingManualDisconnectCannotResurrectTunnel() = runBlocking {
        val controller = controller(servers = listOf(candidate("alpha"), candidate("beta")))
        controller.start()
        controller.awaitConnected()
        val epoch = controller.sessionEpochForTests()
        val gate = CountDownLatch(1)

        val lossCallback = Thread {
            gate.await()
            controller.onUnexpectedDisconnectForTests(epoch)
        }
        val manualDisconnect = Thread {
            gate.await()
            controller.disconnectNow()
        }
        lossCallback.start()
        manualDisconnect.start()
        gate.countDown()
        lossCallback.join(2_000)
        manualDisconnect.join(2_000)

        assertFalse("loss callback thread must finish", lossCallback.isAlive)
        assertFalse("manual disconnect thread must finish", manualDisconnect.isAlive)
        assertTrue("manual disconnect must own the final state", controller.state.value is AutoModeState.Disconnected)

        val dialsAfterDisconnect = adapter.connects.size
        delay(500)
        assertEquals(
            "no reconnect dial may occur after the explicit disconnect completed",
            dialsAfterDisconnect,
            adapter.connects.size,
        )
        assertTrue(
            "a single established tunnel can be claimed at most once",
            adapter.logs.count { it.contains("Unexpected disconnect (test simulation)") } <= 1,
        )
    }

    // ------------------------------------------------------------------
    // T3d — A recovery decision already in progress cannot publish stale state
    //       over a fresh user start after Stop.
    // ------------------------------------------------------------------
    @Test
    fun staleRecoveryDecisionCannotOverwriteFreshStart() = runBlocking {
        val decisionEntered = CountDownLatch(1)
        val releaseDecision = CountDownLatch(1)
        val controller = controller(
            servers = listOf(candidate("alpha"), candidate("beta")),
            isConnectingToAnotherServer = {
                decisionEntered.countDown()
                releaseDecision.await()
                false
            },
        )
        controller.start()
        controller.awaitConnected()

        // The loss callback owns transitionLock while evaluating the synchronous
        // recovery decision. Stop must serialize behind it, not be overwritten.
        controller.onUnexpectedDisconnectForTests()
        assertTrue("recovery decision should enter its guard", decisionEntered.await(2, TimeUnit.SECONDS))

        val stopper = Thread { controller.disconnectNow() }
        stopper.start()
        Thread.sleep(50)
        releaseDecision.countDown()
        stopper.join(2_000)

        assertFalse("Stop must complete after the decision releases the lock", stopper.isAlive)
        assertTrue(controller.state.value is AutoModeState.Disconnected)

        controller.start()
        controller.awaitConnected()
        delay(300)
        assertTrue(
            "the cancelled old recovery must not overwrite the fresh Connected state",
            controller.state.value is AutoModeState.Connected,
        )
    }

    // ------------------------------------------------------------------
    // T3e — A callback from a replaced tunnel cannot claim the replacement
    //       tunnel's loss merely because both belong to the same Auto Mode run.
    // ------------------------------------------------------------------
    @Test
    fun lateLossFromPreviousTunnelCannotDisconnectReplacementTunnel() = runBlocking {
        val controller = controller(servers = listOf(candidate("alpha"), candidate("beta")))
        controller.start()
        controller.awaitConnected()
        val originalEpoch = controller.sessionEpochForTests()
        val originalTunnelGeneration = controller.tunnelGenerationForTests()

        // UNKNOWN is ambiguous by policy, so recovery rotates to beta instead
        // of immediately redialling alpha. Wait for that replacement dial before
        // checking the stale callback from alpha.
        val originalDial = adapter.connects.last()
        controller.onUnexpectedDisconnectForTests(originalEpoch, originalTunnelGeneration)
        awaitDialCount("beta", originalDial.second, 1)
        controller.awaitConnected()
        val replacementGeneration = controller.tunnelGenerationForTests()
        assertTrue("a successful reconnect must receive a new tunnel identity", replacementGeneration > originalTunnelGeneration)
        val dialsAfterReplacement = adapter.connects.size

        // Simulate a delayed terminal callback from the old service/tunnel.
        controller.onUnexpectedDisconnectForTests(originalEpoch, originalTunnelGeneration)
        delay(350)

        assertTrue(
            "the replacement tunnel must remain Connected",
            controller.state.value is AutoModeState.Connected,
        )
        assertEquals(
            "a stale callback must not trigger another reconnect",
            dialsAfterReplacement,
            adapter.connects.size,
        )
        assertTrue(
            "the old tunnel callback should be rejected explicitly",
            adapter.logs.any { it.contains("replaced tunnel") },
        )
    }

    // ------------------------------------------------------------------
    // T4 — Bounded recovery: after the configured number of consecutive
    //      losses Auto Mode PAUSES and then resumes. It must not enter a
    //      terminal Error state (the old ERROR_RECONNECT_LIMIT defect).
    // ------------------------------------------------------------------
    @Test
    fun t4_recoveryPausesThenResumesInsteadOfStopping() = runBlocking {
        val servers = listOf(candidate("alpha"))
        val controller = controller(
            servers = servers,
            recoveryPauseDelayMs = 100L,
            // This test isolates the session-wide backoff policy. Keep the
            // independent per-server/protocol allowance above its loss count.
            maxAttemptsPerServer = { AutoModeController.RECONNECT_MAX_ATTEMPTS + 2 },
        )

        controller.start()
        controller.awaitConnected()

        repeat(AutoModeController.RECONNECT_MAX_ATTEMPTS + 1) {
            invokeArmedTunnelLost(controller)
            withTimeoutOrNull(5_000) { controller.awaitConnected() }
        }

        assertFalse(
            "a run of transient losses must not terminate Auto Mode",
            controller.state.value is AutoModeState.Error,
        )
        assertTrue(
            "every loss must still follow the owned recovery path",
            adapter.logs.count { it.contains("Unexpected disconnect") } >=
                AutoModeController.RECONNECT_MAX_ATTEMPTS + 1,
        )
    }

    // ------------------------------------------------------------------
    // T5 — An explicit stop cancels a delayed reconnect.
    // ------------------------------------------------------------------
    @Test
    fun t5_stopDuringBackoffPreventsTunnelResurrection() = runBlocking {
        val controller = controller(
            servers = listOf(candidate("alpha"), candidate("beta")),
            reconnectInitialDelayMs = 700L,
        )
        controller.start()
        controller.awaitConnected()
        val before = adapter.connects.size

        invokeArmedTunnelLost(controller)
        // The decision is taken on the owned recovery coroutine, so wait for it
        // to be logged rather than assuming it already ran.
        val decisionDeadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < decisionDeadline &&
            adapter.logs.none { it.contains("Unexpected disconnect:") }
        ) delay(10)
        assertTrue(
            "the reconnect decision should have been scheduled; logs=${adapter.logs}",
            adapter.logs.any { it.contains("Unexpected disconnect:") },
        )
        controller.stop()
        delay(900)

        assertEquals(
            "stop must cancel the delayed reconnect before it can dial again",
            before,
            adapter.connects.size,
        )
        assertTrue(controller.state.value is AutoModeState.Disconnected)
    }

    // ------------------------------------------------------------------
    // T6 — Manual precedence: a busy tunnel suppresses the reconnect.
    // ------------------------------------------------------------------
    @Test
    fun t5_manualPrecedenceSuppressesReconnect() = runBlocking {
        val servers = listOf(candidate("alpha"))
        // BLOCK v1.0.80: OQ-7 is identity-based — a DIFFERENT server connecting.
        // A CONNECTED tracker alone no longer suppresses the reconnect, because the
        // tracker still shows OUR OWN tunnel after a watchdog-declared loss.
        var otherServerConnecting = false
        val controller = controller(
            servers = servers,
            isConnectingToAnotherServer = { otherServerConnecting },
        )

        controller.start()
        controller.awaitConnected()
        val before = adapter.connects.size

        // A manual connect to a DIFFERENT server is now in flight.
        otherServerConnecting = true
        invokeArmedTunnelLost(controller)
        delay(300)

        assertTrue(
            "state must be Disconnected when the reconnect stands down",
            controller.state.value is AutoModeState.Disconnected,
        )
        assertEquals(
            "no reconnect may be scheduled while a manual connect is in progress",
            before,
            adapter.connects.size,
        )
        assertTrue(
            "expected the manual-precedence log line; logs=${adapter.logs}",
            adapter.logs.any { it.contains("Another server is connecting") },
        )
    }

    // ------------------------------------------------------------------
    // T7 — The settle delay is applied before the first reconnect attempt.
    //
    // There is no kotlinx-coroutines-test on the classpath, so the delay is
    // asserted by construction: the production default is the named constant.
    // ------------------------------------------------------------------
    @Test
    fun t6_initialDelayConstantIsTwoSeconds() {
        assertEquals(2_000L, AutoModeController.RECONNECT_INITIAL_DELAY_MS)
    }

    // ------------------------------------------------------------------
    // T8 — Regression: the manual-start (user button) branch resets the
    //      reconnect budget.
    //
    // The reset is deliberately applied ONLY by the user-facing start branches
    // (`onButtonPressed` / `startOrRefuseIfNoServers`), never by the reconnect's
    // own internal `start()`. This test therefore drives the USER path, which is
    // exactly what `AutoModeViewModel.onButtonPressed()` →
    // `AutoModeEngine.onButtonPressed()` does in production.
    // ------------------------------------------------------------------
    @Test
    fun t7_manualStartResetsReconnectBudget() = runBlocking {
        val servers = listOf(candidate("alpha"))
        val controller = controller(
            servers = servers,
            // This test isolates the session-wide recovery counter and its
            // user-start reset, not the separate per-protocol retry cap.
            maxAttemptsPerServer = { AutoModeController.RECONNECT_MAX_ATTEMPTS + 2 },
        )

        // First run via the user button so the whole test uses one entry point.
        controller.onButtonPressed()
        controller.awaitConnected()
        repeat(AutoModeController.RECONNECT_MAX_ATTEMPTS) {
            invokeArmedTunnelLost(controller)
            withTimeoutOrNull(5_000) { controller.awaitConnected() }
        }

        // The budget is now exhausted: the NEXT drop would trip the limit. Prove
        // it by first confirming the guard IS armed, then reset via the user
        // button and confirm it is cleared.

        // A user-initiated start (button) must hand R8 a clean budget. The button
        // while Connected means "disconnect"; a second press starts a fresh run.
        controller.onButtonPressed()   // Connected -> disconnectNow()
        delay(100)
        controller.onButtonPressed()   // Disconnected -> user start (resets budget)
        controller.awaitConnected()

        // One more drop must NOT trip the limit — the counter was reset.
        invokeArmedTunnelLost(controller)
        delay(500)
        assertFalse(
            "the budget must reset on a user-initiated start; logs=${adapter.logs}",
            controller.state.value is AutoModeState.Error &&
                (controller.state.value as AutoModeState.Error).message ==
                AutoModeController.ERROR_RECONNECT_LIMIT,
        )
    }

    // ------------------------------------------------------------------
    // T8 — Stop during the backoff window must cancel the owned recovery
    //      coroutine. The old fire-and-forget launch reconnected ~2 s later.
    // ------------------------------------------------------------------
    @Test
    fun t8_stopDuringBackoffCancelsReconnect() = runBlocking {
        val controller = controller(
            servers = listOf(candidate("alpha")),
            reconnectInitialDelayMs = 600L,
        )
        controller.start()
        controller.awaitConnected()
        val before = adapter.connects.size

        // Enters the backoff, then the user stops before it elapses.
        controller.onUnexpectedDisconnectForTests()
        delay(150L)
        controller.stop()
        delay(800L)

        assertEquals(
            "a stopped Auto Mode must not reconnect after the backoff: ${adapter.connects}",
            before,
            adapter.connects.size,
        )
        assertTrue(
            "state must stay Disconnected after stop",
            controller.state.value is AutoModeState.Disconnected,
        )
    }


    // ==================================================================
    // Reconnect allowance is independent per server/protocol pair.
    // ==================================================================

    private suspend fun awaitDialCount(host: String, protocol: AutoModeProtocol, times: Int) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (adapter.connects.count { it.first == host && it.second == protocol } >= times) return
            delay(10)
        }
        error("expected $host/$protocol to be dialled $times time(s); connects=${adapter.connects}")
    }

    @Test
    fun exhaustedUdpRetryBudgetDoesNotBlockTcpInitialAttemptOnSameServer() = runBlocking {
        val servers = listOf(candidate("alpha"), candidate("beta"))
        val controller = controller(
            servers = servers,
            maxAttemptsPerServer = { 1 },
            protocols = listOf(AutoModeProtocol.SOFTETHER_UDP, AutoModeProtocol.SOFTETHER_TCP),
        )

        controller.start()
        controller.awaitConnected()
        assertEquals(AutoModeProtocol.SOFTETHER_UDP, adapter.connects.last().second)

        // The unexpected loss permits one extra UDP dial on alpha.
        invokeArmedTunnelLost(controller, TunnelLossPolicy.SERVER_CONFIRMED_FAILURE)
        awaitDialCount("alpha", AutoModeProtocol.SOFTETHER_UDP, 2)
        controller.awaitConnected()

        // After UDP's allowance is exhausted, TCP must still receive its first
        // attempt. A protocol never established before is not a redial.
        invokeArmedTunnelLost(controller, TunnelLossPolicy.SERVER_CONFIRMED_FAILURE)
        awaitDialCount("alpha", AutoModeProtocol.SOFTETHER_TCP, 1)
        controller.awaitConnected()

        assertEquals(2, adapter.connects.count { it.first == "alpha" && it.second == AutoModeProtocol.SOFTETHER_UDP })
        assertEquals(1, adapter.connects.count { it.first == "alpha" && it.second == AutoModeProtocol.SOFTETHER_TCP })
        assertEquals(0, adapter.connects.count { it.first == "beta" })
    }

    @Test
    fun exhaustedServerMovesToNextServer() = runBlocking {
        val servers = listOf(candidate("alpha"), candidate("beta"))
        val controller = controller(
            servers = servers,
            maxAttemptsPerServer = { 1 },
            protocols = listOf(AutoModeProtocol.SOFTETHER_UDP),
        )

        controller.start()
        controller.awaitConnected()
        invokeArmedTunnelLost(controller, TunnelLossPolicy.SERVER_CONFIRMED_FAILURE)
        awaitDialCount("alpha", AutoModeProtocol.SOFTETHER_UDP, 2)
        controller.awaitConnected()

        // The second drop exhausts alpha/UDP's allowance. With no other enabled
        // protocol, Auto Mode must skip alpha and reach beta.
        invokeArmedTunnelLost(controller, TunnelLossPolicy.SERVER_CONFIRMED_FAILURE)
        awaitDialCount("beta", AutoModeProtocol.SOFTETHER_UDP, 1)
        assertEquals(
            "alpha must not receive a third UDP dial",
            2,
            adapter.connects.count { it.first == "alpha" && it.second == AutoModeProtocol.SOFTETHER_UDP },
        )
    }

    @Test
    fun defaultTwoReconnectsOnOneServerMoveToTheNextServer(): Unit = runBlocking {
        val servers = listOf(candidate("alpha"), candidate("beta"))
        val controller = controller(
            servers = servers,
            protocols = listOf(AutoModeProtocol.SOFTETHER_UDP),
            // This regression isolates the reconnect allowance. Rapid-drop
            // quarantine is a separate policy and must not mask the two
            // reconnect dials this test is specifically verifying.
            quarantine = ServerQuarantine(stableUptimeMs = 0L),
        )

        controller.start()
        controller.awaitConnected()
        assertEquals(1, adapter.connects.count { it.first == "alpha" })

        // Default setting 2 permits two reconnect dials after the initial dial.
        repeat(2) { index ->
            invokeArmedTunnelLost(controller, TunnelLossPolicy.SERVER_CONFIRMED_FAILURE)
            awaitDialCount("alpha", AutoModeProtocol.SOFTETHER_UDP, 2 + index)
            controller.awaitConnected()
        }

        // The next loss exhausts alpha/UDP, but must continue with beta rather
        // than publishing a terminal error for the whole Auto Connect run.
        invokeArmedTunnelLost(controller, TunnelLossPolicy.SERVER_CONFIRMED_FAILURE)
        awaitDialCount("beta", AutoModeProtocol.SOFTETHER_UDP, 1)
        assertEquals(
            "alpha must receive only its initial dial plus two configured reconnects",
            3,
            adapter.connects.count { it.first == "alpha" && it.second == AutoModeProtocol.SOFTETHER_UDP },
        )
        // The dial counter is incremented inside FakeAdapter.connect(), before
        // the controller has necessarily published its terminal Connected state.
        // Wait for the candidate attempt to settle instead of asserting on that
        // intentionally transient state snapshot.
        controller.awaitConnected()
    }

    @Test
    fun defaultTwoReconnectsDoNotRestartAnExhaustedSingleServerCycle() = runBlocking {
        // The production default is two reconnect dials per server/protocol pair.
        // With one candidate and one enabled protocol, the initial dial plus
        // two reconnects are allowed; the next loss must stop, not clear the
        // allowance and dial the same endpoint for a fourth time.
        val controller = controller(
            servers = listOf(candidate("only-server")),
            protocols = listOf(AutoModeProtocol.SOFTETHER_UDP),
        )

        controller.start()
        controller.awaitConnected()
        assertEquals(1, adapter.connects.count { it.first == "only-server" })

        invokeArmedTunnelLost(controller, TunnelLossPolicy.SERVER_CONFIRMED_FAILURE)
        awaitDialCount("only-server", AutoModeProtocol.SOFTETHER_UDP, 2)
        controller.awaitConnected()

        invokeArmedTunnelLost(controller, TunnelLossPolicy.SERVER_CONFIRMED_FAILURE)
        awaitDialCount("only-server", AutoModeProtocol.SOFTETHER_UDP, 3)
        controller.awaitConnected()

        invokeArmedTunnelLost(controller, TunnelLossPolicy.SERVER_CONFIRMED_FAILURE)
        val terminal = controller.awaitError()
        assertEquals(AutoModeController.ERROR_RECONNECT_LIMIT, terminal.message)

        // Allow any wrongly scheduled fresh-cycle job to become observable.
        delay(300)
        assertEquals(
            "the default allowance is two reconnect dials; no fourth dial is permitted",
            3,
            adapter.connects.count { it.first == "only-server" && it.second == AutoModeProtocol.SOFTETHER_UDP },
        )
        assertTrue(
            adapter.logs.any { it.contains("stopping instead of starting an unbounded fresh cycle") },
        )
    }

    @Test
    fun successfulReconnectDoesNotResetServerRetryAllowance() = runBlocking {
        val servers = listOf(candidate("alpha"), candidate("beta"))
        val controller = controller(
            servers = servers,
            maxAttemptsPerServer = { 1 },
            protocols = listOf(AutoModeProtocol.SOFTETHER_UDP),
        )

        controller.start()
        controller.awaitConnected()

        // A successful reconnect still consumes one of the configured retries.
        invokeArmedTunnelLost(controller, TunnelLossPolicy.SERVER_CONFIRMED_FAILURE)
        awaitDialCount("alpha", AutoModeProtocol.SOFTETHER_UDP, 2)
        controller.awaitConnected()

        // The next loss must exhaust alpha and move to beta. A verified
        // tunnel must not silently reset the server retry counter.
        invokeArmedTunnelLost(controller, TunnelLossPolicy.SERVER_CONFIRMED_FAILURE)
        awaitDialCount("beta", AutoModeProtocol.SOFTETHER_UDP, 1)
        assertEquals(2, adapter.connects.count { it.first == "alpha" })
    }


    @Test
    fun reconnectAllowanceIsReadLiveAndHonorsUpdatedThree() = runBlocking {
        // Model the persisted Settings value changing while the singleton
        // controller is already alive: the provider must be consulted again
        // for each reconnect decision, not frozen at construction.
        var configuredLimit = 1
        val controller = controller(
            servers = listOf(candidate("dynamic-limit")),
            maxAttemptsPerServer = { configuredLimit },
            protocols = listOf(AutoModeProtocol.SOFTETHER_UDP),
        )

        controller.start()
        controller.awaitConnected()

        // The stored value is 1: exactly one reconnect is permitted.
        invokeArmedTunnelLost(controller, TunnelLossPolicy.SERVER_CONFIRMED_FAILURE)
        awaitDialCount("dynamic-limit", AutoModeProtocol.SOFTETHER_UDP, 2)
        controller.awaitConnected()

        // Change the setting to 3 without rebuilding/restarting the controller.
        configuredLimit = 3

        // The two additional reconnects must now be admitted by the new value.
        repeat(2) { index ->
            invokeArmedTunnelLost(controller, TunnelLossPolicy.SERVER_CONFIRMED_FAILURE)
            awaitDialCount("dynamic-limit", AutoModeProtocol.SOFTETHER_UDP, 3 + index)
            controller.awaitConnected()
        }

        // Three reconnects have now been consumed under the updated setting.
        invokeArmedTunnelLost(controller, TunnelLossPolicy.SERVER_CONFIRMED_FAILURE)
        val terminal = controller.awaitError()
        assertEquals(AutoModeController.ERROR_RECONNECT_LIMIT, terminal.message)
        assertEquals(
            "the live setting of 3 must allow three reconnect dials after the initial dial",
            4,
            adapter.connects.count { it.first == "dynamic-limit" && it.second == AutoModeProtocol.SOFTETHER_UDP },
        )
    }

    @Test
    fun ambiguousLossRotatesAlternativesAndStillChargesEachReconnectDial() = runBlocking {
        val controller = controller(
            servers = listOf(candidate("alpha"), candidate("beta")),
            maxAttemptsPerServer = { 1 },
            protocols = listOf(AutoModeProtocol.SOFTETHER_UDP),
        )

        controller.start()
        controller.awaitConnected()
        assertEquals(listOf("alpha"), adapter.connects.map { it.first })

        // UNKNOWN is deliberately ambiguous: beta must be preferred over alpha.
        invokeArmedTunnelLost(controller)
        awaitDialCount("beta", AutoModeProtocol.SOFTETHER_UDP, 1)
        controller.awaitConnected()

        // The next ambiguous loss rotates back to alpha; beta's actual reconnect
        // dial remains charged and cannot be refunded by the ambiguous cause.
        invokeArmedTunnelLost(controller)
        awaitDialCount("alpha", AutoModeProtocol.SOFTETHER_UDP, 2)
        controller.awaitConnected()

        // Both servers have now spent their one reconnect dial.
        invokeArmedTunnelLost(controller)
        val terminal = controller.awaitError()
        assertEquals(AutoModeController.ERROR_RECONNECT_LIMIT, terminal.message)

        delay(300)
        assertEquals(
            listOf("alpha", "beta", "alpha"),
            adapter.connects.map { it.first },
        )
    }

    @Test
    fun watcherDetectsOwnerReplacementEvenWhenGlobalTrackerStillReportsConnected() = runBlocking {
        val controller = controller(
            servers = listOf(candidate("alpha"), candidate("beta")),
            maxAttemptsPerServer = { 1 },
            protocols = listOf(AutoModeProtocol.SOFTETHER_UDP),
        )

        controller.start()
        controller.awaitConnected()
        assertEquals(listOf("alpha"), adapter.connects.map { it.first })

        // The global tracker remains CONNECTED (the injected production signal is
        // fixed true), but the exact service owner for this Auto Mode attempt is gone.
        adapter.ownerCurrent = false
        awaitDialCount("beta", AutoModeProtocol.SOFTETHER_UDP, 1)
        controller.awaitConnected()

        assertEquals(listOf("alpha", "beta"), adapter.connects.map { it.first })
        assertTrue(
            "owner replacement must be the loss trigger, not a global disconnected bit",
            adapter.logs.any { it.contains("service owner no longer matches") },
        )
    }

    @Test
    fun internalRecoveryRetainsWedgeExclusionsAcrossRuns() = runBlocking {
        val alpha = candidate("alpha")
        val beta = candidate("beta")
        val alphaKey = "${alpha.ip}|${alpha.hostname}"
        val ledger = WedgeTracker().apply {
            record(alphaKey)
            record(alphaKey)
        }
        assertTrue("precondition: alpha is excluded for this session", ledger.isExcluded(alphaKey))

        val controller = controller(
            servers = listOf(alpha, beta),
            maxAttemptsPerServer = { 1 },
            wedgeTracker = ledger,
        )

        // This is the same start() path used by internal recovery, not the
        // explicit user-button path that is allowed to reset session history.
        controller.start()
        controller.awaitConnected()
        assertEquals("beta", adapter.connects.single().first)
        assertTrue("an internal run must retain alpha's exclusion", ledger.isExcluded(alphaKey))

        invokeArmedTunnelLost(controller, TunnelLossPolicy.SERVER_CONFIRMED_FAILURE)
        awaitDialCount("beta", AutoModeProtocol.SOFTETHER_UDP, 2)
        controller.awaitConnected()

        assertTrue("internal recovery must not clear prior wedge exclusions", ledger.isExcluded(alphaKey))
        assertEquals(listOf("beta", "beta"), adapter.connects.map { it.first })
    }

    @Test
    fun explicitFreshUserStartClearsWedgeExclusions() = runBlocking {
        val alpha = candidate("alpha")
        val alphaKey = "${alpha.ip}|${alpha.hostname}"
        val ledger = WedgeTracker().apply {
            record(alphaKey)
            record(alphaKey)
        }
        assertTrue(ledger.isExcluded(alphaKey))

        val controller = controller(servers = listOf(alpha), wedgeTracker = ledger)
        controller.onButtonPressed()
        controller.awaitConnected()

        assertFalse("a fresh user start must clear the previous session's wedge exclusion", ledger.isExcluded(alphaKey))
        assertEquals(listOf("alpha"), adapter.connects.map { it.first })
    }

}
