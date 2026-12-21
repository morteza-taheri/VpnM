package vn.unlimit.vpngate.automode

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * v1.0.87 — Auto Mode must stop re-dialling a server that connects and then
 * drops within seconds.
 *
 * The unit contract lives in [ServerQuarantineTest]. Controller regressions
 * verify that ambiguous OS/network/probe losses do not create strikes or spend
 * a successful reconnect dial, while an explicitly server-confirmed loss still
 * reaches the quarantine ledger. A pre-quarantined list must remain recoverable.
 */
class AutoModeQuarantineTest {

    private class FakeAdapter : AutoModeController.ConnectionAdapter {
        val logs = mutableListOf<String>()
        val connects = mutableListOf<String?>()

        override suspend fun connect(candidate: AutoModeCandidate, protocol: AutoModeProtocol) {
            connects += candidate.hostname
        }

        override suspend fun disconnect() = Unit

        override suspend fun awaitTunnel(protocol: AutoModeProtocol, timeoutMs: Long): Boolean = true

        override fun log(message: String) {
            logs += message
        }
    }

    private lateinit var scope: CoroutineScope
    private lateinit var adapter: FakeAdapter
    private lateinit var quarantine: ServerQuarantine

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        adapter = FakeAdapter()
        quarantine = ServerQuarantine()
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun candidate(host: String, ip: String) = AutoModeCandidate(
        hostname = host, ip = ip, speed = 10_000_000, ping = 50,
        sessions = 100, score = 1000, sources = 1,
        seTcpPort = 443, seUdpPort = 0, seUdpSupported = true,
        openVpnTcpPort = 0, openVpnUdpPort = 0,
        l2tpSupported = false, sstpSupported = false,
    )

    private fun controller(servers: List<AutoModeCandidate>, retryLimit: Int = 2) = AutoModeController(
        scope = scope,
        maxAttemptsPerServer = { retryLimit },
        adapter = adapter,
        protocolPriorityProvider = { listOf(AutoModeProtocol.SOFTETHER_UDP) },
        serverProvider = { servers },
        attemptTimeoutMsProvider = { 500 },
        autoReconnectEnabled = { true },
        ambiguousLossBackoff = AmbiguousLossBackoff(baseDelayMs = 1L, maxDelayMs = 2L),
        reconnectInitialDelayMs = 0L,
        recoveryPauseDelayMs = 50L,
        quarantine = quarantine,
    )

    private suspend fun AutoModeController.awaitConnected() {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (state.value is AutoModeState.Connected && !isRunning) return
            delay(10)
        }
        error("never reached Connected; last=${state.value}")
    }

    private suspend fun AutoModeController.awaitLossHandled() {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (state.value !is AutoModeState.Connected) return
            delay(10)
        }
        error("loss callback was not handled; state=${state.value}")
    }

    @Test
    fun `ambiguous tunnel loss does not quarantine or exhaust the dropped server`() = runBlocking {
        val alpha = candidate("alpha", "10.0.0.1").copy(score = 20_000, speed = 20_000_000)
        val beta = candidate("beta", "10.0.0.2").copy(score = 100, speed = 1_000_000)
        val controller = controller(listOf(alpha, beta))

        controller.start()
        controller.awaitConnected()
        assertEquals("alpha", adapter.connects.last())

        // The test seam emits an UNKNOWN/ambiguous loss, matching the rule that
        // a tunnel disappearing is not by itself proof of a remote server fault.
        controller.onUnexpectedDisconnectForTests()
        controller.awaitLossHandled()
        controller.awaitConnected()

        assertEquals("beta", adapter.connects.last())
        assertEquals(
            "ambiguous loss must not create server/protocol quarantine strikes",
            0,
            quarantine.strikesFor("10.0.0.1|alpha|SOFTETHER_UDP"),
        )
        assertTrue(
            "the loss attribution must be visible in logs; logs=${adapter.logs}",
            adapter.logs.any { it.contains("server/protocol quarantine not applied") },
        )
    }

    @Test
    fun `ambiguous loss refunds a successful reconnect dial before retry budget exhaustion`() = runBlocking {
        val alpha = candidate("alpha", "10.0.0.1")
        val controller = controller(listOf(alpha), retryLimit = 1)

        controller.start()
        controller.awaitConnected()
        assertEquals(ConnectionOrigin.AUTO_CONNECT, (controller.state.value as AutoModeState.Connected).origin)

        // First unexpected loss starts the one permitted reconnect dial.
        controller.onUnexpectedDisconnectForTests()
        controller.awaitLossHandled()
        controller.awaitConnected()
        assertEquals(ConnectionOrigin.AUTO_RECONNECT, (controller.state.value as AutoModeState.Connected).origin)

        // The reconnect did establish a tunnel. Its later ambiguous loss must
        // refund that successful dial; otherwise retryLimit=1 would terminate
        // Auto Mode before this next connection can be established.
        controller.onUnexpectedDisconnectForTests()
        controller.awaitLossHandled()
        controller.awaitConnected()

        assertTrue("Auto Mode must remain connected after the refunded dial", controller.state.value is AutoModeState.Connected)
        assertTrue(
            "the successful reconnect dial must be refunded; logs=${adapter.logs}",
            adapter.logs.any { it.contains("Refunded reconnect dial") },
        )
        assertEquals(0, quarantine.strikesFor("10.0.0.1|alpha|SOFTETHER_UDP"))
    }

    @Test
    fun `explicit server confirmed loss still records quarantine strikes`() = runBlocking {
        val alpha = candidate("alpha", "10.0.0.1")
        val controller = controller(listOf(alpha), retryLimit = 2)
        val key = "10.0.0.1|alpha|SOFTETHER_UDP"

        controller.start()
        controller.awaitConnected()
        controller.onUnexpectedDisconnectForTests(
            lossReason = TunnelLossPolicy.SERVER_CONFIRMED_FAILURE,
        )
        controller.awaitLossHandled()
        controller.awaitConnected()

        controller.onUnexpectedDisconnectForTests(
            lossReason = TunnelLossPolicy.SERVER_CONFIRMED_FAILURE,
        )
        assertEquals(2, quarantine.strikesFor(key))
        assertTrue(quarantine.isQuarantined(key))
    }

    @Test
    fun `a fully quarantined list still starts instead of failing`() = runBlocking {
        val alpha = candidate("alpha", "10.0.0.1")
        val controller = controller(listOf(alpha))
        quarantine.onTunnelLost("10.0.0.1|alpha|SOFTETHER_UDP", 1_000)
        quarantine.onTunnelLost("10.0.0.1|alpha|SOFTETHER_UDP", 1_000)
        assertTrue(quarantine.isQuarantined("10.0.0.1|alpha|SOFTETHER_UDP"))

        controller.start()
        controller.awaitConnected()
        assertTrue(
            "the run must not refuse to start; logs=${adapter.logs}",
            adapter.logs.any { it.contains("every candidate is cooling down") },
        )
    }
}
