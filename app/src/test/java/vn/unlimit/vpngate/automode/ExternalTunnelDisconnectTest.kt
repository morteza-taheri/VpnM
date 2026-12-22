package vn.unlimit.vpngate.automode

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalTunnelDisconnectTest {
    @Test
    fun trackerProtocolLabelsResolveOnlyToTheirOwningServiceFamily() {
        assertEquals(ExternalVpnServiceStack.SOFTETHER, externalVpnServiceStackForTrackerProtocol("SoftEther"))
        assertEquals(ExternalVpnServiceStack.OPENVPN, externalVpnServiceStackForTrackerProtocol("OpenVPN"))
        assertEquals(ExternalVpnServiceStack.SSTP, externalVpnServiceStackForTrackerProtocol("SSTP"))
        assertEquals(ExternalVpnServiceStack.SOFTETHER, externalVpnServiceStackForTrackerProtocol("SOFTETHER_UDP"))
        assertEquals(ExternalVpnServiceStack.OPENVPN, externalVpnServiceStackForTrackerProtocol("OPENVPN_TCP"))
    }

    @Test
    fun unknownOrUnsupportedTrackerProtocolFailsClosed() {
        assertEquals(null, externalVpnServiceStackForTrackerProtocol(null))
        assertEquals(null, externalVpnServiceStackForTrackerProtocol(""))
        assertEquals(null, externalVpnServiceStackForTrackerProtocol("L2TP"))
        assertEquals(null, externalVpnServiceStackForTrackerProtocol("something-else"))
    }

    @Test
    fun externalDisconnectUsesPersistedOwnerAndExactServiceActionForEveryEngine() {
        val source = sourceOf("src/main/java/vn/unlimit/vpngate/automode/ExternalTunnelDisconnect.kt")
        assertTrue(source.contains("SoftEtherVpnService.getPersistedSessionOwnerToken(appContext)"))
        assertTrue(source.contains("OpenVPNService.getPersistedSessionOwnerToken(appContext)"))
        assertTrue(source.contains("SstpVpnService.getPersistedSessionOwnerToken(appContext)"))
        assertTrue(source.contains("SoftEtherVpnService.EXTRA_EXPECTED_SESSION_OWNER_TOKEN"))
        assertTrue(source.contains("OpenVPNService.EXTRA_EXPECTED_SESSION_OWNER_TOKEN"))
        assertTrue(source.contains("SstpVpnService.EXTRA_EXPECTED_SESSION_OWNER_TOKEN"))
        assertTrue(source.contains("appContext.startService(intent)"))
        assertFalse(source.contains("appContext.stopService(intent)"))
    }

    @Test
    fun adapterFallsBackToPersistedExternalOwnerOnlyWhenItHasNoAttemptSnapshot() {
        val source = sourceOf("src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt")
        assertTrue(source.contains("val hadActiveControllerAttempt = activeControllerAttemptKey != null"))
        assertTrue(source.contains("if (snapshot == null)"))
        assertTrue(source.contains("if (hadActiveControllerAttempt)"))
        assertTrue(source.contains("ExternalTunnelDisconnect.request(context, GlobalVpnTracker.vpnState.value)"))
        assertTrue(source.contains("No in-memory Auto Mode owner"))
        assertTrue(source.contains("if (!teardownDispatched.compareAndSet(false, true)) return"))
    }

    @Test
    fun viewModelStillRunsControllerCleanupBeforeAdapterDispatch() {
        val source = sourceOf("src/main/java/vn/unlimit/vpngate/viewmodels/AutoModeViewModel.kt")
        assertTrue(source.contains("fun disconnectExternalTunnel() = AutoModeEngine.stopAndDisconnect()"))
    }

    private fun sourceOf(relativePath: String): String {
        for (path in listOf(relativePath, "../$relativePath", "app/$relativePath")) {
            val file = File(path)
            if (file.isFile) return file.readText(Charsets.UTF_8).replace("\r\n", "\n")
        }
        error("source file not found: $relativePath (cwd=${File(".").absolutePath})")
    }
}
