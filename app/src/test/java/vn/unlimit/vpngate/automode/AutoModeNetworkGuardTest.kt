package vn.unlimit.vpngate.automode

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.0.42 (§1.6.35 / F2) — T-NEW-39.
 *
 * Pins the network guard: an offline AutoConnect must stop with
 * [AutoModeController.ERROR_NO_NETWORK] **before** any server is dialled and
 * before any wedge is recorded.
 *
 * Why this matters (the finding this closes): without the guard, an offline run
 * walked the whole list, marked every server `TIMED_OUT`, and handed each one a
 * [WedgeTracker] strike. Two such runs excluded every healthy server for the
 * rest of the process, so the next online press had nothing left to dial.
 *
 * The controller takes `isNetworkAvailable` as a lambda, so these tests need no
 * Android runtime.
 */
class AutoModeNetworkGuardTest {

    private class RecordingAdapter : AutoModeController.ConnectionAdapter {
        val logs = mutableListOf<String>()
        val connects = mutableListOf<Pair<String?, AutoModeProtocol>>()
        val failing = mutableSetOf<String>()
        var throwOnProtocol: AutoModeProtocol? = null
        var returnNativeBusyOnFirstOutcome = false
        var onNativeSlotRelease: (() -> Boolean)? = null

        /** Fired with the running connect count, so a test can flip state mid-run. */
        var onConnect: ((Int) -> Unit)? = null

        /** Optional exact verdict hook for deterministic post-wait race tests. */
        var onArmedOutcome: (() -> AutoModeController.AttemptOutcome)? = null
        var armedOutcomeCalls = 0

        override suspend fun connect(candidate: AutoModeCandidate, protocol: AutoModeProtocol) {
            connects += candidate.hostname to protocol
            logs += "connect:${candidate.hostname}"
            onConnect?.invoke(connects.size)
            if (protocol == throwOnProtocol) throw IllegalStateException("synthetic local launch failure")
        }

        /** Optional teardown gate for Stop-vs-network-loss race tests. */
        var onDisconnect: (() -> Unit)? = null

        override suspend fun disconnect() {
            logs += "disconnect"
            onDisconnect?.invoke()
        }

        override suspend fun awaitTunnel(protocol: AutoModeProtocol, timeoutMs: Long): Boolean {
            val host = logs.lastOrNull { it.startsWith("connect:") }
                ?.removePrefix("connect:") ?: return false
            return host !in failing
        }

        /** Optional gate used to model a connection wait interrupted by offline state. */
        var awaitUntilOnline: (() -> Boolean)? = null

        override suspend fun awaitArmedOutcome(
            protocol: AutoModeProtocol,
            timeoutMs: Long,
        ): AutoModeController.AttemptOutcome {
            armedOutcomeCalls++
            if (returnNativeBusyOnFirstOutcome && connects.size == 1) {
                return AutoModeController.AttemptOutcome.NATIVE_BUSY
            }
            onArmedOutcome?.let { return it() }
            val online = awaitUntilOnline
            if (online != null) {
                val deadline = System.nanoTime() + timeoutMs * 1_000_000
                while (online() && System.nanoTime() < deadline) delay(10)
                return AutoModeController.AttemptOutcome.TIMED_OUT
            }
            return if (awaitTunnel(protocol, timeoutMs)) {
                AutoModeController.AttemptOutcome.TUNNEL_UP
            } else {
                AutoModeController.AttemptOutcome.TIMED_OUT
            }
        }

        override suspend fun awaitNativeSlotRelease(timeoutMs: Long): Boolean =
            onNativeSlotRelease?.invoke() ?: true

        override fun log(message: String) {
            logs += message
        }
    }

    private fun server(host: String) = AutoModeCandidate(
        hostname = host,
        ip = "10.0.0.${host.filter { it.isDigit() }.ifEmpty { "0" }}",
        speed = 10_000_000,
        ping = 50,
        sessions = 100,
        score = 1000,
        sources = 2,
        seTcpPort = 443,
        seUdpPort = 0,
        seUdpSupported = true,
        openVpnTcpPort = 0,
        openVpnUdpPort = 0,
        l2tpSupported = false,
        sstpSupported = false,
    )

    private fun controller(
        scope: CoroutineScope,
        adapter: RecordingAdapter,
        servers: List<AutoModeCandidate>,
        isNetworkAvailable: () -> Boolean,
        autoReconnectEnabled: () -> Boolean = { true },
        wedgeTracker: WedgeTracker = WedgeTracker(),
    ) = AutoModeController(
        scope = scope,
        maxAttemptsPerServer = { 2 },
        adapter = adapter,
        protocolPriorityProvider = { listOf(AutoModeProtocol.SOFTETHER_UDP) },
        serverProvider = { servers },
        attemptTimeoutMsProvider = { 300L },
        isNetworkAvailable = isNetworkAvailable,
        autoReconnectEnabled = autoReconnectEnabled,
        wedgeTracker = wedgeTracker,
    )

    private suspend fun AutoModeController.awaitTerminal(timeoutMs: Long = 10_000): AutoModeState {
        val reached = withTimeoutOrNull(timeoutMs) {
            var result: AutoModeState? = null
            while (result == null) {
                val s = state.value
                if ((s is AutoModeState.Connected || s is AutoModeState.Error) && !isRunning) {
                    result = s
                } else {
                    delay(25)
                }
            }
            result
        }
        return reached ?: error(
            "controller did not reach a terminal state within ${timeoutMs}ms; last=${state.value}",
        )
    }

    // ── T-NEW-39a ────────────────────────────────────────────────────────────
    @Test
    fun offlineRunStopsBeforeAnyAttempt() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val adapter = RecordingAdapter()
        val servers = listOf(server("s1"), server("s2"), server("s3"))
        val c = controller(scope, adapter, servers, isNetworkAvailable = { false })

        c.start()
        val terminal = c.awaitTerminal()

        assertTrue("expected an Error terminal, got $terminal", terminal is AutoModeState.Error)
        assertEquals(
            AutoModeController.ERROR_NO_NETWORK,
            (terminal as AutoModeState.Error).message,
        )
        assertEquals("no server may be dialled while offline", emptyList<Any>(), adapter.connects)
        assertTrue(
            "the run must say why it stopped: ${adapter.logs}",
            adapter.logs.any { it.contains("No network available; stopping before any attempt") },
        )
    }

    @Test
    fun localConnectingStatePublicationDoesNotConsumeProtocolDialTimeout() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val adapter = RecordingAdapter()
        val candidate = server("s1")
        val wedges = WedgeTracker()
        val c = controller(
            scope = scope,
            adapter = adapter,
            servers = listOf(candidate),
            isNetworkAvailable = { true },
            wedgeTracker = wedges,
        )
        // Simulate a slow synchronous UI/notification observer. This is local
        // preparation before connect(), not time spent attempting the endpoint.
        c.onStateChange = { state ->
            if (state is AutoModeState.Connecting) Thread.sleep(450)
        }

        c.start()
        val terminal = c.awaitTerminal()

        assertTrue("expected the server to connect after local setup delay, got $terminal", terminal is AutoModeState.Connected)
        assertEquals("the endpoint must actually be dialled", 1, adapter.connects.size)
        assertEquals("pre-dial UI delay must not create a server wedge", 0, c.wedgeCountFor(candidate))
        scope.cancel()
    }

    @Test
    fun lateNonCooperativeConnectFromStoppedRunCannotOverwriteNewConnectedRun() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val adapter = RecordingAdapter()
        val firstConnectEntered = CountDownLatch(1)
        val releaseFirstConnect = CountDownLatch(1)
        adapter.onConnect = { count ->
            if (count == 1) {
                firstConnectEntered.countDown()
                check(releaseFirstConnect.await(5, TimeUnit.SECONDS)) {
                    "test did not release the stale connect call"
                }
            }
        }
        val candidate = server("s1")
        val c = AutoModeController(
            scope = scope,
            maxAttemptsPerServer = { 2 },
            adapter = adapter,
            protocolPriorityProvider = { listOf(AutoModeProtocol.SOFTETHER_UDP) },
            serverProvider = { listOf(candidate) },
            attemptTimeoutMsProvider = { 10_000L },
            isNetworkAvailable = { true },
        )

        c.start()
        assertTrue(
            "the first run must enter connect before Stop",
            firstConnectEntered.await(3, TimeUnit.SECONDS),
        )
        val staleRunJob = c.job ?: error("first run job was not published")

        c.stop()
        c.start()
        val currentRunJob = c.job ?: error("replacement run job was not published")
        assertFalse("Stop + Start must publish a distinct run job", staleRunJob === currentRunJob)

        val terminal = c.awaitTerminal(timeoutMs = 5_000)
        assertTrue("replacement run should connect, got $terminal", terminal is AutoModeState.Connected)
        releaseFirstConnect.countDown()
        staleRunJob.join()

        assertTrue(
            "late completion from the stopped run must not replace the newer Connected state",
            c.state.value is AutoModeState.Connected,
        )
        assertTrue(
            "late completion from the stopped run must not clear the replacement run handle",
            c.job === currentRunJob,
        )
        assertEquals("the stale connect must not advance to tunnel waiting", 1, adapter.armedOutcomeCalls)
        scope.cancel()
    }

    @Test
    fun userStopDuringNetworkLossTeardownRemainsTerminalAndDoesNotArmRetry() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val adapter = RecordingAdapter()
        val disconnectEntered = CountDownLatch(1)
        val releaseDisconnect = CountDownLatch(1)
        adapter.onDisconnect = {
            disconnectEntered.countDown()
            check(releaseDisconnect.await(3, TimeUnit.SECONDS)) {
                "test did not release the network-loss teardown gate"
            }
        }
        val online = java.util.concurrent.atomic.AtomicBoolean(true)
        adapter.awaitUntilOnline = { online.get() }
        val c = controller(
            scope = scope,
            adapter = adapter,
            servers = listOf(server("s1")),
            isNetworkAvailable = { online.get() },
        )

        c.start()
        delay(100)
        online.set(false)

        assertTrue(
            "the run must enter its non-cancellable teardown before Stop is issued",
            disconnectEntered.await(3, TimeUnit.SECONDS),
        )
        c.stop()
        releaseDisconnect.countDown()

        withTimeoutOrNull(3_000) {
            while (c.isRunning) delay(10)
        }

        assertEquals(
            "the user's Stop state must survive the late network-loss teardown",
            AutoModeState.Disconnected,
            c.state.value,
        )
        assertFalse("the stopped run must not be resurrected", c.isRunning)
        assertEquals(
            "a stale network-loss handler must not arm a retry after Stop",
            null,
            c.networkRetryJobForTests(),
        )
        assertEquals("only the in-flight attempt may have been dialled", 1, adapter.connects.size)
        scope.cancel()
    }

    @Test
    fun networkLossDuringNativeSlotWaitStopsBeforeRecoveryDial() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val adapter = RecordingAdapter()
        adapter.returnNativeBusyOnFirstOutcome = true
        var online = true
        adapter.onNativeSlotRelease = {
            online = false
            true
        }
        val candidate = server("s1")
        val c = controller(
            scope = scope,
            adapter = adapter,
            servers = listOf(candidate),
            isNetworkAvailable = { online },
            autoReconnectEnabled = { false },
        )

        c.start()
        val terminal = c.awaitTerminal()

        assertTrue("expected no-network terminal, got $terminal", terminal is AutoModeState.Error)
        assertEquals(AutoModeController.ERROR_NO_NETWORK, (terminal as AutoModeState.Error).message)
        assertEquals(
            "network loss during slot wait must prevent the recovery dial",
            1,
            adapter.connects.size,
        )
        scope.cancel()
    }

    // A local exception advances to the next protocol. That transition must
    // still honour a physical network loss detected after the failed dial.
    @Test
    fun networkLossAfterConnectExceptionStopsBeforeNextProtocol() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val adapter = RecordingAdapter()
        adapter.throwOnProtocol = AutoModeProtocol.SOFTETHER_UDP
        var online = true
        adapter.onConnect = { online = false }
        val candidate = server("s1")
        val c = AutoModeController(
            scope = scope,
            maxAttemptsPerServer = { 2 },
            adapter = adapter,
            protocolPriorityProvider = {
                listOf(AutoModeProtocol.SOFTETHER_UDP, AutoModeProtocol.SOFTETHER_TCP)
            },
            serverProvider = { listOf(candidate) },
            attemptTimeoutMsProvider = { 300L },
            isNetworkAvailable = { online },
            wedgeTracker = WedgeTracker(),
        )

        c.start()
        val terminal = c.awaitTerminal()

        assertTrue("expected no-network terminal, got $terminal", terminal is AutoModeState.Error)
        assertEquals(AutoModeController.ERROR_NO_NETWORK, (terminal as AutoModeState.Error).message)
        assertEquals(
            "the second protocol must not be dialled after the first throws while offline",
            listOf(AutoModeProtocol.SOFTETHER_UDP),
            adapter.connects.map { it.second },
        )
        assertEquals("local exception + network loss must not wedge the server", 0, c.wedgeCountFor(candidate))
        scope.cancel()
    }

    // ── T-NEW-39b ────────────────────────────────────────────────────────────
    @Test
    fun offlineRunRecordsNoWedge() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val adapter = RecordingAdapter()
        val servers = listOf(server("s1"), server("s2"), server("s3"))
        val c = controller(scope, adapter, servers, isNetworkAvailable = { false })

        c.start()
        c.awaitTerminal()

        for (s in servers) {
            assertEquals(
                "an offline run must not blame ${s.hostname}",
                0,
                c.wedgeCountFor(s),
            )
        }
    }

    // ── T-NEW-39c ────────────────────────────────────────────────────────────
    @Test
    fun onlineRunStillDialsAndConnects() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val adapter = RecordingAdapter()
        val c = controller(
            scope,
            adapter,
            listOf(server("s1"), server("s2")),
            isNetworkAvailable = { true },
        )

        c.start()
        val terminal = c.awaitTerminal()

        assertTrue("expected Connected, got $terminal", terminal is AutoModeState.Connected)
        assertEquals("s1", (terminal as AutoModeState.Connected).hostname)
        assertFalse("the guard must not block an online run", adapter.connects.isEmpty())
    }

    // ── T-NEW-39d ────────────────────────────────────────────────────────────
    @Test
    fun networkLossMidRunStopsBeforeTheNextServer() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val adapter = RecordingAdapter()
        val servers = listOf(server("s1"), server("s2"), server("s3"))
        // s1 fails, so the run reaches for s2 — but the network is gone by then.
        adapter.failing += "s1"
        var online = true
        adapter.onConnect = { count -> if (count == 1) online = false }
        val c = controller(scope, adapter, servers, isNetworkAvailable = { online })

        c.start()
        val terminal = c.awaitTerminal()

        assertTrue("expected an Error terminal, got $terminal", terminal is AutoModeState.Error)
        assertEquals(
            AutoModeController.ERROR_NO_NETWORK,
            (terminal as AutoModeState.Error).message,
        )
        assertEquals(
            "the run must stop after the attempt in flight, not walk the rest of the list",
            1,
            adapter.connects.size,
        )
        assertTrue(
            "the mid-run stop must be distinguishable in the log: ${adapter.logs}",
            adapter.logs.any { it.contains("Physical internet lost during protocol attempt") || it.contains("Network lost; stopping before the next attempt") },
        )
    }

    // Regression: losing the uplink while one server is still being dialled
    // must interrupt the run before it is classified as a server timeout.
    @Test
    fun networkLossDuringInFlightAttemptStopsWithoutWedge() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val adapter = RecordingAdapter()
        val servers = listOf(server("s1"), server("s2"))
        var online = true
        adapter.awaitUntilOnline = { online }
        val c = controller(scope, adapter, servers, isNetworkAvailable = { online })

        c.start()
        delay(100)
        online = false

        val terminal = c.awaitTerminal()
        assertTrue("expected no-network error, got $terminal", terminal is AutoModeState.Error)
        assertEquals(AutoModeController.ERROR_NO_NETWORK, (terminal as AutoModeState.Error).message)
        assertEquals("the in-flight attempt must be the only dial", 1, adapter.connects.size)
        assertEquals("connectivity loss must not penalize the server", 0, c.wedgeCountFor(servers.first()))
        assertTrue(
            "the log must identify a mid-attempt network loss: ${adapter.logs}",
            adapter.logs.any { it.contains("during protocol attempt") },
        )
    }
    // A tunnel-up verdict and physical network loss can occur in the same
    // scheduling window. The controller must re-check connectivity after the
    // adapter returns and must not publish Connected from that stale verdict.
    @Test
    fun networkLossImmediatelyBeforeTunnelUpVerdictPreventsConnectedPublication() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val adapter = RecordingAdapter()
        var online = true
        adapter.onArmedOutcome = {
            online = false
            AutoModeController.AttemptOutcome.TUNNEL_UP
        }
        val candidate = server("s1")
        val c = controller(
            scope = scope,
            adapter = adapter,
            servers = listOf(candidate),
            isNetworkAvailable = { online },
            autoReconnectEnabled = { false },
        )

        c.start()
        val terminal = c.awaitTerminal()

        assertTrue("network loss must win over a simultaneous tunnel-up verdict: $terminal", terminal is AutoModeState.Error)
        assertEquals(AutoModeController.ERROR_NO_NETWORK, (terminal as AutoModeState.Error).message)
        assertEquals("only the in-flight server may be dialled", 1, adapter.connects.size)
        assertEquals("a network race must not penalize the server", 0, c.wedgeCountFor(candidate))
        scope.cancel()
    }

    @Test
    fun staleConnectivityRetryCannotResurrectAUserStoppedSession() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val adapter = RecordingAdapter()
        val c = controller(
            scope,
            adapter,
            listOf(server("s1")),
            isNetworkAvailable = { true },
        )
        val retryEpoch = c.sessionEpochForTests()

        // stop() advances the session epoch while holding the same transition
        // lock used by retry admission.
        c.stop()

        assertFalse(
            "a retry from the pre-stop epoch must be rejected atomically",
            c.startNetworkRetryIfCurrentForTests(retryEpoch),
        )
        assertFalse(
            "a delayed recovery from the pre-stop epoch must also be rejected atomically",
            c.startRecoveryIfCurrentForTests(retryEpoch),
        )
        assertFalse("stale retry must not launch a run", c.isRunning)
        assertTrue("stale retry must not dial any server", adapter.connects.isEmpty())
        scope.cancel()
    }

    @Test
    fun networkLossRetryMustRetainTheEpochOfTheRunThatLostConnectivity() {
        val sourceFile = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt",
        )
        assertTrue("AutoModeController.kt must be readable from the app module test CWD", sourceFile.exists())
        val source = sourceFile.readText()

        assertTrue(
            "network-loss teardown must reject a session stopped while teardown was in flight",
            source.contains("stopForNetworkLoss(stage: String, expectedEpoch: Int)") &&
                source.contains("Network-loss handling superseded by user stop"),
        )
        assertTrue(
            "run-level no-network paths must capture the run epoch atomically with run origin and pass it into retry scheduling",
            source.contains("val (runEpoch, runOriginForThisRun) = synchronized(transitionLock)") &&
                source.contains("sessionEpoch.get() to runOrigin") &&
                source.contains("scheduleNetworkRetry(runEpoch)"),
        )
        assertTrue(
            "retry scheduling must not silently capture a newer epoch after the original run was stopped",
            source.contains("scheduleNetworkRetry(expectedEpoch: Int = sessionEpoch.get())") &&
                source.contains("val epoch = expectedEpoch"),
        )
    }

    @Test
    fun networkLossTerminalPublicationMustBeAtomicWithUserStop() {
        val sourceFile = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt",
        )
        assertTrue("AutoModeController.kt must be readable from the app module test CWD", sourceFile.exists())
        val source = sourceFile.readText()
        val lossHandlerStart = source.indexOf("private suspend fun stopForNetworkLoss")
        val retryAdmissionStart = source.indexOf("private fun startNetworkRetryIfCurrent")
        assertTrue("network-loss handler must be present", lossHandlerStart >= 0)
        assertTrue("retry admission must follow network-loss handler", retryAdmissionStart > lossHandlerStart)
        val lossHandler = source.substring(lossHandlerStart, retryAdmissionStart)

        assertTrue(
            "terminal state publication and job release must share transitionLock with stop()",
            lossHandler.contains("synchronized(transitionLock)") &&
                lossHandler.contains("sessionEpoch.get() != expectedEpoch") &&
                lossHandler.contains("setState(AutoModeState.Error(ERROR_NO_NETWORK))") &&
                lossHandler.contains("job = null"),
        )
    }

    @Test
    fun disablingAutoReconnectWhileOfflineCancelsAnAlreadyArmedRetry() = runBlocking {
        var network = false
        var autoReconnect = true
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val adapter = RecordingAdapter()
        val c = controller(
            scope = scope,
            adapter = adapter,
            servers = listOf(server("s1")),
            isNetworkAvailable = { network },
            autoReconnectEnabled = { autoReconnect },
        )

        c.start()
        val terminal = c.awaitTerminal()
        assertTrue("expected no-network error, got $terminal", terminal is AutoModeState.Error)
        val armed = withTimeoutOrNull(2_000) {
            while (adapter.logs.none { it.contains("waiting up to") }) delay(10)
            true
        }
        assertTrue("the retry should initially be armed", armed == true)

        // The setting is changed while the retry is sleeping, before network
        // connectivity returns. It must be re-read rather than using the
        // value captured when scheduleNetworkRetry() was first called.
        autoReconnect = false
        network = true
        delay(2_500)

        assertTrue(
            "a disabled live setting must cancel the pending retry: ${adapter.logs}",
            adapter.logs.any { it.contains("Auto-Reconnect was disabled while waiting") },
        )
        assertTrue("no server may be dialled after disabling Auto-Reconnect", adapter.connects.isEmpty())
        scope.cancel()
    }

    @Test
    fun explicitDisconnectSerializesAgainstDelayedRecoveryAdmission() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val adapter = RecordingAdapter()
        val c = controller(
            scope,
            adapter,
            listOf(server("s1")),
            isNetworkAvailable = { true },
        )
        val epoch = c.sessionEpochForTests()
        val guardEntered = CountDownLatch(1)
        val releaseGuard = CountDownLatch(1)

        val recoveryThread = Thread {
            runBlocking {
                c.startRecoveryIfCurrentForTests(epoch) {
                    guardEntered.countDown()
                    releaseGuard.await(3, TimeUnit.SECONDS)
                    true
                }
            }
        }.apply { start() }

        assertTrue("recovery admission did not reach its in-lock guard", guardEntered.await(2, TimeUnit.SECONDS))

        // This must wait for the same transitionLock. If disconnectNow mutates
        // the epoch outside that lock, it can run between the recovery check
        // and startLocked(), allowing the old recovery to resurrect Auto Mode.
        val disconnectStarted = CountDownLatch(1)
        val disconnectFinished = CountDownLatch(1)
        val disconnectThread = Thread {
            disconnectStarted.countDown()
            c.disconnectNow()
            disconnectFinished.countDown()
        }.apply { start() }
        assertTrue("disconnect worker did not start", disconnectStarted.await(2, TimeUnit.SECONDS))
        assertFalse(
            "disconnectNow must block while recovery owns transitionLock",
            disconnectFinished.await(100, TimeUnit.MILLISECONDS),
        )
        releaseGuard.countDown()

        recoveryThread.join(3_000)
        disconnectThread.join(3_000)
        assertFalse("recovery worker must finish", recoveryThread.isAlive)
        assertFalse("disconnect worker must finish", disconnectThread.isAlive)
        assertFalse("explicit disconnect must win the serialized transition", c.isRunning)
        assertTrue("the final state must remain Disconnected", c.state.value is AutoModeState.Disconnected)
        scope.cancel()
    }

}
