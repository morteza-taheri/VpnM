package kittoku.osc.unit.ppp.auth

import kittoku.osc.debug.ParsingDataUnitException
import kittoku.osc.extension.toIntAsUByte
import kittoku.osc.unit.ppp.Frame
import kittoku.osc.unit.ppp.PPP_PROTOCOL_PAP
import java.nio.ByteBuffer


internal const val PAP_CODE_AUTHENTICATE_REQUEST: Byte = 1
internal const val PAP_CODE_AUTHENTICATE_ACK: Byte = 2
internal const val PAP_CODE_AUTHENTICATE_NAK: Byte = 3
internal const val PAP_MAX_FIELD_LENGTH = 0xFF

internal fun isValidPapFieldLength(length: Int): Boolean = length in 0..PAP_MAX_FIELD_LENGTH

internal abstract class PAPFrame : Frame() {
    override val protocol = PPP_PROTOCOL_PAP

    /** Erase credential-bearing fields when a parsed frame is consumed or discarded. */
    internal open fun clearSensitiveData() {}

    /** Make generic PPP queue disposal erase PAP credential and message payloads too. */
    override fun clearPayloadData() = clearSensitiveData()
}

internal class PAPAuthenticateRequest : PAPFrame() {
    override val code = PAP_CODE_AUTHENTICATE_REQUEST
    internal var idFiled = ByteArray(0)
    internal var passwordFiled = ByteArray(0)

    override fun clearSensitiveData() {
        idFiled.fill(0)
        passwordFiled.fill(0)
        idFiled = ByteArray(0)
        passwordFiled = ByteArray(0)
    }

    private fun validateCredentialFields() {
        require(isValidPapFieldLength(idFiled.size)) { "PAP peer-id exceeds 255 bytes" }
        require(isValidPapFieldLength(passwordFiled.size)) { "PAP password exceeds 255 bytes" }
    }

    override val length: Int
        get() {
            validateCredentialFields()
            return headerSize + 1 + idFiled.size + 1 + passwordFiled.size
        }

    override fun read(buffer: ByteBuffer) {
        clearSensitiveData()
        var parsedId: ByteArray? = null
        var parsedPassword: ByteArray? = null
        try {
            readHeader(buffer)

            if (buffer.remaining() < 2) {
                throw ParsingDataUnitException()
            }

            val idLength = buffer.get().toIntAsUByte()
            if (buffer.remaining() < idLength + 1) {
                throw ParsingDataUnitException()
            }
            val parsedIdValue = ByteArray(idLength).also { buffer.get(it) }
            parsedId = parsedIdValue

            val passwordLength = buffer.get().toIntAsUByte()
            if (buffer.remaining() != passwordLength) {
                throw ParsingDataUnitException()
            }
            val parsedPasswordValue = ByteArray(passwordLength).also { buffer.get(it) }
            parsedPassword = parsedPasswordValue

            // Publish both fields only after the entire PAP payload validates.
            idFiled = parsedIdValue
            passwordFiled = parsedPasswordValue
            parsedId = null
            parsedPassword = null
        } finally {
            // A truncated/malformed packet must not strand a partially parsed
            // peer-id or password in an abandoned frame object.
            parsedId?.fill(0)
            parsedPassword?.fill(0)
        }
    }

    override fun write(buffer: ByteBuffer) {
        validateCredentialFields()
        writeHeader(buffer)

        buffer.put(idFiled.size.toByte())
        buffer.put(idFiled)
        buffer.put(passwordFiled.size.toByte())
        buffer.put(passwordFiled)
    }
}

internal abstract class PAPAuthenticateAcknowledgement : PAPFrame() {
    override val length: Int
        get() = headerSize + (if (message.isEmpty()) 0 else message.size + 1)

    private var message = ByteArray(0)

    override fun clearSensitiveData() {
        message.fill(0)
        message = ByteArray(0)
    }

    override fun read(buffer: ByteBuffer) {
        // A frame object may be reused; do not retain a previous peer message
        // if this packet is malformed or carries an empty acknowledgement.
        clearSensitiveData()
        readHeader(buffer)

        if (buffer.remaining() == 0) {
            return
        }

        val messageLength = buffer.get().toIntAsUByte()
        if (messageLength != buffer.remaining()) {
            throw ParsingDataUnitException()
        }
        message = ByteArray(messageLength).also { buffer.get(it) }
    }

    override fun write(buffer: ByteBuffer) {
        writeHeader(buffer)

        if (message.isNotEmpty()) {
            buffer.put(message.size.toByte())
            buffer.put(message)
        }
    }
}

internal class PAPAuthenticateAck : PAPAuthenticateAcknowledgement() {
    override val code = PAP_CODE_AUTHENTICATE_ACK
}

internal class PAPAuthenticateNak : PAPAuthenticateAcknowledgement() {
    override val code = PAP_CODE_AUTHENTICATE_NAK
}
