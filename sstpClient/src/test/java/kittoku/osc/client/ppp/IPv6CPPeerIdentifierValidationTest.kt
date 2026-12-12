package kittoku.osc.client.ppp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IPv6CPPeerIdentifierValidationTest {
    private val local = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)

    @Test
    fun acceptsDistinctNonZeroPeerIdentifier() {
        assertTrue(
            isValidPppPeerInterfaceIdentifier(
                byteArrayOf(8, 7, 6, 5, 4, 3, 2, 1),
                local
            )
        )
    }

    @Test
    fun rejectsZeroPeerIdentifier() {
        assertFalse(isValidPppPeerInterfaceIdentifier(ByteArray(8), local))
    }

    @Test
    fun rejectsIdentifierDuplicatingLocalConfigureRequest() {
        assertFalse(isValidPppPeerInterfaceIdentifier(local.copyOf(), local))
    }

    @Test
    fun rejectsIncorrectIdentifierLengths() {
        assertFalse(isValidPppPeerInterfaceIdentifier(ByteArray(7), local))
        assertFalse(isValidPppPeerInterfaceIdentifier(ByteArray(8), ByteArray(7)))
    }

    @Test
    fun adoptsOnlyNewNonZeroNakSuggestions() {
        val suggestion = byteArrayOf(9, 8, 7, 6, 5, 4, 3, 2)
        assertTrue(shouldAdoptIpv6cpNakSuggestion(suggestion, local, null))
        assertFalse(shouldAdoptIpv6cpNakSuggestion(suggestion, local, suggestion.copyOf()))
        assertFalse(shouldAdoptIpv6cpNakSuggestion(ByteArray(8), local, null))
        assertFalse(shouldAdoptIpv6cpNakSuggestion(local, local, null))
        assertFalse(
            shouldAdoptIpv6cpNakSuggestion(
                suggestion,
                local,
                null,
                suggestion.copyOf()
            )
        )
    }
}
