package vn.unlimit.vpngate.automode

import android.os.Handler
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class AutoModeMainLooperDispatchTest {

    private val mainHandler = Handler(Looper.getMainLooper())

    @Test
    fun teardownDispatchRunsAfterEarlierMainLooperConnectWork() {
        val order = Collections.synchronizedList(mutableListOf<String>())
        val finished = CountDownLatch(1)

        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            order += "main-barrier"
        }

        assertTrue(mainHandler.post { order += "connect-request" })

        postAutoModeTeardown(
            post = mainHandler::post,
            dispatch = { order += "disconnect-request" },
            releaseGate = {
                order += "gate-released"
                finished.countDown()
            },
        )

        assertTrue("Main looper did not drain queued work", finished.await(5, TimeUnit.SECONDS))
        assertEquals(
            listOf("main-barrier", "connect-request", "disconnect-request", "gate-released"),
            order.toList(),
        )
    }

    @Test
    fun rejectedMainLooperPostReleasesAdmissionGateWithoutDispatch() {
        val dispatched = Collections.synchronizedList(mutableListOf<Boolean>())
        val released = CountDownLatch(1)

        postAutoModeTeardown(
            post = { false },
            dispatch = { dispatched += true },
            releaseGate = { released.countDown() },
        )

        assertTrue(released.await(1, TimeUnit.SECONDS))
        assertTrue(dispatched.isEmpty())
    }
}
