package vn.unlimit.routing

import org.junit.Assert.*
import org.junit.Test

class DnsResponseParserTest {
    @Test fun parsesCompressedAAnswerAndTtl() {
        // Query: example.ir A; response answer owner is a compression pointer to QNAME.
        val packet = byteArrayOf(
            0x12, 0x34, 0x81.toByte(), 0x80.toByte(), 0, 1, 0, 1, 0, 0, 0, 0,
            7, *"example".toByteArray(), 2, *"ir".toByteArray(), 0, 0, 1, 0, 1,
            0xc0.toByte(), 0x0c, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 1, 2, 3, 4,
        )
        val parsed = DnsResponseParser.parse(packet)!!
        assertEquals(listOf("example.ir"), parsed.questions)
        assertEquals(1, parsed.addresses.size)
        assertEquals("1.2.3.4", parsed.addresses.single().address)
        assertEquals(60L, parsed.addresses.single().ttlSeconds)
    }

    @Test fun rejectsTruncatedAndNonResponsePackets() {
        assertNull(DnsResponseParser.parse(byteArrayOf(1, 2, 3)))
        val query = ByteArray(12)
        query[2] = 1
        assertNull(DnsResponseParser.parse(query))
    }

    @Test fun rejectsCompressionPointerLoopsAndOutOfBoundsPointers() {
        val packet = ByteArray(18)
        packet[2] = 0x80.toByte()
        packet[5] = 1
        packet[12] = 0xc0.toByte()
        packet[13] = 12
        assertNull(DnsResponseParser.parse(packet))
    }
}
