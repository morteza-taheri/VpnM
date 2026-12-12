package kittoku.osc.terminal

import java.nio.ByteBuffer
import javax.net.ssl.SSLException
import org.junit.Assert.assertEquals
import org.junit.Test

class SSLBufferCapacityTest {
    @Test
    fun reportsRemainingWritableCapacity() {
        val buffer = ByteBuffer.allocate(8).also { it.limit(3) }
        assertEquals(5, requireTlsReadCapacity(buffer))
    }

    @Test
    fun rejectsFullBufferInsteadOfAllowingZeroLengthRead() {
        val buffer = ByteBuffer.allocate(8).also { it.limit(8) }

        try {
            requireTlsReadCapacity(buffer)
            throw AssertionError("Expected a full TLS buffer to be rejected")
        } catch (_: SSLException) {
            // Expected: callers must fail closed instead of reading zero bytes.
        }
    }

    @Test
    fun detectsExpiredAbsoluteSetupDeadline() {
        assertEquals(true, isSetupDeadlineExceeded(100L, 100L))
        assertEquals(true, isSetupDeadlineExceeded(100L, 101L))
        assertEquals(false, isSetupDeadlineExceeded(100L, 99L))
        assertEquals(false, isSetupDeadlineExceeded(0L, Long.MAX_VALUE))
    }
}
