package vn.unlimit.vpngate.automode

import org.junit.Assert.assertEquals
import org.junit.Test

class AutoModeDisconnectScopeTest {

    @Test
    fun softEtherAttemptsCanOnlyStopSoftEther() {
        assertEquals(
            setOf(AutoModeDisconnectTarget.SOFTETHER),
            disconnectTargetsFor(AutoModeProtocol.SOFTETHER_TCP),
        )
        assertEquals(
            setOf(AutoModeDisconnectTarget.SOFTETHER),
            disconnectTargetsFor(AutoModeProtocol.SOFTETHER_UDP),
        )
    }

    @Test
    fun openVpnAttemptsCanOnlyStopOpenVpn() {
        assertEquals(
            setOf(AutoModeDisconnectTarget.OPENVPN),
            disconnectTargetsFor(AutoModeProtocol.OPENVPN_TCP),
        )
        assertEquals(
            setOf(AutoModeDisconnectTarget.OPENVPN),
            disconnectTargetsFor(AutoModeProtocol.OPENVPN_UDP),
        )
    }

    @Test
    fun sstpAttemptsCanOnlyStopSstp() {
        assertEquals(
            setOf(AutoModeDisconnectTarget.SSTP),
            disconnectTargetsFor(AutoModeProtocol.MS_SSTP),
        )
    }

    @Test
    fun unknownOrNonAutomatableProtocolFailsClosed() {
        assertEquals(emptySet<AutoModeDisconnectTarget>(), disconnectTargetsFor(null))
        assertEquals(
            emptySet<AutoModeDisconnectTarget>(),
            disconnectTargetsFor(AutoModeProtocol.L2TP_IPSEC),
        )
    }

    @Test
    fun adapterDispatchesOnlyTargetsSelectedByTheAttemptProtocol() {
        val sourceFile = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt",
        )
        assertEquals("adapter source must be readable from the app module test CWD", true, sourceFile.exists())
        val source = sourceFile.readText()
        val dispatchStart = source.indexOf(
            "private fun dispatchDisconnectIntents(\n            snapshot: AutoModeDisconnectSnapshot",
        )
        val dispatchEnd = source.indexOf("\n        /**", dispatchStart)
        assertEquals("immutable scoped dispatch implementation must exist", true, dispatchStart >= 0)
        assertEquals("dispatch body must end at its following KDoc", true, dispatchEnd > dispatchStart)
        val dispatch = source.substring(dispatchStart, dispatchEnd)

        assertEquals(true, dispatch.contains("val targets = disconnectTargetsFor(snapshot.protocol)"))
        assertEquals(true, dispatch.contains("if (AutoModeDisconnectTarget.SOFTETHER in targets)"))
        assertEquals(true, dispatch.contains("if (AutoModeDisconnectTarget.OPENVPN in targets)"))
        assertEquals(true, dispatch.contains("if (AutoModeDisconnectTarget.SSTP in targets)"))
        assertEquals(
            "no caller may invoke the old unscoped zero-argument broadcast",
            false,
            Regex("dispatchDisconnectIntents\\(\\s*\\)").containsMatchIn(source),
        )
    }

    @Test
    fun staleTeardownCannotPublishDisconnectingOverAnotherProtocol() {
        assertEquals(
            false,
            shouldPublishDisconnectingFor(AutoModeProtocol.SOFTETHER_TCP, "OpenVPN"),
        )
        assertEquals(
            false,
            shouldPublishDisconnectingFor(AutoModeProtocol.OPENVPN_UDP, "SSTP"),
        )
        assertEquals(
            true,
            shouldPublishDisconnectingFor(AutoModeProtocol.MS_SSTP, "SSTP"),
        )
    }

    @Test
    fun explicitDisconnectStartsAdapterTeardownUndispatchedBeforeReturning() {
        val sourceFile = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt",
        )
        assertEquals(true, sourceFile.exists())
        val source = sourceFile.readText()
        val start = source.indexOf("fun disconnectNow()")
        val end = source.indexOf("\n    /**", start)
        assertEquals(true, start >= 0 && end > start)
        val disconnect = source.substring(start, end)
        assertEquals(
            "the old attempt identity must be captured before a new run can be scheduled",
            true,
            disconnect.contains("scope.launch(start = CoroutineStart.UNDISPATCHED) { adapter.disconnect() }"),
        )
    }

    @Test
    fun skipKeepsAttemptOwnerUntilSuspendingTeardownCanConfirmRelease() {
        val sourceFile = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt",
        )
        assertEquals(true, sourceFile.exists())
        val source = sourceFile.readText()
        // Anchor to the declaration, not a KDoc reference such as [skipCurrent()].
        val start = source.indexOf("    fun skipCurrent() {")
        val end = source.indexOf("\n    @Volatile\n    private var activeTunnelWait", start)
        assertEquals(true, start >= 0 && end > start)
        val skip = source.substring(start, end)
        assertEquals(true, skip.contains("val snapshot = synchronized(attemptIdentityLock)"))
        assertEquals(true, skip.contains("captureAutoModeDisconnectSnapshot("))
        assertEquals(true, skip.contains("dispatchDisconnectIntents(snapshot)"))
        assertEquals(
            "skip must not clear ownership before controller.disconnect() awaits teardown",
            false,
            skip.contains("currentProtocol = null"),
        )
    }
}
