package kittoku.osc.io.incoming

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PppEchoTrackerTest {
    @Test
    fun acceptsOnlyTheOutstandingIdentifier() {
        val tracker = PppEchoTracker()
        tracker.markSent(0x2A)

        assertFalse(tracker.acceptReply(0x2B))
        assertTrue(tracker.acceptReply(0x2A))
    }

    @Test
    fun rejectsDuplicateReplyAfterOutstandingRequestWasConsumed() {
        val tracker = PppEchoTracker()
        tracker.markSent(0x07)

        assertTrue(tracker.acceptReply(0x07))
        assertFalse(tracker.acceptReply(0x07))
    }

    @Test
    fun validOtherTrafficInvalidatesOutstandingReply() {
        val tracker = PppEchoTracker()
        tracker.markSent(0x11)

        tracker.clear()

        assertFalse(tracker.acceptReply(0x11))
    }

    @Test
    fun newerRequestReplacesPreviousIdentifier() {
        val tracker = PppEchoTracker()
        tracker.markSent(0x01)
        tracker.markSent(0x02)

        assertFalse(tracker.acceptReply(0x01))
        assertTrue(tracker.acceptReply(0x02))
    }
}
