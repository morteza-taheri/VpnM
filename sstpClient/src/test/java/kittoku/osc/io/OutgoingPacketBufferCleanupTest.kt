package kittoku.osc.io

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class OutgoingPacketBufferCleanupTest {
    @Test
    fun clearsConsumedAndUnconsumedDatagramBytesBeforeReuse() {
        val buffer = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4, 5, 6))
        buffer.position(2)
        buffer.limit(5)

        clearOutgoingPacketBuffer(buffer)

        assertArrayEquals(byteArrayOf(0, 0, 0, 0, 0, 0), buffer.array())
        assertEquals(0, buffer.position())
        assertEquals(buffer.capacity(), buffer.limit())
    }

    @Test
    fun safelyIgnoresReadOnlyAndDirectBuffers() {
        clearOutgoingPacketBuffer(ByteBuffer.allocateDirect(8))
        clearOutgoingPacketBuffer(ByteBuffer.allocate(8).asReadOnlyBuffer())
    }
}
