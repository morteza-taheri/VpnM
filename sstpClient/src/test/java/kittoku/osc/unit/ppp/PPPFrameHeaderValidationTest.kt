package kittoku.osc.unit.ppp

import kittoku.osc.debug.ParsingDataUnitException
import kittoku.osc.unit.sstp.SSTP_PACKET_TYPE_DATA
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer

class PPPFrameHeaderValidationTest {
    private fun frame(innerLength: Int = 4, outerLength: Int = 12, type: Short = SSTP_PACKET_TYPE_DATA): ByteBuffer {
        return ByteBuffer.allocate(12).apply {
            putShort(type)
            putShort(outerLength.toShort())
            putShort(PPP_HDLC_HEADER)
            putShort(PPP_PROTOCOL_LCP)
            put(LCP_CODE_CONFIGURE_REQUEST)
            put(7)
            putShort(innerLength.toShort())
            flip()
        }
    }

    @Test
    fun acceptsConsistentMinimalLcpFrame() {
        val request = LCPConfigureRequest()
        request.read(frame())
        assertEquals(7.toByte(), request.id)
        assertEquals(0, request.options.allOptions.size)
    }

    @Test
    fun rejectsTruncatedHeaderAndInvalidOuterType() {
        assertThrows(ParsingDataUnitException::class.java) {
            LCPConfigureRequest().read(ByteBuffer.wrap(byteArrayOf(1, 2, 3)))
        }
        assertThrows(ParsingDataUnitException::class.java) {
            LCPConfigureRequest().read(frame(type = 0x1001))
        }
    }

    @Test
    fun rejectsShortOuterLengthAndMismatchedInnerLength() {
        assertThrows(ParsingDataUnitException::class.java) {
            LCPConfigureRequest().read(frame(outerLength = 8))
        }
        assertThrows(ParsingDataUnitException::class.java) {
            LCPConfigureRequest().read(frame(innerLength = 3))
        }
    }
}
