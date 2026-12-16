package kittoku.osc.unit.ppp

import kittoku.osc.unit.ppp.option.AuthOption
import kittoku.osc.unit.ppp.option.UnknownOption
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class FramePayloadCleanupTest {
    @Test
    fun lcpDataFramePayloadIsZeroedAndDetached() {
        val frame = LCPProtocolReject()
        val payload = byteArrayOf(1, 2, 3, 4)
        frame.holder = payload

        frame.clearPayloadData()

        assertArrayEquals(byteArrayOf(0, 0, 0, 0), payload)
        assertEquals(0, frame.holder.size)
    }

    @Test
    fun configureFrameDisposesKnownAndUnknownOptionPayloads() {
        val frame = LCPConfigureRequest()
        val auth = AuthOption()
        val authPayload = byteArrayOf(5, 6)
        auth.holder = authPayload
        val unknown = UnknownOption(0x7f)
        val unknownPayload = byteArrayOf(7, 8, 9)
        unknown.holder = unknownPayload
        frame.options.authOption = auth
        frame.options.unknownOptions = listOf(unknown)

        frame.clearPayloadData()

        assertArrayEquals(byteArrayOf(0, 0), authPayload)
        assertArrayEquals(byteArrayOf(0, 0, 0), unknownPayload)
        assertEquals(0, auth.holder.size)
        assertEquals(0, unknown.holder.size)
        assertEquals(0, frame.options.unknownOptions.size)
    }

    @Test
    fun echoFramePayloadIsZeroedAndDetached() {
        val frame = LCPEchoRequest()
        val payload = byteArrayOf(10, 11)
        frame.holder = payload

        frame.clearPayloadData()

        assertArrayEquals(byteArrayOf(0, 0), payload)
        assertEquals(0, frame.holder.size)
    }
}
