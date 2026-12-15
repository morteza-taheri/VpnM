package kittoku.osc.io.incoming

import kotlinx.coroutines.channels.Channel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IncomingAuthFrameOfferTest {
    @Test fun acceptedFrameTransfersOwnershipToMailbox() {
        val mailbox = Channel<Int>(Channel.UNLIMITED)
        var disposed = false
        assertTrue(offerAuthFrameOrDispose(mailbox, 7) { disposed = true })
        assertFalse(disposed)
        assertEquals(7, mailbox.tryReceive().getOrNull())
    }

    @Test fun missingOrClosedMailboxDisposesFrame() {
        var disposed = 0
        assertFalse(offerAuthFrameOrDispose<Int>(null, 1) { disposed++ })
        val closed = Channel<Int>(Channel.UNLIMITED).also { it.close() }
        assertFalse(offerAuthFrameOrDispose(closed, 2) { disposed++ })
        assertEquals(2, disposed)
    }

    @Test fun fullMailboxDoesNotSuspendAndDisposesRejectedFrame() {
        val mailbox = Channel<Int>(0)
        var disposed = false
        assertFalse(offerAuthFrameOrDispose(mailbox, 3) { disposed = true })
        assertTrue(disposed)
        mailbox.close()
    }
}
