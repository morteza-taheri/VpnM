package vn.unlimit.vpngate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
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
}
