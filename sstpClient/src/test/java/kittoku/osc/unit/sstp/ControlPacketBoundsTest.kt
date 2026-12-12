package kittoku.osc.unit.sstp

import kittoku.osc.debug.ParsingDataUnitException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer

class ControlPacketBoundsTest {
    private fun control(type: Short, length: Int, attributes: Int = 0, actualLength: Int = length): ByteBuffer {
        return ByteBuffer.allocate(maxOf(actualLength, 8)).apply {
            putShort(SSTP_PACKET_TYPE_CONTROL)
            putShort(length.toShort())
            putShort(type)
            putShort(attributes.toShort())
            flip()
        }
    }

    @Test
    fun acceptsExactEchoRequestAndRejectsInconsistentHeader() {
        val valid = SstpEchoRequest()
        valid.read(control(SSTP_MESSAGE_TYPE_ECHO_REQUEST, 8))
        assertEquals(8, valid.length)

        assertThrows(ParsingDataUnitException::class.java) {
            SstpEchoRequest().read(control(SSTP_MESSAGE_TYPE_ECHO_REQUEST, 7))
        }
        assertThrows(ParsingDataUnitException::class.java) {
            SstpEchoRequest().read(control(SSTP_MESSAGE_TYPE_ECHO_REQUEST, 12, actualLength = 8))
        }
        assertThrows(ParsingDataUnitException::class.java) {
            SstpEchoRequest().read(control(SSTP_MESSAGE_TYPE_ECHO_REQUEST, 8, 1))
        }
    }

    @Test
    fun rejectsControlPacketTypeMismatch() {
        assertThrows(ParsingDataUnitException::class.java) {
            SstpEchoRequest().read(control(SSTP_MESSAGE_TYPE_CALL_ABORT, 8))
        }
    }

    @Test
    fun attributeDecoderRejectsBadReservedIdAndLength() {
        assertThrows(ParsingDataUnitException::class.java) {
            EncapsulatedProtocolId().read(ByteBuffer.wrap(byteArrayOf(1, 1, 0, 6, 0, 1)))
        }
        assertThrows(ParsingDataUnitException::class.java) {
            EncapsulatedProtocolId().read(ByteBuffer.wrap(byteArrayOf(0, 1, 0, 5, 0, 1)))
        }
        assertThrows(ParsingDataUnitException::class.java) {
            EncapsulatedProtocolId().read(ByteBuffer.wrap(byteArrayOf(0, 1, 0, 6, 0)))
        }
    }


    @Test
    fun statusInfoRequiresZeroReservedBytes() {
        val valid = byteArrayOf(0, 2, 0, 12, 0, 0, 0, 0, 0, 0, 0, 0)
        StatusInfo().read(ByteBuffer.wrap(valid))

        val invalid = valid.copyOf().also { it[4] = 1 }
        assertThrows(ParsingDataUnitException::class.java) {
            StatusInfo().read(ByteBuffer.wrap(invalid))
        }
    }

    @Test
    fun rejectsStatusInfoOutsidePermittedLength() {
        assertThrows(ParsingDataUnitException::class.java) {
            StatusInfo().read(ByteBuffer.wrap(byteArrayOf(0, 2, 0, 11, 0, 0, 0, 0, 0, 0, 0)))
        }
        assertThrows(ParsingDataUnitException::class.java) {
            StatusInfo().read(ByteBuffer.wrap(ByteArray(4 + 12 + 65).also {
                it[1] = 2
                it[3] = 81.toByte()
            }))
        }
    }
}
