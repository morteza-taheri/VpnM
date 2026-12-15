package kittoku.osc.unit.ppp.auth

import org.junit.Assert.assertArrayEquals
import kittoku.osc.debug.ParsingDataUnitException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer

class PAPFrameCleanupTest {
    @Test
    fun clearsCredentialFieldsFromParsedPapRequest() {
        val username = byteArrayOf(0x75, 0x73, 0x65, 0x72)
        val password = byteArrayOf(0x70, 0x77)
        val request = PAPAuthenticateRequest().also {
            it.idFiled = username
            it.passwordFiled = password
        }

        request.clearSensitiveData()

        assertArrayEquals(byteArrayOf(0, 0, 0, 0), username)
        assertArrayEquals(byteArrayOf(0, 0), password)
        assertEquals(0, request.idFiled.size)
        assertEquals(0, request.passwordFiled.size)
    }

    @Test
    fun cleanupIsIdempotent() {
        val request = PAPAuthenticateRequest().also {
            it.idFiled = byteArrayOf(1, 2)
            it.passwordFiled = byteArrayOf(3, 4)
        }

        request.clearSensitiveData()
        request.clearSensitiveData()

        assertArrayEquals(byteArrayOf(), request.idFiled)
        assertArrayEquals(byteArrayOf(), request.passwordFiled)
    }
    @Test
    fun malformedRequestDoesNotPublishPartiallyParsedCredentialFields() {
        val valid = PAPAuthenticateRequest().also {
            it.idFiled = byteArrayOf(1, 2, 3)
            it.passwordFiled = byteArrayOf(4, 5)
        }.toByteBuffer().array()
        // Keep the password-length octet but remove its declared payload.
        val malformed = valid.copyOf(valid.size - 2)
        ByteBuffer.wrap(malformed).apply {
            putShort(2, malformed.size.toShort())
            putShort(10, (malformed.size - 8).toShort())
        }

        val parsed = PAPAuthenticateRequest()
        assertThrows(ParsingDataUnitException::class.java) {
            parsed.read(ByteBuffer.wrap(malformed))
        }

        assertEquals(0, parsed.idFiled.size)
        assertEquals(0, parsed.passwordFiled.size)
    }

}
