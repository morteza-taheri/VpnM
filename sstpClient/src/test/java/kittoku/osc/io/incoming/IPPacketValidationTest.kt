package kittoku.osc.io.incoming

import kittoku.osc.unit.ppp.PPP_PROTOCOL_IP
import kittoku.osc.unit.ppp.PPP_PROTOCOL_IPv6
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class IPPacketValidationTest {
    private fun frame(ip: ByteArray, protocol: Short = PPP_PROTOCOL_IP): ByteBuffer {
        val size = 8 + ip.size
        return ByteBuffer.allocate(size).apply {
            putShort(0x1000)
            putShort(size.toShort())
            putShort(0xFF03.toShort())
            putShort(protocol)
            put(ip)
            flip()
        }
    }

    private fun ipv4(totalLength: Int = 20, firstByte: Int = 0x45): ByteArray {
        return ByteArray(20).also {
            it[0] = firstByte.toByte()
            it[2] = (totalLength ushr 8).toByte()
            it[3] = totalLength.toByte()
        }
    }

    @Test
    fun acceptsWellFormedMinimalIpv4AndIpv6Packets() {
        assertTrue(isValidIPDataFrame(PPP_PROTOCOL_IP, 28, frame(ipv4())))
        val ipv6 = ByteArray(40).also { it[0] = 0x60 }
        assertTrue(isValidIPDataFrame(PPP_PROTOCOL_IPv6, 48, frame(ipv6, PPP_PROTOCOL_IPv6)))
    }

    @Test
    fun rejectsIpv4WrongVersionHeaderLengthAndTotalLength() {
        assertFalse(isValidIPDataFrame(PPP_PROTOCOL_IP, 28, frame(ipv4(firstByte = 0x65))))
        assertFalse(isValidIPDataFrame(PPP_PROTOCOL_IP, 28, frame(ipv4(firstByte = 0x44))))
        assertFalse(isValidIPDataFrame(PPP_PROTOCOL_IP, 28, frame(ipv4(totalLength = 19))))
        assertFalse(isValidIPDataFrame(PPP_PROTOCOL_IP, 28, frame(ipv4(totalLength = 21))))
    }

    @Test
    fun rejectsTruncatedAndLengthMismatchedIpv6Packets() {
        assertFalse(isValidIPDataFrame(PPP_PROTOCOL_IPv6, 28, frame(ByteArray(20))))
        val ipv6 = ByteArray(40).also {
            it[0] = 0x60
            it[5] = 1
        }
        assertFalse(isValidIPDataFrame(PPP_PROTOCOL_IPv6, 48, frame(ipv6, PPP_PROTOCOL_IPv6)))
    }

    @Test
    fun rejectsFrameSizeAndProtocolMismatch() {
        assertFalse(isValidIPDataFrame(PPP_PROTOCOL_IP, 7, frame(ipv4())))
        assertFalse(isValidIPDataFrame(PPP_PROTOCOL_IPv6, 28, frame(ipv4())))
    }
    @Test
    fun enforcesTheNegotiatedPppInformationFieldMruAndRfcMinimumReceiveFloor() {
        // RFC 1661 requires every implementation to keep receiving at least
        // the default 1500-octet Information field even if it requested less.
        assertTrue(isWithinNegotiatedPppMru(8 + 1500, negotiatedMru = 1000))
        assertFalse(isWithinNegotiatedPppMru(8 + 1501, negotiatedMru = 1000))

        // A larger negotiated local MRU raises the accepted receive ceiling.
        assertTrue(isWithinNegotiatedPppMru(8 + 2000, negotiatedMru = 2000))
        assertFalse(isWithinNegotiatedPppMru(8 + 2001, negotiatedMru = 2000))
        assertFalse(isWithinNegotiatedPppMru(7, negotiatedMru = 1500))
        assertFalse(isWithinNegotiatedPppMru(8, negotiatedMru = -1))
    }

}
