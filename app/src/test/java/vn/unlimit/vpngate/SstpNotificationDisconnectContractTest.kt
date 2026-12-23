package vn.unlimit.vpngate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import vn.unlimit.vpngate.automode.isCurrentUserDisconnectOwner
import java.io.File

/** Guards against blocking the SSTP notification action's main-thread service callback. */
class SstpNotificationDisconnectContractTest {
    private fun sourceOf(path: String): String {
        for (candidate in listOf(path, "../$path", "app/$path", "../../$path")) {
            val file = File(candidate)
            if (file.isFile) return file.readText(Charsets.UTF_8)
        }
        error("source file not found: $path (cwd=${File(".").absolutePath})")
    }

    @Test
    fun `SSTP notification disconnect never waits on main thread`() {
        val source = sourceOf("sstpClient/src/main/java/kittoku/osc/service/SstpVpnService.kt")
        val start = source.indexOf("ACTION_VPN_DISCONNECT -> {")
        assertTrue("missing SSTP disconnect action", start >= 0)
        val end = source.indexOf("\n\n            else -> {", start)
        assertTrue("missing end of SSTP disconnect action", end > start)
        val action = source.substring(start, end)

        assertTrue("disconnect work must be dispatched to the service IO scope",
            action.contains("scope.launch(Dispatchers.IO)"))
        assertTrue("reconnect cancellation must happen in the launched coroutine",
            action.indexOf("scope.launch(Dispatchers.IO)") < action.indexOf("jobReconnect?.cancelAndJoin()"))
        assertFalse("onStartCommand must not block the main thread waiting for reconnect cancellation",
            action.contains("runBlocking"))
        assertTrue("owner-scoped disconnect must retain its expected owner token",
            action.contains("EXTRA_EXPECTED_SESSION_OWNER_TOKEN"))
        assertTrue("teardown completion must remain owner-scoped",
            action.contains("publishTeardownComplete(expectedOwner)"))
    }
    @Test
    fun `notification disconnect actions mark only the owning session as user stopped`() {
        val openVpn = sourceOf("vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVPNService.java")
        val softEther = sourceOf("SoftEtherClient/src/main/java/vn/unlimit/softether/SoftEtherVpnService.kt")
        val sstp = sourceOf("sstpClient/src/main/java/kittoku/osc/service/SstpVpnService.kt")
        val sstpTile = sourceOf("sstpClient/src/main/java/kittoku/osc/service/SstpTileService.kt")
        val adapter = sourceOf("app/src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt")

        assertTrue(openVpn.contains("putExtra(UserInitiatedDisconnectRegistry.EXTRA_USER_INITIATED_DISCONNECT, true)"))
        assertTrue(openVpn.contains("UserInitiatedDisconnectRegistry.mark(expectedOwnerToken)"))
        assertTrue(softEther.contains("putExtra(UserInitiatedDisconnectRegistry.EXTRA_USER_INITIATED_DISCONNECT, true)"))
        assertTrue(softEther.contains("UserInitiatedDisconnectRegistry.mark(expectedOwner)"))
        assertTrue(sstp.contains("putExtra(UserInitiatedDisconnectRegistry.EXTRA_USER_INITIATED_DISCONNECT, true)"))
        assertTrue(sstp.contains("UserInitiatedDisconnectRegistry.mark(expectedOwner)"))
        assertTrue(sstpTile.contains("UserInitiatedDisconnectRegistry.EXTRA_USER_INITIATED_DISCONNECT, true"))
        assertFalse("Auto Mode teardown intents must not be mistaken for a user notification tap",
            adapter.contains("EXTRA_USER_INITIATED_DISCONNECT"))
    }

    @Test
    fun `a stale owner marker cannot suppress a replacement tunnel loss`() {
        assertTrue(isCurrentUserDisconnectOwner("owner-A", "owner-A"))
        assertFalse(isCurrentUserDisconnectOwner("owner-B", "owner-A"))
        assertFalse(isCurrentUserDisconnectOwner(null, "owner-A"))
    }

    @Test
    fun `user disconnect is routed to stop instead of unexpected reconnect`() {
        val watcher = sourceOf("app/src/main/java/vn/unlimit/vpngate/automode/TunnelStateWatcher.kt")
        val reportStart = watcher.indexOf("private fun reportLost(")
        val reportEnd = watcher.indexOf("\n    fun attach(", reportStart)
        assertTrue("missing tunnel loss funnel", reportStart >= 0 && reportEnd > reportStart)
        val report = watcher.substring(reportStart, reportEnd)
        assertTrue(report.contains("consumeUserInitiatedDisconnect(ownerToken)"))
        assertTrue(report.indexOf("consumeUserInitiatedDisconnect(ownerToken)") < report.indexOf("onTunnelLost?.invoke()"))

        val consumeStart = watcher.indexOf("fun consumeUserInitiatedDisconnect(")
        val consumeEnd = watcher.indexOf("\n    /**", consumeStart)
        assertTrue(consumeStart >= 0 && consumeEnd > consumeStart)
        val consume = watcher.substring(consumeStart, consumeEnd)
        assertTrue(consume.contains("UserInitiatedDisconnectRegistry.consume(ownerToken)"))
        assertTrue(consume.contains("onTunnelUserDisconnected?.invoke()"))
        assertTrue(consume.contains("isCurrentUserDisconnectOwner(currentOwnerToken, ownerToken)"))
        assertTrue("the just-lost owner must remain attributable during backoff",
            consume.contains("lastDisconnectedOwnerToken"))
        assertTrue("the just-lost owner must be retained before clearing connected identity",
            report.contains("lastDisconnectedOwnerToken = connectedSessionIdentity?.ownerToken"))

        val controller = sourceOf("app/src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt")
        assertTrue(controller.contains("installOwnedTunnelUserDisconnectHandler()"))
        assertTrue(controller.contains("clearOwnedTunnelUserDisconnectHandler()"))
        val userHandlerStart = controller.indexOf("private fun installOwnedTunnelUserDisconnectHandler()")
        val userHandlerEnd = controller.indexOf("private fun clearOwnedTunnelUserDisconnectHandler()", userHandlerStart)
        assertTrue("missing user-disconnect handler", userHandlerStart >= 0 && userHandlerEnd > userHandlerStart)
        val userHandler = controller.substring(userHandlerStart, userHandlerEnd)
        assertTrue("the notification can arrive before the UI publishes Connecting", userHandler.contains("!isRunning"))
        assertTrue("external skip must remain cancellable before the next run publishes Connecting", userHandler.contains("!skipInFlight"))
        assertTrue("notification stop must be accepted during recovery backoff", userHandler.contains("recoveryJob?.isActive != true"))
        assertTrue("notification stop must be accepted during offline retry", userHandler.contains("networkRetryJob?.isActive != true"))
        assertTrue("network retry must consume a stop marker before retry admission",
            controller.contains("User stopped Auto Mode during network-retry wait"))
        assertTrue("recovery backoff must consume a stop marker before redial",
            controller.contains("User stopped Auto Mode during reconnect backoff"))
        assertTrue(controller.contains("userDisconnectRequested.set(true)"))
        assertTrue(controller.contains("!userDisconnectRequested.get()"))
        assertTrue(controller.contains("userDisconnectRequested.set(false)"))

        val externalSkipStart = controller.indexOf("private fun skipFromExternal(")
        val externalSkipEnd = controller.indexOf("\n    /**", externalSkipStart)
        assertTrue("missing external/manual skip path", externalSkipStart >= 0 && externalSkipEnd > externalSkipStart)
        val externalSkip = controller.substring(externalSkipStart, externalSkipEnd)
        assertTrue("external/manual skip must install notification-stop ownership",
            externalSkip.contains("installOwnedTunnelUserDisconnectHandler()"))
        assertTrue("notification-stop ownership must be installed before teardown",
            externalSkip.indexOf("installOwnedTunnelUserDisconnectHandler()") < externalSkip.indexOf("adapter.disconnect()"))

        val tracker = sourceOf("app/src/main/java/vn/unlimit/vpngate/state/GlobalVpnTracker.kt")
        assertTrue(tracker.indexOf("consumeUserInitiatedDisconnect(") < tracker.indexOf("lossHandler?.invoke()"))
    }

}
