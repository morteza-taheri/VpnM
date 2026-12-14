package kittoku.osc.client.ppp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Ipv6cpIdentifierValidationTest {
    private fun bytes(vararg values: Int): ByteArray = values.map { it.toByte() }.toByteArray()
    private val local = bytes(0x02, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77)

    @Test
    fun acceptsNonZeroPeerIdentifierDifferentFromLocal() {
        assertTrue(isValidPppPeerInterfaceIdentifier(
            bytes(0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77),
            local
        ))
    }

    @Test
    fun rejectsZeroMalformedAndCollidingPeerIdentifiers() {
        assertFalse(isValidPppPeerInterfaceIdentifier(ByteArray(8), local))
        assertFalse(isValidPppPeerInterfaceIdentifier(bytes(1, 2, 3), local))
        assertFalse(isValidPppPeerInterfaceIdentifier(local, local))
    }

    @Test
    fun missingPeerIdentifierMeansIpv6IsNotUsable() {
        assertFalse(hasUsableIpv6cpPeerIdentifier(null, local))
        assertFalse(hasUsableIpv6cpPeerIdentifier(ByteArray(8), local))
        assertFalse(hasUsableIpv6cpPeerIdentifier(bytes(1, 2, 3), local))
        assertTrue(hasUsableIpv6cpPeerIdentifier(bytes(0, 1, 2, 3, 4, 5, 6, 7), local))
        assertFalse(hasUsableIpv6cpPeerIdentifier(local, local))
    }

    @Test
    fun onlyAdoptsFreshNonZeroSuggestionDistinctFromBothEndpoints() {
        val suggestion = bytes(0x00, 1, 2, 3, 4, 5, 6, 7)
        assertTrue(shouldAdoptIpv6cpNakSuggestion(suggestion, local, null, null))
        assertFalse(shouldAdoptIpv6cpNakSuggestion(ByteArray(8), local, null, null))
        assertFalse(shouldAdoptIpv6cpNakSuggestion(local, local, null, null))
        assertFalse(shouldAdoptIpv6cpNakSuggestion(suggestion, local, suggestion, null))
        assertFalse(shouldAdoptIpv6cpNakSuggestion(suggestion, local, null, suggestion))
        // RFC 5072 requires the U/L bit to be zero in generated NAK suggestions.
        assertFalse(shouldAdoptIpv6cpNakSuggestion(bytes(0x02, 1, 2, 3, 4, 5, 6, 7), local, null, null))
    }
}
