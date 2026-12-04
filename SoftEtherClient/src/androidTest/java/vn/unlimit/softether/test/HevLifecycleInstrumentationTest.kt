package vn.unlimit.softether.test

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import hev.htproxy.TProxyService
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Hermetic lifecycle test for the patched Hev 2.20.0 JNI runtime.
 *
 * It uses a SOCK_DGRAM socketpair instead of a real VPN TUN descriptor and
 * never sends traffic to the network. The native descriptor remains owned by
 * this test and is closed only after TProxyStopService has joined its worker.
 */
@RunWith(AndroidJUnit4::class)
class HevLifecycleInstrumentationTest {
    companion object {
        private const val STOPPED = 0
        private const val STARTING = 1
        private const val READY = 2
        private const val STOPPING = 3
        private const val FAILED = 4
    }

    private fun awaitState(expected: Int, timeoutMs: Long = 5_000): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (TProxyService.TProxyGetState() == expected) return true
            SystemClock.sleep(20)
        }
        return TProxyService.TProxyGetState() == expected
    }

    private fun configFile(contents: String): File {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return File(context.cacheDir, "hev-test-${System.nanoTime()}.yml").apply {
            writeText(contents)
        }
    }

    @Test
    fun readinessRequiresSuccessfulInitializationAndStopJoinsWorker() {
        val pair = NativePacketSocketPair.nativeCreate()
        assertNotNull("socketpair creation failed", pair)
        assertEquals(2, pair!!.size)
        val hevFd = pair[0]
        val appFd = pair[1]
        val valid = configFile(
            """
            tunnel:
              name: tun0
              mtu: 1500
              ipv4: 198.18.0.1
              ipv6: 'fc00::1'
              icmp: 'off'
            socks5:
              port: 10999
              address: 127.0.0.1
              udp: 'udp'
            """.trimIndent()
        )
        try {
            assertTrue("Hev worker thread did not start",
                TProxyService.TProxyStartService(valid.absolutePath, hevFd))
            val ready = awaitState(READY)
            assertTrue(
                "Hev never reached READY; state=${TProxyService.TProxyGetState()}, " +
                    "error=${TProxyService.TProxyGetLastError()}",
                ready
            )
            assertTrue("TProxyIsRunning must mean READY", TProxyService.TProxyIsRunning())

            assertTrue("Hev stop failed", TProxyService.TProxyStopService())
            assertTrue("Hev worker did not stop", awaitState(STOPPED))
            assertEquals(0, TProxyService.TProxyGetLastError())
        } finally {
            // TProxyStopService joins the native worker before the caller closes
            // its externally supplied descriptor.
            if (TProxyService.TProxyGetState() == READY ||
                TProxyService.TProxyGetState() == STARTING ||
                TProxyService.TProxyGetState() == STOPPING) {
                TProxyService.TProxyStopService()
            }
            NativePacketSocketPair.nativeClose(hevFd)
            NativePacketSocketPair.nativeClose(appFd)
            valid.delete()
        }
    }

    @Test
    fun malformedConfigurationMustNotReportReady() {
        val pair = NativePacketSocketPair.nativeCreate()
        assertNotNull(pair)
        val hevFd = pair!![0]
        val appFd = pair[1]
        val invalid = configFile("tunnel: [this is not valid YAML")
        try {
            assertTrue("Hev worker thread did not start",
                TProxyService.TProxyStartService(invalid.absolutePath, hevFd))
            assertTrue(
                "Malformed configuration did not transition to FAILED",
                awaitState(FAILED)
            )
            assertTrue("Failed startup must not be reported as running",
                !TProxyService.TProxyIsRunning())
            assertTrue("Failure should expose a native error",
                TProxyService.TProxyGetLastError() != 0)
            // Reap the failed worker while preserving FAILED for diagnostics.
            TProxyService.TProxyStopService()
            assertEquals(FAILED, TProxyService.TProxyGetState())
        } finally {
            TProxyService.TProxyStopService()
            NativePacketSocketPair.nativeClose(hevFd)
            NativePacketSocketPair.nativeClose(appFd)
            invalid.delete()
        }
    }

    @Test
    fun closedPacketDescriptorMustFailStartup() {
        val pair = NativePacketSocketPair.nativeCreate()
        assertNotNull(pair)
        val hevFd = pair!![0]
        val appFd = pair[1]
        val valid = configFile(
            """
            tunnel:
              name: tun0
              mtu: 1500
              ipv4: 198.18.0.1
              ipv6: 'fc00::1'
              icmp: 'off'
            socks5:
              port: 10999
              address: 127.0.0.1
              udp: 'udp'
            """.trimIndent()
        )
        // The fd is intentionally invalid before Hev receives it.
        NativePacketSocketPair.nativeClose(hevFd)
        try {
            assertTrue("Hev worker thread did not start",
                TProxyService.TProxyStartService(valid.absolutePath, hevFd))
            assertTrue(
                "Closed descriptor was incorrectly accepted as READY",
                awaitState(FAILED)
            )
            assertTrue(TProxyService.TProxyGetLastError() != 0)
            TProxyService.TProxyStopService()
            assertEquals(FAILED, TProxyService.TProxyGetState())
        } finally {
            TProxyService.TProxyStopService()
            NativePacketSocketPair.nativeClose(appFd)
            valid.delete()
        }
    }

    @Test
    fun immediateStopDuringStartupIsSafeAcrossRepeatedRestarts() {
        repeat(5) { index ->
            val pair = NativePacketSocketPair.nativeCreate()
            assertNotNull("socketpair creation failed at iteration $index", pair)
            val fds = pair!!
            val valid = configFile(
                """
                tunnel:
                  name: tun0
                  mtu: 1500
                  ipv4: 198.18.0.1
                  ipv6: 'fc00::1'
                  icmp: 'off'
                socks5:
                  port: 10999
                  address: 127.0.0.1
                  udp: 'udp'
                """.trimIndent()
            )
            try {
                assertTrue("start rejected at iteration $index",
                    TProxyService.TProxyStartService(valid.absolutePath, fds[0]))
                // Deliberately stop without waiting for READY to stress the
                // STARTING -> STOPPING / READY -> STOPPING race.
                assertTrue("stop rejected at iteration $index",
                    TProxyService.TProxyStopService())
                assertTrue(
                    "worker did not reach STOPPED at iteration $index; " +
                        "state=${TProxyService.TProxyGetState()}, " +
                        "error=${TProxyService.TProxyGetLastError()}",
                    awaitState(STOPPED)
                )
                assertTrue("service still reports running at iteration $index",
                    !TProxyService.TProxyIsRunning())
            } finally {
                TProxyService.TProxyStopService()
                NativePacketSocketPair.nativeClose(fds[0])
                NativePacketSocketPair.nativeClose(fds[1])
                valid.delete()
            }
        }
    }

    @Test
    fun repeatedStartStopCyclesReturnToStoppedWithoutLeakingCallerFd() {
        val pair = NativePacketSocketPair.nativeCreate()
        assertNotNull(pair)
        val hevFd = pair!![0]
        val appFd = pair[1]
        val valid = configFile(
            """
            tunnel:
              name: tun0
              mtu: 1500
              ipv4: 198.18.0.1
              ipv6: 'fc00::1'
              icmp: 'off'
            socks5:
              port: 10999
              address: 127.0.0.1
              udp: 'udp'
            """.trimIndent()
        )
        try {
            repeat(3) { cycle ->
                assertTrue("start failed at cycle $cycle",
                    TProxyService.TProxyStartService(valid.absolutePath, hevFd))
                assertTrue("READY not reached at cycle $cycle", awaitState(READY))
                assertTrue("stop failed at cycle $cycle", TProxyService.TProxyStopService())
                assertTrue("STOPPED not reached at cycle $cycle", awaitState(STOPPED))
            }
            // The adapter owns neither socketpair endpoint; both remain valid
            // until the test closes them after the native worker has joined.
            assertEquals(0, TProxyService.TProxyGetLastError())
        } finally {
            TProxyService.TProxyStopService()
            NativePacketSocketPair.nativeClose(hevFd)
            NativePacketSocketPair.nativeClose(appFd)
            valid.delete()
        }
    }

    @Test
    fun closedPacketDescriptorMustFailInitialization() {
        val pair = NativePacketSocketPair.nativeCreate()
        assertNotNull(pair)
        val hevFd = pair!![0]
        val appFd = pair[1]
        val valid = configFile(
            """
            tunnel:
              name: tun0
              mtu: 1500
              ipv4: 198.18.0.1
              ipv6: 'fc00::1'
              icmp: 'off'
            socks5:
              port: 10999
              address: 127.0.0.1
              udp: 'udp'
            """.trimIndent()
        )
        try {
            NativePacketSocketPair.nativeClose(hevFd)
            assertTrue("Hev worker thread did not start",
                TProxyService.TProxyStartService(valid.absolutePath, hevFd))
            assertTrue("Closed fd was incorrectly accepted as READY", awaitState(FAILED))
            assertTrue("Closed fd failure did not expose errno",
                TProxyService.TProxyGetLastError() != 0)
            TProxyService.TProxyStopService()
            assertEquals(FAILED, TProxyService.TProxyGetState())
        } finally {
            TProxyService.TProxyStopService()
            NativePacketSocketPair.nativeClose(appFd)
            valid.delete()
        }
    }

}
