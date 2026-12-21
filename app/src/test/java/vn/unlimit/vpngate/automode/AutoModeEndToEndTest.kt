package vn.unlimit.vpngate.automode

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import vn.unlimit.vpngate.history.throughputSampleKey

/**
 * VpnM Phase 8 — end-to-end walk of the server-list to auto-connect journey,
 * wired only through public API.
 *
 * The individual phases each have focused tests. This one catches the class of
 * bug unit tests miss: the pieces disagreeing with each other. It exercises
 * server ordering, protocol priority, the empty-list guard, the server cursor
 * and an established tunnel together — the sequence the spec's Phase 8 scenario
 * describes, minus the parts that need a real device.
 */
class AutoModeEndToEndTest {

    private class ScriptedAdapter : AutoModeController.ConnectionAdapter {
        val connectOrder = mutableListOf<String>()
        val protocolOrder = mutableListOf<String>()
        /** Hosts whose tunnel never comes up. */
        val deadHosts = mutableSetOf<String>()

        override suspend fun connect(candidate: AutoModeCandidate, protocol: AutoModeProtocol) {
            connectOrder += candidate.hostname.orEmpty()
            protocolOrder += protocol.id
        }

        override suspend fun disconnect() = Unit

        override suspend fun awaitTunnel(protocol: AutoModeProtocol, timeoutMs: Long): Boolean {
            val host = connectOrder.lastOrNull { it.isNotBlank() }.orEmpty()
            return host !in deadHosts
        }

        override fun log(message: String) = Unit
    }

    private fun server(host: String, speed: Long, seTcp: Boolean = true, seUdp: Boolean = false) =
        AutoModeCandidate(
            hostname = host,
            // Distinct per host: the controller de-duplicates candidates by
            // "ip|hostname", so a shared IP is harmless, but a distinct one
            // keeps the fixture honest about what a real list looks like.
            ip = "10.0.0." + (host.first().code % 250 + 1),
            speed = speed,
            ping = 10,
            sessions = 0,
            score = 0,
            sources = 1,
            seTcpPort = if (seTcp) 443 else 0,
            seUdpPort = 0,
            seUdpSupported = seUdp,
            openVpnTcpPort = 0,
            openVpnUdpPort = 0,
            l2tpSupported = false,
            sstpSupported = false,
            measuredTrafficBps = speed,
            peakTrafficBps = speed,
        )

    private fun throughputSamples(servers: List<AutoModeCandidate>) =
        servers.associate { candidate ->
            val host = requireNotNull(candidate.hostname)
            throughputSampleKey(host, AutoModeProtocol.SOFTETHER_TCP.id) to
                ThroughputRankingSample(
                    successfulTrafficSessions = 1,
                    totalTrafficBytes = candidate.speed,
                    averageTrafficBps = candidate.speed,
                    peakTrafficBps = candidate.speed,
                )
        }

    private suspend fun AutoModeController.settle() {
        withTimeoutOrNull(8_000) {
            while (state.value !is AutoModeState.Connected && state.value !is AutoModeState.Error) {
                kotlinx.coroutines.delay(25)
            }
        }
    }

    @Test
    fun fullJourneyPicksFastestServerAndHonoursProtocolPriority() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val adapter = ScriptedAdapter()
        val servers = listOf(
            server("alpha", 1_000_000L),
            server("bravo", 9_000_000L, seTcp = true, seUdp = true),
            server("charlie", 5_000_000L),
        )
        val controller = AutoModeController(
            scope = scope,
            adapter = adapter,
            // User priority: UDP first, then TCP. This profile is the only
            // source of protocol order — there is no separate default protocol.
            protocolPriorityProvider = { listOf(AutoModeProtocol.SOFTETHER_UDP, AutoModeProtocol.SOFTETHER_TCP) },
            serverProvider = { servers },
            maxAttemptsPerServer = { 2 },
            emptyServerListMessage = { "Server list is empty. Please update the server list first." },
            attemptTimeoutMsProvider = { 200 },
            // Ranking must be driven by persisted behavioural samples. The
            // candidate's advertised speed is deliberately not used by the run.
            throughputHistoryProvider = { throughputSamples(servers) },
        )

        controller.start()
        controller.settle()

        assertTrue("expected Connected, got ${controller.state.value}", controller.state.value is AutoModeState.Connected)
        // Server ordering is independent of protocol ordering: "bravo" is fastest,
        // so it must be dialed first even though TCP is the second choice.
        assertEquals("bravo", adapter.connectOrder.first())
        // bravo supports UDP, which is the user's first choice.
        assertEquals(AutoModeProtocol.SOFTETHER_UDP.id, adapter.protocolOrder.first())
        assertEquals(3, controller.totalServerCount)
        scope.cancel()
    }
    @Test
    fun fallsThroughDeadServersInQualityOrder() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val adapter = ScriptedAdapter()
        // The two fastest are dead, so the run must reach the third.
        adapter.deadHosts += setOf("fast", "mid")
        val servers = listOf(
            server("slow", 1_000_000L),
            server("mid", 5_000_000L),
            server("fast", 9_000_000L),
        )
        val controller = AutoModeController(
            scope = scope,
            adapter = adapter,
            protocolPriorityProvider = { listOf(AutoModeProtocol.SOFTETHER_TCP) },
            serverProvider = { servers },
            maxAttemptsPerServer = { 2 },
            attemptTimeoutMsProvider = { 200 },
            throughputHistoryProvider = { throughputSamples(servers) },
        )

        controller.start()
        controller.settle()

        assertTrue(controller.state.value is AutoModeState.Connected)
        // The run dials in quality order (fast, mid, slow) and the first two
        // never come up, so the server that actually connects is "slow" — the
        // last one dialled.
        assertEquals(
            "dial order must follow quality, highest speed first",
            listOf("fast", "mid", "slow"),
            adapter.connectOrder,
        )
        // 0-based: "slow" is the third and last entry of the quality ordering.
        assertEquals(2, controller.currentServerIndex)
        assertEquals(3, controller.totalServerCount)
        scope.cancel()
    }

    @Test
    fun emptyListStopsAtTheGateAndNeverDials() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val adapter = ScriptedAdapter()
        val controller = AutoModeController(
            scope = scope,
            adapter = adapter,
            protocolPriorityProvider = { listOf(AutoModeProtocol.SOFTETHER_TCP) },
            serverProvider = { emptyList() },
            maxAttemptsPerServer = { 2 },
            emptyServerListMessage = { "Server list is empty. Please update the server list first." },
        )

        controller.start()
        controller.settle()

        val state = controller.state.value
        assertTrue("expected Error, got $state", state is AutoModeState.Error)
        assertEquals(
            "Server list is empty. Please update the server list first.",
            (state as AutoModeState.Error).message,
        )
        assertTrue("nothing may be dialed", adapter.connectOrder.isEmpty())
        assertEquals(-1, controller.currentServerIndex)
        scope.cancel()
    }

    @Test
    fun allProtocolsUnsupportedOnBestServerSkipsToTheNext() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val adapter = ScriptedAdapter()
        // "vpnonly" is fastest but supports neither SoftEther protocol, so the
        // Phase 2 compatibility rule must skip it entirely.
        val servers = listOf(
            server("vpnonly", 9_999_000L, seTcp = false, seUdp = false),
            server("se-host", 1_000_000L, seTcp = true),
        )
        val controller = AutoModeController(
            scope = scope,
            adapter = adapter,
            protocolPriorityProvider = { listOf(AutoModeProtocol.SOFTETHER_TCP) },
            serverProvider = { servers },
            maxAttemptsPerServer = { 2 },
            attemptTimeoutMsProvider = { 200 },
        )

        controller.start()
        controller.settle()

        assertEquals("only the compatible server may be dialed", listOf("se-host"), adapter.connectOrder)
        assertTrue(controller.state.value is AutoModeState.Connected)
        // The cursor points at the real index, not a collapsed 0.
        assertEquals(1, controller.currentServerIndex)
        scope.cancel()
    }

    // ------------------------------------- Stage 2F-F.28AL-AUTOCONNECT-BUG-FIX (BUG 3)

    /**
     * BUG 3: the user's per-attempt timeout was logged but never reached the
     * native connect — `ConnectionConfig.connectTimeoutMs` kept its 30000 ms
     * default so the parallel race ignored the setting entirely.
     *
     * `AndroidConnectionAdapter.connectSoftEther()` needs a real `Context`, so —
     * exactly as `AutoModeLifecycleF28Test` pins service wiring — this is a
     * source-shape assertion: the adapter must set `connectTimeoutMs` from the
     * user-configured Auto Mode timeout setting.
     */
    @Test
    fun fastPathStartsTimeoutAfterLocalStateAndWatcherPreparation() {
        val controllerSource = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt",
        )
        assertTrue("AutoModeController.kt must be readable from the app module test CWD", controllerSource.exists())
        val source = controllerSource.readText()
        val fastPath = source.indexOf("// BLOCK v1.0.75 (C3/D-5)")
        val connectingState = source.indexOf("setStateForRunOrCancel(", fastPath)
        val watcherArm = source.indexOf("adapter.armTunnelWatch(fastAttemptKey, fastProtocol)", connectingState)
        val networkGuard = source.indexOf("stopForNetworkLoss(\"before fast-path dial\", runEpoch)", watcherArm)
        val timeoutRead = source.indexOf("val fastTimeoutMs = attemptTimeoutMs()", networkGuard)
        val dialStart = source.indexOf("val fastStartedAt = System.currentTimeMillis()", timeoutRead)
        val deadline = source.indexOf("val fastDeadlineNanos = System.nanoTime()", dialStart)

        assertTrue("fast-path Connecting state must precede watcher arming", fastPath >= 0 && connectingState > fastPath && watcherArm > connectingState)
        assertTrue("fast path must re-check connectivity after local setup", networkGuard > watcherArm)
        assertTrue("timeout setting must be read before starting the attempt clock", timeoutRead > networkGuard && dialStart > timeoutRead)
        assertTrue("fast-path deadline must use a monotonic clock after the actual dial start", deadline > dialStart && source.contains("fastDeadlineNanos - System.nanoTime()"))
    }

    @Test
    fun connectSoftEtherPlumbsAttemptTimeoutMs() {
        val adapterSource = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt",
        )
        assertTrue(
            "AndroidConnectionAdapter.kt must be readable from the app module test CWD",
            adapterSource.exists(),
        )
        val text = adapterSource.readText()

        assertTrue(
            "connectSoftEther must set connectTimeoutMs on the ConnectionConfig",
            text.contains("connectTimeoutMs = nativeConnectTimeoutMs.toInt()"),
        )
        // AUTOCONNECT-AUDIT D-1: the native budget must be a FRACTION of the attempt
        // budget, strictly smaller, so the native verdict arrives before the controller
        // stops waiting. Wiring the two figures to the same value is the regression this
        // pins against.
        assertTrue(
            "the native connect budget must be derived from the attempt budget",
            text.contains("val nativeConnectTimeoutMs =") &&
                text.contains("NATIVE_TIMEOUT_FRACTION_NUM") &&
                text.contains("NATIVE_TIMEOUT_FRACTION_DEN") &&
                text.contains("MIN_NATIVE_CONNECT_TIMEOUT_MS"),
        )
        assertTrue(
            "connectSoftEther must read the user's Auto Mode timeout setting",
            text.contains("getAutoModeTimeoutSeconds()"),
        )
        // The two-layer fix: the Kotlin side is bounded in awaitArmedTunnel().
        assertTrue(
            "the armed select must be bounded by withTimeoutOrNull(timeoutMs)",
            text.contains("withTimeoutOrNull(timeoutMs)") &&
                text.contains("select<Boolean>"),
        )
    }

    // Per-protocol timeout remains independent after ranking integration.
    @Test
        fun eachProtocolReceivesItsOwnFullTimeoutBudget() = runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val timeouts = mutableListOf<Long>()
            val protocols = mutableListOf<AutoModeProtocol>()
            val adapter = object : AutoModeController.ConnectionAdapter {
                override suspend fun connect(candidate: AutoModeCandidate, protocol: AutoModeProtocol) {
                    protocols += protocol
                    kotlinx.coroutines.delay(100L) // connect setup consumes this protocol's own deadline
                }
                override suspend fun disconnect() = Unit
                override suspend fun awaitTunnel(protocol: AutoModeProtocol, timeoutMs: Long): Boolean {
                    timeouts += timeoutMs
                    // First protocol fails; the second succeeds. Both must receive
                    // the full configured budget rather than sharing one server timer.
                    return timeouts.size == 2
                }
                override fun log(message: String) = Unit
            }
            val controller = AutoModeController(
                scope = scope,
                adapter = adapter,
                protocolPriorityProvider = {
                    listOf(AutoModeProtocol.SOFTETHER_UDP, AutoModeProtocol.SOFTETHER_TCP)
                },
                serverProvider = {
                    listOf(server("dual-protocol", 1_000_000L, seTcp = true, seUdp = true))
                },
                attemptTimeoutMsProvider = { 2_000L },
                maxAttemptsPerServer = { 2 },
            )
    
            controller.start()
            controller.settle()
    
            assertTrue("second protocol should connect", controller.state.value is AutoModeState.Connected)
            assertEquals(
                listOf(AutoModeProtocol.SOFTETHER_UDP, AutoModeProtocol.SOFTETHER_TCP),
                protocols,
            )
            assertEquals(2, timeouts.size)
            assertTrue(
                "each protocol must retain its own ~2-second budget after its 100 ms connect setup: $timeouts",
                timeouts.all { it in 1_500L..2_000L },
            )
            scope.cancel()
        }

    @Test
    fun androidAdapterMustSurfaceLocalSetupFailuresInsteadOfWaitingForTunnelTimeout() {
        val adapterSource = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt",
        )
        assertTrue("AndroidConnectionAdapter.kt must be readable from the app module test CWD", adapterSource.exists())
        val source = adapterSource.readText()

        assertTrue(
            "invalid candidate payload must be an explicit local failure, not a silent return",
            source.contains("candidate has no valid VPNGateConnection payload") &&
                source.contains("throw IllegalArgumentException"),
        )
        assertTrue(
            "SoftEther with IP dialing enabled must reject a missing IP explicitly",
            source.contains("SoftEther candidate has no IP while domain dialing is disabled"),
        )
        assertTrue(
            "OpenVPN profile construction/launch errors must propagate to the controller",
            (source.contains("OpenVPN profile preparation failed") ||
                source.contains("OpenVPN profile parsing failed") ||
                source.contains("OpenVPN service launch failed")) &&
                source.contains("throw e"),
        )
    }

}
