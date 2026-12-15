package kittoku.osc.unit.ppp.auth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assert.assertThrows

class PAPFieldLengthValidationTest {
    @Test
    fun acceptsTheFullUnsignedByteFieldLengthRange() {
        assertTrue(isValidPapFieldLength(0))
        assertTrue(isValidPapFieldLength(255))
    }

    @Test
    fun rejectsLengthsThatCannotBeEncodedInPapLengthOctets() {
        assertFalse(isValidPapFieldLength(-1))
        assertFalse(isValidPapFieldLength(256))
    }

    @Test
    fun serializerFailsClosedInsteadOfWrappingCredentialLengths() {
        val request = PAPAuthenticateRequest().apply {
            idFiled = ByteArray(256)
            passwordFiled = byteArrayOf(1)
        }

        assertThrows(IllegalArgumentException::class.java) {
            request.toByteBuffer()
        }
    }
}
