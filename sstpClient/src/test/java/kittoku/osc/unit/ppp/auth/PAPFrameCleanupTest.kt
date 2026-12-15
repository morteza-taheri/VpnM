package kittoku.osc.unit.ppp.auth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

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
}
