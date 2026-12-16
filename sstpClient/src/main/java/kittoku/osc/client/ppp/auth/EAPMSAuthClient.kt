package kittoku.osc.client.ppp.auth

import kittoku.osc.ControlMessage
import kittoku.osc.Result
import kittoku.osc.SharedBridge
import kittoku.osc.Where
import kittoku.osc.unit.ppp.PPP_HEADER_SIZE
import kittoku.osc.unit.ppp.auth.CHAP_CODE_CHALLENGE
import kittoku.osc.unit.ppp.auth.CHAP_CODE_FAILURE
import kittoku.osc.unit.ppp.auth.CHAP_CODE_RESPONSE
import kittoku.osc.unit.ppp.auth.CHAP_CODE_SUCCESS
import kittoku.osc.unit.ppp.auth.ChapMessageField
import kittoku.osc.unit.ppp.auth.ChapValueNameFiled
import kittoku.osc.unit.ppp.auth.EAPRequest
import kittoku.osc.unit.ppp.auth.EAPResponse
import kittoku.osc.unit.ppp.auth.EAP_TYPE_MS_AUTH
import java.nio.ByteBuffer

internal data class EAPMSCHAPV2Message(
    val opcode: Byte,
    val identifier: Byte,
    val payload: ByteArray
) {
    /** Erase the parser-owned copy of the peer's inner MS-CHAPv2 packet. */
    fun clear() = payload.fill(0)
}

/**
 * Parses the inner MS-CHAPv2 packet carried by an EAP-MSCHAPv2 type-data field.
 * Its embedded length includes the four-byte MS-CHAPv2 header.
 */
internal fun buildEAPMSCHAPV2SuccessResponse(identifier: Byte): ByteArray = byteArrayOf(
    CHAP_CODE_SUCCESS,
    identifier,
    0,
    PPP_HEADER_SIZE.toByte()
)

internal fun parseEAPMSCHAPV2Message(typeData: ByteArray): EAPMSCHAPV2Message? {
    if (typeData.size < PPP_HEADER_SIZE) return null

    val declaredLength = ((typeData[2].toInt() and 0xFF) shl 8) or
        (typeData[3].toInt() and 0xFF)
    if (declaredLength < PPP_HEADER_SIZE || declaredLength != typeData.size) return null

    return EAPMSCHAPV2Message(
        opcode = typeData[0],
        identifier = typeData[1],
        payload = typeData.copyOfRange(PPP_HEADER_SIZE, typeData.size)
    )
}

internal class EAPMSAuthClient(bridge: SharedBridge) : EAPClient(bridge) {
    override val algorithm = EAP_TYPE_MS_AUTH
    private var challengeID: Byte = 0
    private val authClient = MSCHAPV2Client(bridge)

    override fun clearAuthenticationSecrets() = authClient.clearSecrets()

    override suspend fun responseRequest(request: EAPRequest) {
        val message = parseEAPMSCHAPV2Message(request.typeData)
        if (message == null) {
            bridge.controlMailbox.send(
                ControlMessage(Where.MSCHAPV2, Result.ERR_PARSING_FAILED)
            )
            return
        }

        try {
            when (message.opcode) {
                CHAP_CODE_CHALLENGE -> {
                    isResultAcceptable = false
                    challengeID = message.identifier

                    val challenge = try {
                        ChapValueNameFiled().also {
                            it.givenLength = message.payload.size
                            it.read(ByteBuffer.wrap(message.payload))
                        }
                    } catch (_: Exception) {
                        null
                    }
                    if (challenge == null) {
                        bridge.controlMailbox.send(
                            ControlMessage(Where.MSCHAPV2, Result.ERR_PARSING_FAILED)
                        )
                        return
                    }

                    try {
                        if (!isValidMSCHAPV2ServerChallenge(challenge.value)) {
                            bridge.controlMailbox.send(
                                ControlMessage(Where.MSCHAPV2, Result.ERR_PARSING_FAILED)
                            )
                            return
                        }

                        val response = authClient.processChallenge(challenge)
                        try {
                            val encodedResponse = response.toByteBuffer().array()
                            try {
                                val header = ByteBuffer.allocate(PPP_HEADER_SIZE)
                                header.put(CHAP_CODE_RESPONSE)
                                header.put(challengeID)
                                header.putShort((PPP_HEADER_SIZE + response.length).toShort())

                                EAPResponse().also {
                                    it.id = request.id
                                    it.type = EAP_TYPE_MS_AUTH
                                    it.typeData = header.array() + encodedResponse
                                    sendResponse(it)
                                }
                            } finally {
                                encodedResponse.fill(0)
                            }
                        } finally {
                            response.value.fill(0)
                            response.name.fill(0)
                        }
                    } finally {
                        challenge.value.fill(0)
                        challenge.name.fill(0)
                    }
                }

                CHAP_CODE_SUCCESS -> {
                    if (message.identifier != challengeID) {
                        bridge.controlMailbox.send(
                            ControlMessage(Where.MSCHAPV2, Result.ERR_PARSING_FAILED)
                        )
                        return
                    }

                    val success = try {
                        ChapMessageField().also {
                            it.givenLength = message.payload.size
                            it.read(ByteBuffer.wrap(message.payload))
                        }
                    } catch (_: Exception) {
                        bridge.controlMailbox.send(
                            ControlMessage(Where.MSCHAPV2, Result.ERR_PARSING_FAILED)
                        )
                        return
                    }

                    try {
                        if (authClient.verifyAuthenticator(success)) {
                            try {
                                authClient.prepareHlak()
                                isResultAcceptable = true

                                EAPResponse().also {
                                    it.id = request.id
                                    it.type = EAP_TYPE_MS_AUTH
                                    it.typeData = buildEAPMSCHAPV2SuccessResponse(challengeID)
                                    sendResponse(it)
                                }
                            } finally {
                                authClient.clearSecrets()
                            }
                        } else {
                            authClient.clearSecrets()
                            bridge.controlMailbox.send(
                                ControlMessage(Where.MSCHAPV2, Result.ERR_VERIFICATION_FAILED)
                            )
                        }
                    } finally {
                        success.message.fill(0)
                    }
                }

                CHAP_CODE_FAILURE -> {
                    if (message.identifier != challengeID) {
                        bridge.controlMailbox.send(
                            ControlMessage(Where.MSCHAPV2, Result.ERR_PARSING_FAILED)
                        )
                        return
                    }

                    authClient.clearSecrets()
                    bridge.controlMailbox.send(
                        ControlMessage(Where.MSCHAPV2, Result.ERR_AUTHENTICATION_FAILED)
                    )
                }

                else -> {
                    bridge.controlMailbox.send(
                        ControlMessage(Where.MSCHAPV2, Result.ERR_UNKNOWN_TYPE)
                    )
                }
            }
        } finally {
            message.clear()
        }
    }
}
