package vn.unlimit.vpngate.automode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoModeTeardownDispatchGateTest {

    @Test
    fun acceptedDispatchKeepsGateUntilRunnableFinishes() {
        var queued: Runnable? = null
        var releases = 0
        var dispatches = 0

        postAutoModeTeardown(
            post = { runnable -> queued = runnable; true },
            dispatch = { dispatches++ },
            releaseGate = { releases++ },
        )

        assertEquals(0, dispatches)
        assertEquals(0, releases)
        queued!!.run()
        assertEquals(1, dispatches)
        assertEquals(1, releases)
    }

    @Test
    fun rejectedPostImmediatelyReleasesGate() {
        var releases = 0

        postAutoModeTeardown(
            post = { false },
            dispatch = { throw AssertionError("rejected work must not dispatch") },
            releaseGate = { releases++ },
        )

        assertEquals(1, releases)
    }

    @Test
    fun dispatchExceptionStillReleasesGateAndPropagates() {
        var queued: Runnable? = null
        var releases = 0
        val expected = IllegalStateException("service start rejected")

        postAutoModeTeardown(
            post = { runnable -> queued = runnable; true },
            dispatch = { throw expected },
            releaseGate = { releases++ },
        )

        var actual: Throwable? = null
        try {
            queued!!.run()
        } catch (failure: Throwable) {
            actual = failure
        }

        assertTrue(actual === expected)
        assertEquals(1, releases)
    }

    @Test
    fun postExceptionReleasesGateAndPropagates() {
        var releases = 0
        val expected = IllegalStateException("main looper rejected post")
        var actual: Throwable? = null

        try {
            postAutoModeTeardown(
                post = { throw expected },
                dispatch = { throw AssertionError("post failure must not dispatch") },
                releaseGate = { releases++ },
            )
        } catch (failure: Throwable) {
            actual = failure
        }

        assertTrue(actual === expected)
        assertEquals(1, releases)
    }

    @Test
    fun gateReleaseIsExactlyOnceWhenRunnableRuns() {
        var queued: Runnable? = null
        var releases = 0

        postAutoModeTeardown(
            post = { runnable -> queued = runnable; true },
            dispatch = {},
            releaseGate = { releases++ },
        )
        queued!!.run()

        assertEquals(1, releases)
    }
}
