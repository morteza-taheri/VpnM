package vn.unlimit.vpngate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Source-contract regression for the 2026-12-21 OpenVPN ANR lock inversion. */
class OpenVpnListenerLockingContractTest {
    private fun sourceOf(path: String): String {
        for (candidate in listOf(path, "../$path", "app/$path", "../../$path")) {
            val file = File(candidate)
            if (file.isFile) return file.readText(Charsets.UTF_8)
        }
        error("source file not found: $path (cwd=${File(".").absolutePath})")
    }

    private fun bodyOf(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("missing method: $signature", start >= 0)
        val open = source.indexOf('{', start)
        assertTrue("missing method body: $signature", open >= 0)
        var depth = 0
        for (i in open until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open + 1, i)
                }
            }
        }
        error("unbalanced method: $signature")
    }

    private fun assertCallbackOutsideLock(source: String, signature: String, lockToken: String, callback: String) {
        val body = bodyOf(source, signature)
        val lockStart = body.indexOf(lockToken)
        assertTrue("$signature must use $lockToken", lockStart >= 0)
        val lockOpen = body.indexOf('{', lockStart)
        assertTrue("$signature must have a lock block", lockOpen >= 0)
        var depth = 0
        var lockClose = -1
        for (i in lockOpen until body.length) {
            when (body[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        lockClose = i
                        break
                    }
                }
            }
        }
        assertTrue("unterminated lock block in $signature", lockClose >= 0)
        val callbackIndex = body.indexOf(callback)
        assertTrue("$signature is missing $callback", callbackIndex >= 0)
        assertTrue("$callback runs while lock is held in $signature", callbackIndex < lockStart || callbackIndex > lockClose)
    }

    @Test
    fun `VpnStatus listener callbacks are outside STATUS_LOCK`() {
        val source = sourceOf("vpnLib/src/main/java/de/blinkt/openvpn/core/VpnStatus.java")
        assertTrue(source.contains("STATUS_LOCK"))
        assertFalse(
            Regex("""(?:public\s+)?synchronized\s+static|static\s+synchronized""").containsMatchIn(source),
        )
        val contracts = listOf(
            "setConnectedVPNProfile(String uuid)" to "listener.setConnectedVPN",
            "addByteCountListener(ByteCountListener bcl)" to "bcl.updateByteCount",
            // State callbacks are dispatched through a snapshot helper after STATUS_LOCK is released.
            "addStateListener(StateListener sl)" to "dispatchState(",
            "public static void updateStateString(String state, String msg, int resid, ConnectionStatus level,\n                                         Intent intent, SessionEventIdentity identity)" to "dispatchState(",
            "newLogItem(LogItem logItem, boolean cachedLine, boolean enforceUnique)" to "listener.newLog",
            // Counter callbacks are centralized in the helper that owns the STATUS_LOCK snapshot.
            "publishByteCountLocked(long in, long out, SessionEventIdentity identity)" to "listener.updateByteCount",
            "public static void notifyProfileVersionChanged(String uuid, int version, boolean changedInThisProcess)" to "listener.notifyProfileVersionChanged",
        )
        contracts.forEach { (signature, callback) ->
            assertCallbackOutsideLock(source, signature, "synchronized (STATUS_LOCK)", callback)
        }
    }

    @Test
    fun `VpnStatus applies session identity at the production publication boundary`() {
        val source = sourceOf("vpnLib/src/main/java/de/blinkt/openvpn/core/VpnStatus.java")

        val begin = bodyOf(source, "public static boolean beginSession(SessionEventIdentity identity)")
        assertTrue(begin.contains("SESSION_STATUS_GATE.activate(identity, Boolean.TRUE)"))
        assertTrue(begin.contains("mLastSessionIdentity = identity"))

        val end = bodyOf(source, "public static boolean endSession(SessionEventIdentity identity)")
        assertTrue(end.contains("SESSION_STATUS_GATE.retire(identity)"))
        assertTrue(end.contains("if (!SESSION_STATUS_GATE.retire(identity)) return false;"))

        val state = bodyOf(
            source,
            "public static void updateStateString(String state, String msg, int resid, ConnectionStatus level,\n" +
                "                                         Intent intent, SessionEventIdentity identity)",
        )
        assertTrue(state.contains("SESSION_STATUS_GATE.currentIdentity()"))
        assertTrue(state.contains("!activeIdentity.equals(identity)"))
        assertTrue(state.contains("SESSION_STATUS_GATE.publish(identity, Boolean.TRUE)"))

        val counters = bodyOf(
            source,
            "public static void updateByteCount(long in, long out, SessionEventIdentity identity)",
        )
        assertTrue(counters.contains("SESSION_STATUS_GATE.isCurrent(identity)"))

        val service = sourceOf("vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVPNService.java")
        assertTrue(service.contains("if (!VpnStatus.beginSession(sessionIdentity))"))
        assertTrue(service.contains("VpnStatus.endSession(identityToRetire)"))
    }

    @Test
    fun `TotalTraffic sends broadcasts outside its counter lock`() {
        val source = sourceOf("vpnLib/src/main/java/de/blinkt/openvpn/utils/TotalTraffic.java")
        assertFalse(Regex("""(?:public\s+)?static\s+synchronized""").containsMatchIn(source))
        val calc = bodyOf(source, "calcTraffic(Context context, long in, long out, long diffIn, long diffOut)")
        assertFalse(calc.contains("synchronized"))
        assertTrue(calc.indexOf("getTotalTraffic(context, diffIn, diffOut)") < calc.indexOf("context.sendBroadcast(traffic)"))
    }

    @Test
    fun `OpenVPN receiver lifecycle remains serialized`() {
        val source = sourceOf("vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVPNService.java")
        // Keep receiver lifecycle operations serialized on the service instance.
        // The deadlock is prevented because VpnStatus releases STATUS_LOCK before
        // invoking callbacks; the reverse lock edge is therefore absent.
        assertTrue(source.contains("synchronized void registerDeviceStateReceiver(DeviceStateReceiver newDeviceStateReceiver)"))
        assertTrue(source.contains("synchronized void unregisterDeviceStateReceiver(DeviceStateReceiver deviceStateReceiver)"))
        assertTrue(source.contains("private volatile DeviceStateReceiver mDeviceStateReceiver;"))
    }
}
