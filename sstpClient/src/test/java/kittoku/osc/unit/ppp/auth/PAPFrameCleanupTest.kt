package kittoku.osc.unit.ppp.auth

import org.junit.Assert.assertArrayEquals
import kittoku.osc.debug.ParsingDataUnitException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer

class PAPFrameCleanupTest {
    @Test
    fun clearsCredentialFieldsThroughGenericFrameDisposal() {
        val username = byteArrayOf(0x75, 0x73, 0x65, 0x72)
        val password = byteArrayOf(0x70, 0x77)
        val request = PAPAuthenticateRequest().also {
            it.idFiled = username
            it.passwordFiled = password
        }

        request.clearPayloadData()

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

        request.clearPayloadData()
        request.clearPayloadData()

        assertArrayEquals(byteArrayOf(), request.idFiled)
        assertArrayEquals(byteArrayOf(), request.passwordFiled)
    }

    @Test
    fun acknowledgementCleanupDropsPreviousPeerMessage() {
        val wire = PAPAuthenticateAck().toByteBuffer().array().copyOf(15)
        ByteBuffer.wrap(wire).apply {
            putShort(2, wire.size.toShort())
            putShort(10, (wire.size - 8).toShort())
            put(12, 2.toByte())
            put(13, 0x41.toByte())
            put(14, 0x42.toByte())
        }

        val acknowledgement = PAPAuthenticateAck()
        acknowledgement.read(ByteBuffer.wrap(wire))
        assertEquals(15, acknowledgement.length)

        acknowledgement.clearPayloadData()

        assertEquals(12, acknowledgement.length)
    }

    @Test
    fun malformedReusedAcknowledgementDoesNotRetainPreviousMessage() {
        val valid = PAPAuthenticateAck().toByteBuffer().array().copyOf(15)
        ByteBuffer.wrap(valid).apply {
            putShort(2, valid.size.toShort())
            putShort(10, (valid.size - 8).toShort())
            put(12, 2.toByte())
            put(13, 0x41.toByte())
            put(14, 0x42.toByte())
        }

        val reused = PAPAuthenticateAck()
        reused.read(ByteBuffer.wrap(valid))
        assertEquals(15, reused.length)

        val malformed = valid.copyOf(14)
        ByteBuffer.wrap(malformed).apply {
            putShort(2, malformed.size.toShort())
            putShort(10, (malformed.size - 8).toShort())
        }
        assertThrows(ParsingDataUnitException::class.java) {
            reused.read(ByteBuffer.wrap(malformed))
        }

        // The old message was erased before parsing; malformed input was not published.
        assertEquals(12, reused.length)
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
