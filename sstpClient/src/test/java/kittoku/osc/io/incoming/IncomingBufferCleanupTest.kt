package kittoku.osc.io.incoming

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class IncomingBufferCleanupTest {
    @Test
    fun clearsOnlyConsumedFrameAndPreservesCoalescedFrame() {
        val buffer = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4, 5, 6))

        clearByteBufferRange(buffer, 0, 3)

        assertArrayEquals(byteArrayOf(0, 0, 0, 4, 5, 6), buffer.array())
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsRangeOutsideBufferCapacity() {
        clearByteBufferRange(ByteBuffer.allocate(4), 1, 5)
    }
}
