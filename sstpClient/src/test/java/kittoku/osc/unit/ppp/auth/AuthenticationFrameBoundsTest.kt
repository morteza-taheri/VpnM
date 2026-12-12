package kittoku.osc.unit.ppp.auth

import kittoku.osc.debug.ParsingDataUnitException
import kittoku.osc.unit.ppp.PPP_HDLC_HEADER
import kittoku.osc.unit.ppp.PPP_PROTOCOL_CHAP
import kittoku.osc.unit.ppp.PPP_PROTOCOL_EAP
import kittoku.osc.unit.ppp.PPP_PROTOCOL_PAP
import kittoku.osc.unit.sstp.SSTP_PACKET_TYPE_DATA
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer

class AuthenticationFrameBoundsTest {
    private fun frame(protocol: Short, code: Byte, payload: ByteArray): ByteBuffer {
        val totalLength = 12 + payload.size
        return ByteBuffer.allocate(totalLength).apply {
            putShort(SSTP_PACKET_TYPE_DATA)
            putShort(totalLength.toShort())
            putShort(PPP_HDLC_HEADER)
            putShort(protocol)
            put(code)
            put(1)
            putShort((totalLength - 8).toShort())
            put(payload)
            flip()
        }
    }

    @Test
    fun papRequestRejectsTruncatedIdentifierAndPassword() {
        assertThrows(ParsingDataUnitException::class.java) {
            PAPAuthenticateRequest().read(frame(PPP_PROTOCOL_PAP, PAP_CODE_AUTHENTICATE_REQUEST, byteArrayOf(5, 1)))
        }
        assertThrows(ParsingDataUnitException::class.java) {
            PAPAuthenticateRequest().read(frame(PPP_PROTOCOL_PAP, PAP_CODE_AUTHENTICATE_REQUEST, byteArrayOf(1, 65, 4, 66)))
        }
    }

    @Test
    fun papAcknowledgementRejectsMismatchedMessageLength() {
        assertThrows(ParsingDataUnitException::class.java) {
            PAPAuthenticateAck().read(frame(PPP_PROTOCOL_PAP, PAP_CODE_AUTHENTICATE_ACK, byteArrayOf(4, 65)))
        }
    }

    @Test
    fun eapRequestRequiresTypeAndExactPayloadLength() {
        assertThrows(ParsingDataUnitException::class.java) {
            EAPRequest().read(frame(PPP_PROTOCOL_EAP, EAP_CODE_REQUEST, byteArrayOf()))
        }
    }

    @Test
    fun chapChallengeRejectsMissingOrOversizedValueField() {
        assertThrows(ParsingDataUnitException::class.java) {
            ChapChallenge().read(frame(PPP_PROTOCOL_CHAP, CHAP_CODE_CHALLENGE, byteArrayOf()))
        }
        assertThrows(ParsingDataUnitException::class.java) {
            ChapChallenge().read(frame(PPP_PROTOCOL_CHAP, CHAP_CODE_CHALLENGE, byteArrayOf(8, 1, 2)))
        }
    }
}
