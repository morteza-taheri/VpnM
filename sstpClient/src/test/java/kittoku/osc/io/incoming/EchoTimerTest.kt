package kittoku.osc.io.incoming

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EchoTimerTest {
    @Test
    fun echoWaitUsesMonotonicElapsedTimeAndExpiresAtItsDeadline() = runBlocking {
        var nowNanos = 0L
        var echoCount = 0
        val intervalMs = 20_000L
        val intervalNanos = intervalMs * 1_000_000L
        val timer = EchoTimer(
            interval = intervalMs,
            echoFunction = { echoCount++ },
            nowNanos = { nowNanos },
        )

        timer.tick()
        nowNanos = intervalNanos + 1L

        assertTrue(timer.checkAlive())
        assertEquals(1, echoCount)
        assertTrue(timer.checkAlive())
        assertEquals(1, echoCount)

        nowNanos += intervalNanos + 1L
        assertFalse(timer.checkAlive())
        assertEquals(1, echoCount)
    }

    @Test
    fun inboundTickRestartsTheElapsedWindowAndClearsOutstandingEcho() = runBlocking {
        var nowNanos = 0L
        var echoCount = 0
        val intervalMs = 20_000L
        val intervalNanos = intervalMs * 1_000_000L
        val timer = EchoTimer(
            interval = intervalMs,
            echoFunction = { echoCount++ },
            nowNanos = { nowNanos },
        )

        timer.tick()
        nowNanos = intervalNanos + 1L
        assertTrue(timer.checkAlive())
        assertEquals(1, echoCount)

        nowNanos += 5_000_000_000L
        timer.tick()
        nowNanos += intervalNanos + 1L

        assertTrue(timer.checkAlive())
        assertEquals(2, echoCount)
    }
}
