package kittoku.osc.client.ppp

import kittoku.osc.unit.ppp.LCPEchoRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class LcpEchoReplyTest {
    @Test
    fun replyReflectsIdentifierMagicNumberAndPeerData() {
        val request = LCPEchoRequest().also {
            it.id = 0x6A
            it.magicNumber = 0x12345678
            it.holder = byteArrayOf(0x01, 0x02, 0x7F, 0x00)
        }

        val reply = createLcpEchoReply(request)

        assertEquals(request.id, reply.id)
        assertEquals(request.magicNumber, reply.magicNumber)
        assertArrayEquals(request.holder, reply.holder)
    }

    @Test
    fun replyOwnsACopyOfPeerData() {
        val request = LCPEchoRequest().also {
            it.holder = byteArrayOf(1, 2, 3)
        }

        val reply = createLcpEchoReply(request)
        request.holder[0] = 9

        assertArrayEquals(byteArrayOf(1, 2, 3), reply.holder)
    }
}
