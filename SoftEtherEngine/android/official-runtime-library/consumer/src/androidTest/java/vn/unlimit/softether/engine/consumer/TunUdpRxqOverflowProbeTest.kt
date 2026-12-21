package vn.unlimit.softether.engine.consumer

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * API 31+ diagnostic. The API-specific implementation is loaded reflectively
 * so API 24/29 test discovery does not resolve StructMsghdr/StructCmsghdr.
 *
 * Delivery loss and malformed datagrams are measurements, not immediate
 * abort conditions: all three receiver modes must run so the comparison is
 * complete. Invalid setup, worker failure, or incomplete TUN writes still fail.
 */
@RunWith(AndroidJUnit4::class)
class TunUdpRxqOverflowProbeTest {
    @Test(timeout = 90_000)
    fun comparesSocketOverflowCounterAcrossReceiverModes() {
        assumeTrue("SO_RXQ_OVFL diagnostic requires Android API 31+", Build.VERSION.SDK_INT >= 31)
        val helper = Class.forName(
            "vn.unlimit.softether.engine.consumer.TunUdpRxqOverflowApi31"
        )
        val method = helper.getMethod("run", android.content.Context::class.java)
        val result = method.invoke(null, InstrumentationRegistry.getInstrumentation().targetContext) as String
        Log.i(TAG, "RXQ_OVFL_DIAGNOSTIC_RESULT $result")
        val tiers = result.split(" || ")
        check(tiers.size == 3) {
            "Expected exactly three RXQ tier summaries, got ${tiers.size}: $result"
        }
        val invalidTiers = tiers.filterNot { Regex("""\\bvalid=true\\b""").containsMatchIn(it) }
        check(invalidTiers.isEmpty()) {
            "One or more RXQ tiers produced invalid/incomplete measurements: $result"
        }
    }

    private companion object {
        const val TAG = "VpnMTunRxqOvflProbe"
    }
}
