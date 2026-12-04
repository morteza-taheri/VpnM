package vn.unlimit.softether.test

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import vn.unlimit.softether.test.model.NativeTestResult

/**
 * Isolated packet-channel instrumentation test.
 *
 * Kept separate from NativeConnectionTest because that suite's @BeforeClass
 * discovers live VPNGate servers. This test is hermetic and requires no
 * external server or active VPN connection.
 */
@RunWith(AndroidJUnit4::class)
class PacketSocketPairInstrumentationTest {
    companion object {
        private const val TAG = "PacketSocketPairTest"

        init {
            System.loadLibrary("softether")
            System.loadLibrary("softether_test")
        }
    }

    private external fun nativeTestPacketSocketPairRoundTrip(): NativeTestResult

    @Test
    fun packetSocketPairPreservesPacketsInBothDirections() {
        Log.d(TAG, "Running SOCK_DGRAM packet socketpair round-trip test")
        val result = nativeTestPacketSocketPairRoundTrip()
        assertTrue(
            "Packet socketpair failed: ${result.errorMessage} (code: ${result.errorCode})",
            result.success
        )
        Log.d(TAG, "Packet socketpair passed: ${result.errorMessage}")
    }
}
