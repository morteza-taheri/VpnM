package kittoku.osc.client.ppp.auth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EAPMSCHAPV2MessageParsingTest {
    @Test
    fun parsesWellFormedInnerPacket() {
        val bytes = byteArrayOf(1, 7, 0, 6, 9, 8)
        val parsed = parseEAPMSCHAPV2Message(bytes)!!

        assertEquals(1.toByte(), parsed.opcode)
        assertEquals(7.toByte(), parsed.identifier)
        assertArrayEquals(byteArrayOf(9, 8), parsed.payload)
    }

    @Test
    fun buildsCompleteSuccessResponseWithMatchingIdentifierAndLength() {
        assertArrayEquals(
            byteArrayOf(3, 7, 0, 4),
            buildEAPMSCHAPV2SuccessResponse(7)
        )
    }

    @Test
    fun rejectsTruncatedHeaderAndInvalidEmbeddedLengths() {
        assertNull(parseEAPMSCHAPV2Message(byteArrayOf()))
        assertNull(parseEAPMSCHAPV2Message(byteArrayOf(1, 2, 3)))
        assertNull(parseEAPMSCHAPV2Message(byteArrayOf(1, 2, 0, 3)))
        assertNull(parseEAPMSCHAPV2Message(byteArrayOf(1, 2, 0, 7, 9, 8)))
        assertNull(parseEAPMSCHAPV2Message(byteArrayOf(1, 2, 0, 5, 9, 8)))
    }
}
