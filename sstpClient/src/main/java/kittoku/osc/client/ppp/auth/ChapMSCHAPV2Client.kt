package kittoku.osc.client.ppp.auth

import kittoku.osc.ControlMessage
import kittoku.osc.Result
import kittoku.osc.SharedBridge
import kittoku.osc.Where
import kittoku.osc.unit.ppp.auth.ChapChallenge
import kittoku.osc.unit.ppp.auth.ChapFailure
import kittoku.osc.unit.ppp.auth.ChapMessageFrame
import kittoku.osc.unit.ppp.auth.ChapResponse
import kittoku.osc.unit.ppp.auth.ChapSuccess


internal class ChapMSCHAPV2Client(bridge: SharedBridge) : ChapClient(bridge) {
    private val authClient = MSCHAPV2Client(bridge)

    override fun clearAuthenticationSecrets() = authClient.clearSecrets()

    override suspend fun responseChallenge(challenge: ChapChallenge) {
        if (!isValidMSCHAPV2ServerChallenge(challenge.valueName.value)) {
            bridge.controlMailbox.send(
                ControlMessage(Where.MSCHAPV2, Result.ERR_PARSING_FAILED)
            )
            return
        }

        ChapResponse().also {
            it.id = challengeID
            it.valueName = authClient.processChallenge(challenge.valueName)

            sendResponse(it)
        }
    }

    override suspend fun processResult(result: ChapMessageFrame) {
        when (result) {
            is ChapSuccess -> {
                isAuthenticationComplete = true
                try {
                    if (authClient.verifyAuthenticator(result.message)) {
                        authClient.prepareHlak()
                        bridge.controlMailbox.send(
                            ControlMessage(Where.CHAP, Result.PROCEEDED)
                        )
                    } else {
                        bridge.controlMailbox.send(
                            ControlMessage(Where.MSCHAPV2, Result.ERR_VERIFICATION_FAILED)
                        )
                    }
                } finally {
                    authClient.clearSecrets()
                }
            }

            is ChapFailure -> {
                isAuthenticationComplete = true
                authClient.clearSecrets()
                bridge.controlMailbox.send(
                    ControlMessage(Where.MSCHAPV2, Result.ERR_AUTHENTICATION_FAILED)
                )
            }
        }
    }
}
