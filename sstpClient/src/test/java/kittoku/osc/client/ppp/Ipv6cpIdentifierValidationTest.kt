package kittoku.osc.client.ppp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Ipv6cpIdentifierValidationTest {
    private val local = byteArrayOf(0x02, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77)

    @Test
    fun acceptsNonZeroPeerIdentifierDifferentFromLocal() {
        assertTrue(isValidPppPeerInterfaceIdentifier(
            byteArrayOf(0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77),
            local
        ))
    }

    @Test
    fun rejectsZeroMalformedAndCollidingPeerIdentifiers() {
        assertFalse(isValidPppPeerInterfaceIdentifier(ByteArray(8), local))
        assertFalse(isValidPppPeerInterfaceIdentifier(byteArrayOf(1, 2, 3), local))
        assertFalse(isValidPppPeerInterfaceIdentifier(local, local))
    }

    @Test
    fun onlyAdoptsFreshNonZeroSuggestionDistinctFromBothEndpoints() {
        val suggestion = byteArrayOf(0x00, 1, 2, 3, 4, 5, 6, 7)
        assertTrue(shouldAdoptIpv6cpNakSuggestion(suggestion, local, null, null))
        assertFalse(shouldAdoptIpv6cpNakSuggestion(ByteArray(8), local, null, null))
        assertFalse(shouldAdoptIpv6cpNakSuggestion(local, local, null, null))
        assertFalse(shouldAdoptIpv6cpNakSuggestion(suggestion, local, suggestion, null))
        assertFalse(shouldAdoptIpv6cpNakSuggestion(suggestion, local, null, suggestion))
    }
}
