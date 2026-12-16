package kittoku.osc.client.ppp.auth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Test

class EAPMSCHAPV2MessageTest {
    @Test
    fun parsedPayloadIsOwnedCopyAndCanBeErased() {
        val typeData = byteArrayOf(2, 7, 0, 6, 0x11, 0x22)
        val parsed = parseEAPMSCHAPV2Message(typeData)

        requireNotNull(parsed)
        assertNotSame(typeData, parsed.payload)
        assertArrayEquals(byteArrayOf(0x11, 0x22), parsed.payload)

        parsed.clear()

        assertArrayEquals(byteArrayOf(0, 0), parsed.payload)
        assertArrayEquals(byteArrayOf(2, 7, 0, 6, 0x11, 0x22), typeData)
    }

    @Test
    fun cleanupIsIdempotent() {
        val parsed = requireNotNull(parseEAPMSCHAPV2Message(byteArrayOf(2, 7, 0, 5, 0x11)))
        parsed.clear()
        parsed.clear()
        assertArrayEquals(byteArrayOf(0), parsed.payload)
    }

    @Test
    fun rejectsInnerPacketWithMismatchedDeclaredLength() {
        val typeData = byteArrayOf(2, 7, 0, 5, 0x11, 0x22)
        assertNull(parseEAPMSCHAPV2Message(typeData))
    }
}
