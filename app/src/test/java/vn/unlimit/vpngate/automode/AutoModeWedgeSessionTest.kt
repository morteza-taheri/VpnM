package vn.unlimit.vpngate.automode

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class AutoModeWedgeSessionTest {

    private class FakeAdapter : AutoModeController.ConnectionAdapter {
        override suspend fun connect(candidate: AutoModeCandidate, protocol: AutoModeProtocol) = Unit
        override suspend fun disconnect() = Unit
        override suspend fun awaitTunnel(protocol: AutoModeProtocol, timeoutMs: Long) = true
        override fun log(message: String) = Unit
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun candidate() = AutoModeCandidate(
        hostname = "alpha",
        ip = "10.0.0.1",
        speed = 10_000_000,
        ping = 50,
        sessions = 100,
        score = 1000,
        sources = 1,
        seTcpPort = 443,
        seUdpPort = 0,
        seUdpSupported = true,
        openVpnTcpPort = 0,
        openVpnUdpPort = 0,
        l2tpSupported = false,
        sstpSupported = false,
    )

    private fun controller() = AutoModeController(
        scope = scope,
        adapter = FakeAdapter(),
        protocolPriorityProvider = { listOf(AutoModeProtocol.SOFTETHER_UDP) },
        serverProvider = { emptyList() },
        attemptTimeoutMsProvider = { 100 },
        autoReconnectEnabled = { true },
        reconnectInitialDelayMs = 0,
        // Each test owns an isolated session ledger; the production default is process-scoped.
        wedgeTracker = WedgeTracker(),
    )

    @Test
    fun automaticRunStartRetainsSessionWedgeExclusions() {
        val controller = controller()
        val alpha = candidate()
        controller.recordWedgeForTests(alpha)

        assertEquals(1, controller.wedgeCountFor(alpha))
        // start() is also used by recovery paths and must not reset the session ledger.
        controller.start()
        assertEquals(1, controller.wedgeCountFor(alpha))
        controller.stop()
    }

    @Test
    fun explicitUserButtonStartClearsSessionWedgeExclusions() {
        val controller = controller()
        val alpha = candidate()
        controller.recordWedgeForTests(alpha)

        assertEquals(1, controller.wedgeCountFor(alpha))
        // A fresh button press routes through resetReconnectBudget().
        controller.onButtonPressed()
        assertEquals(0, controller.wedgeCountFor(alpha))
        controller.stop()
    }
}
