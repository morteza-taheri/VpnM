package vn.unlimit.vpngate.automode

import org.junit.Assert.assertTrue
import org.junit.Test

class AutoModeEngineTeardownCompletionTest {
    @Test
    fun adapterWaitsForOwnerCorrelatedServiceCompletionAndFailsClosedOnTimeout() {
        val source = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt",
        ).readText()
        assertTrue(source.contains("context.registerReceiver(receiver, filter"))
        assertTrue(source.contains("intent?.getStringExtra(completionExtra) == ownerToken"))
        assertTrue(source.contains("withTimeoutOrNull(TEARDOWN_TIMEOUT_MS)"))
        assertTrue(source.contains("teardown UNCONFIRMED"))
        assertTrue(source.contains("lastNonSoftEtherTeardownConfirmed = false") ||
            source.contains("lastNonSoftEtherTeardownConfirmed = awaitNonSoftEtherTeardown(snapshot)"))
        assertTrue(source.contains("Previous engine teardown is UNCONFIRMED; refusing the next protocol"))
        val controller = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt",
        ).readText()
        assertTrue(controller.contains("if (!adapter.lastEngineTeardownConfirmed())"))
        assertTrue(controller.contains("ERROR_TEARDOWN_UNCONFIRMED"))
    }

    @Test
    fun sstpPublishesCompletionOnlyAfterSuccessfulMatchingTeardown() {
        val source = java.io.File(
            "../sstpClient/src/main/java/kittoku/osc/service/SstpVpnService.kt",
        ).readText()
        assertTrue(source.contains("pendingTeardown.invokeOnCompletion { cause ->"))
        assertTrue(source.contains("if (cause == null)"))
        assertTrue(source.contains("publishTeardownComplete(expectedOwner)"))
        assertTrue(source.contains("setPackage(packageName)"))
        assertTrue(source.contains("sessionTeardownFailed = true"))
        assertTrue(source.contains("stoppingController == null && !sessionTeardownFailed"))
    }

    @Test
    fun directSstpConnectWaitsForPreviousTeardownBeforeAdmittingReplacementOwner() {
        val source = java.io.File(
            "../sstpClient/src/main/java/kittoku/osc/service/SstpVpnService.kt",
        ).readText()
        val connectStart = source.indexOf("private suspend fun connectAfterPreviousTeardown")
        val helperEnd = source.indexOf("private fun publishTeardownComplete", connectStart)
        val connectBody = source.substring(connectStart, helperEnd)
        assertTrue(connectBody.indexOf("beginSessionGeneration()") <
            connectBody.indexOf("previousController?.kill(false, null)"))
        assertTrue(connectBody.contains("withTimeoutOrNull(SESSION_REPLACEMENT_TEARDOWN_TIMEOUT_MS)"))
        assertTrue(connectBody.indexOf("replacementTeardownJobs.forEach { it.join() }") <
            connectBody.indexOf("admitSessionOwner(requestedOwner)"))
        assertTrue(connectBody.contains("replacementTeardownJobs.any { it.isCancelled }"))
        assertTrue(connectBody.contains("connectCommandMutex.withLock"))
        assertTrue(source.contains("scope.launch {\n                    connectAfterPreviousTeardown(requestedOwner, autoModeAttemptKey, autoModeProtocol)"))
    }

    @Test
    fun openVpnPublishesCompletionAfterOwnerRetirement() {
        val source = java.io.File(
            "../vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVPNService.java",
        ).readText()
        val end = source.indexOf("private void endVpnService(String expectedOwnerToken, long expectedGeneration)")
        val body = source.substring(end, source.indexOf("\n    }", end) + 6)
        assertTrue(body.indexOf("clearSessionOwnerIfCurrentLocked(expectedOwnerToken)") >= 0)
        assertTrue(body.contains("mSessionIdentityGeneration != expectedGeneration"))
        assertTrue(body.indexOf("sendBroadcast(new Intent(ACTION_TEARDOWN_COMPLETE)") >
            body.indexOf("clearSessionOwnerIfCurrentLocked(expectedOwnerToken)"))
        assertTrue(body.contains("EXTRA_TEARDOWN_COMPLETED_OWNER_TOKEN"))
    }
    @Test
    fun serviceDestroyWaitsForDisconnectTeardownJobBeforeCancellingItsScope() {
        val source = java.io.File(
            "../sstpClient/src/main/java/kittoku/osc/service/SstpVpnService.kt",
        ).readText()
        val destroyStart = source.indexOf("override fun onDestroy()")
        val destroyEnd = source.indexOf("@Synchronized", destroyStart)
        val body = source.substring(destroyStart, destroyEnd)
        assertTrue(body.indexOf("sessionTeardownJob?.takeIf { it.isActive }") <
            body.indexOf("scope.cancel()"))
        assertTrue(body.contains("pendingTeardown ?: stoppingController?.kill(false, null)"))
        assertTrue(body.contains("teardownJob.invokeOnCompletion"))
    }

}
