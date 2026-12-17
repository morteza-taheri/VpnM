package kittoku.osc.terminal

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class PendingApplicationDataTest {
    private fun ownedPendingBuffer(pending: PendingApplicationData): ByteBuffer {
        val field = PendingApplicationData::class.java.getDeclaredField("pending")
        field.isAccessible = true
        return field.get(pending) as ByteBuffer
    }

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
    fun retainsRemainderWhenDestinationCanOnlyDrainPartOfPendingData() {
        val pending = PendingApplicationData()
        pending.store(ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4, 5)))

        val first = ByteBuffer.allocate(2).also { it.limit(0) }
        assertEquals(2, pending.drainTo(first))
        val firstBytes = ByteArray(first.remaining())
        first.get(firstBytes)
        assertArrayEquals(byteArrayOf(1, 2), firstBytes)

        val second = ByteBuffer.allocate(3).also { it.limit(0) }
        assertEquals(3, pending.drainTo(second))
        val secondBytes = ByteArray(second.remaining())
        second.get(secondBytes)
        assertArrayEquals(byteArrayOf(3, 4, 5), secondBytes)

        val empty = ByteBuffer.allocate(3).also { it.limit(0) }
        assertEquals(0, pending.drainTo(empty))
    }

    @Test
    fun appendsPendingBytesAfterExistingUnreadDestinationBytes() {
        val pending = PendingApplicationData()
        pending.store(ByteBuffer.wrap(byteArrayOf(3, 4)))

        val destination = ByteBuffer.allocate(8)
        destination.put(byteArrayOf(1, 2))
        destination.flip()

        assertEquals(2, pending.drainTo(destination))
        val actual = ByteArray(destination.remaining())
        destination.get(actual)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), actual)
    }

    @Test
    fun clearsUnconsumedPendingApplicationBytes() {
        val pending = PendingApplicationData()
        val original = byteArrayOf(7, 8, 9, 10)
        pending.store(ByteBuffer.wrap(original))
        val ownedBuffer = ownedPendingBuffer(pending)
        assertArrayEquals(original, ownedBuffer.array())

        pending.clear()

        assertArrayEquals(ByteArray(original.size), ownedBuffer.array())
        val destination = ByteBuffer.allocate(8).also { it.limit(0) }
        assertEquals(0, pending.drainTo(destination))
    }

    @Test
    fun wipesOwnedBufferAfterAllPendingBytesAreDrained() {
        val pending = PendingApplicationData()
        val original = byteArrayOf(11, 12, 13, 14)
        pending.store(ByteBuffer.wrap(original))
        val ownedBuffer = ownedPendingBuffer(pending)

        val destination = ByteBuffer.allocate(original.size).also { it.limit(0) }
        assertEquals(original.size, pending.drainTo(destination))

        assertArrayEquals(ByteArray(original.size), ownedBuffer.array())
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
