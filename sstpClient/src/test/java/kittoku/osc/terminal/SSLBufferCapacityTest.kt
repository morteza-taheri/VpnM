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
    fun clearsPlaintextBytesAndResetsBufferBounds() {
        val buffer = ByteBuffer.allocate(4)
        buffer.put(byteArrayOf(0x11, 0x22, 0x33, 0x44))
        buffer.flip()

        clearByteBufferContents(buffer)

        assertEquals(listOf<Byte>(0, 0, 0, 0), buffer.array().toList())
        assertEquals(0, buffer.position())
        assertEquals(0, buffer.limit())
    }

    @Test
    fun detectsExpiredAbsoluteSetupDeadline() {
        assertEquals(true, isSetupDeadlineExceeded(100L, 100L))
        assertEquals(true, isSetupDeadlineExceeded(100L, 101L))
        assertEquals(false, isSetupDeadlineExceeded(100L, 99L))
        assertEquals(false, isSetupDeadlineExceeded(0L, Long.MAX_VALUE))
    }

    @Test
    fun capsBlockingReadTimeoutToRemainingSetupDeadline() {
        assertEquals(10_000, setupReadTimeoutMillis(20_000_000_000L, 0L))
        assertEquals(1, setupReadTimeoutMillis(1_000_000L, 500_001L))
        assertEquals(null, setupReadTimeoutMillis(0L, Long.MAX_VALUE))
    }

    @Test
    fun rejectsReadWhenAbsoluteSetupDeadlineHasExpired() {
        try {
            setupReadTimeoutMillis(100L, 100L)
            throw AssertionError("Expected an expired setup deadline to be rejected")
        } catch (_: java.net.SocketTimeoutException) {
            // Expected: a blocking socket read must not outlive the deadline.
        }
    }
}
