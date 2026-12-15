package kittoku.osc.client.ppp.auth

import kittoku.osc.cipher.hashMd4
import kittoku.osc.extension.toHexString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class MSCHAPV2TemporarySecretWipeTest {
    @Test
    fun passwordBytesAndPasswordHashAreClearedAfterUse() {
        var capturedHash: ByteArray? = null

        val result = withPasswordHash("clientPass") { passwordHash ->
            capturedHash = passwordHash
            passwordHash.copyOf()
        }

        assertEquals("44EBBA8D5312B8D611474411F56989AE", result.toHexString())
        assertArrayEquals(ByteArray(16), capturedHash)
    }

    @Test
    fun passwordBytesPasswordHashAndPasswordHashHashAreClearedAfterUse() {
        var capturedHash: ByteArray? = null
        var capturedHashHash: ByteArray? = null

        val result = withPasswordHashHash("clientPass") { passwordHashHash ->
            capturedHashHash = passwordHashHash
            passwordHashHash.copyOf()
        }

        assertEquals(
            "41C00C584BD2D91C4017A2A12FA59F3F",
            result.toHexString()
        )
        assertArrayEquals(ByteArray(16), capturedHash)
        assertArrayEquals(ByteArray(16), capturedHashHash)
    }

    @Test
    fun temporaryHashWipingDoesNotMutateIndependentCopies() {
        val expectedHash = hashMd4("clientPass".toByteArray(Charsets.UTF_16LE))
        val independentCopy = withPasswordHash("clientPass") { it.copyOf() }

        assertArrayEquals(expectedHash, independentCopy)
        assertArrayEquals(expectedHash, withPasswordHash("clientPass") { it.copyOf() })
    }
}
