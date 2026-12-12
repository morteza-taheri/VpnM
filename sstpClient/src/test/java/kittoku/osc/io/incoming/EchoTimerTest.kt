package kittoku.osc.io.incoming

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EchoTimerTest {
    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonPositiveInterval() {
        EchoTimer(0L) { }
    }

    @Test
    fun sendsEchoOnlyOnceWhileWaitingForReply() = runBlocking {
        var now = 100L
        var sent = 0
        val timer = EchoTimer(20L, { now }, { sent++ })

        timer.tick()
        now = 120L
        assertTrue(timer.checkAlive())
        assertEquals(1, sent)

        now = 130L
        assertTrue(timer.checkAlive())
        assertEquals(1, sent)
    }

    @Test
    fun timesOutAfterEchoHasGoneUnanswered() = runBlocking {
        var now = 0L
        var sent = 0
        val timer = EchoTimer(20L, { now }, { sent++ })

        timer.tick()
        now = 20L
        assertTrue(timer.checkAlive())
        now = 39L
        assertTrue(timer.checkAlive())
        now = 40L
        assertFalse(timer.checkAlive())
        assertEquals(1, sent)
    }

    @Test
    fun receivedTrafficResetsPendingEchoAndDeadline() = runBlocking {
        var now = 0L
        var sent = 0
        val timer = EchoTimer(20L, { now }, { sent++ })

        timer.tick()
        now = 20L
        assertTrue(timer.checkAlive())
        now = 35L
        timer.tick()

        now = 54L
        assertTrue(timer.checkAlive())
        assertEquals(1, sent)
        now = 55L
        assertTrue(timer.checkAlive())
        assertEquals(2, sent)
    }

    @Test
    fun clockCanAdvanceAcrossLargeMonotonicValues() = runBlocking {
        var now = Long.MAX_VALUE - 10L
        var sent = 0
        val timer = EchoTimer(20L, { now }, { sent++ })

        timer.tick()
        now = Long.MIN_VALUE + 9L
        assertTrue(timer.checkAlive())
        assertEquals(1, sent)
    }
}
