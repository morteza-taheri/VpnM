package kittoku.osc.io.incoming

import kotlinx.coroutines.channels.Channel
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class IncomingMailboxRegistrationTest {
    @Test
    fun unregisteringOldOwnerDoesNotClearReplacementMailbox() {
        val oldMailbox = Channel<Int>(Channel.BUFFERED)
        val newMailbox = Channel<Int>(Channel.BUFFERED)

        val result = unregisterMailboxIfSame(newMailbox, oldMailbox)

        assertSame(newMailbox, result)
        oldMailbox.close()
        newMailbox.close()
    }

    @Test
    fun unregisteringCurrentOwnerClearsMailbox() {
        val mailbox = Channel<Int>(Channel.BUFFERED)

        val result = unregisterMailboxIfSame(mailbox, mailbox)

        assertNull(result)
        mailbox.close()
    }

    @Test
    fun unregisteringWhenNoMailboxIsRegisteredIsIdempotent() {
        val candidate = Channel<Int>(Channel.BUFFERED)

        val result = unregisterMailboxIfSame<Int>(null, candidate)

        assertNull(result)
        candidate.close()
    }
}
