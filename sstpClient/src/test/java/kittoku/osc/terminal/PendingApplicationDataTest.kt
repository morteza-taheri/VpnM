package kittoku.osc.terminal

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class PendingApplicationDataTest {
    @Test
    fun preservesBytesFollowingHttpHeaderInOriginalOrderAcrossReads() {
        val httpHeader = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"
            .toByteArray(Charsets.US_ASCII)
        val firstFrame = byteArrayOf(0x10, 0x11, 0x12, 0x13)
        val secondFrame = byteArrayOf(0x20, 0x21, 0x22)

        val decrypted = ByteBuffer.allocate(httpHeader.size + firstFrame.size + secondFrame.size)
        decrypted.put(httpHeader)
        decrypted.put(firstFrame)
        decrypted.put(secondFrame)
        decrypted.flip()
        decrypted.position(httpHeader.size)

        val pending = PendingApplicationData()
        pending.store(decrypted)
        assertEquals(0, decrypted.remaining())

        val firstRead = ByteBuffer.allocate(4).also { it.limit(0) }
        assertEquals(4, pending.drainTo(firstRead))
        val firstActual = ByteArray(firstRead.remaining())
        firstRead.get(firstActual)
        assertArrayEquals(firstFrame, firstActual)

        val secondRead = ByteBuffer.allocate(4).also { it.limit(0) }
        assertEquals(3, pending.drainTo(secondRead))
        val secondActual = ByteArray(secondRead.remaining())
        secondRead.get(secondActual)
        assertArrayEquals(secondFrame, secondActual)

        val emptyRead = ByteBuffer.allocate(4).also { it.limit(0) }
        assertEquals(0, pending.drainTo(emptyRead))
    }

    @Test
    fun doesNotOverwriteUnconsumedPendingBytes() {
        val pending = PendingApplicationData()
        pending.store(ByteBuffer.wrap(byteArrayOf(1, 2, 3)))

        try {
            pending.store(ByteBuffer.wrap(byteArrayOf(4)))
            throw AssertionError("Expected pending data overwrite to be rejected")
        } catch (_: IllegalStateException) {
            // Expected: a second producer must not silently discard stream bytes.
        }
    }
}
