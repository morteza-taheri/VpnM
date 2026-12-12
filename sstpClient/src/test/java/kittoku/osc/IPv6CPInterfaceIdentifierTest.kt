package kittoku.osc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class IPv6CPInterfaceIdentifierTest {
    @Test
    fun clearsTheRfc5072UniversalLocalBitAndPreservesOtherBits() {
        val source = byteArrayOf(0xFF.toByte(), 1, 2, 3, 4, 5, 6, 7)
        val normalized = normalizeRandomPppInterfaceIdentifier(source)

        assertEquals(0xFD.toByte(), normalized[0])
        assertArrayEquals(source.copyOfRange(1, 8), normalized.copyOfRange(1, 8))
        assertEquals(0xFF.toByte(), source[0]) // input is not mutated
    }

    @Test
    fun guaranteesNonZeroIdentifierWhenRandomSourceReturnsAllZeros() {
        val normalized = normalizeRandomPppInterfaceIdentifier(ByteArray(8))

        assertFalse(normalized.all { it == 0.toByte() })
        assertEquals(0.toByte(), (normalized[0].toInt() and 0x02).toByte())
    }

    @Test
    fun keepsRandomNonZeroIdentifierNonZeroAndClearsOnlyUlBit() {
        val source = byteArrayOf(0x02, 0, 0, 0, 0, 0, 0, 0)
        val normalized = normalizeRandomPppInterfaceIdentifier(source)

        assertArrayEquals(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 1), normalized)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsIdentifiersWithWrongLength() {
        normalizeRandomPppInterfaceIdentifier(ByteArray(7))
    }
}
