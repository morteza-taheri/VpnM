package kittoku.osc.client.ppp.auth

import kittoku.osc.ControlMessage
import kittoku.osc.Result
import kittoku.osc.SharedBridge
import kittoku.osc.Where
import kittoku.osc.unit.ppp.auth.PAPAuthenticateRequest
import kittoku.osc.unit.ppp.auth.PAPFrame
import kittoku.osc.unit.ppp.auth.PAP_CODE_AUTHENTICATE_ACK
import kittoku.osc.unit.ppp.auth.PAP_CODE_AUTHENTICATE_NAK
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch


internal fun canProcessPapAuthenticationFrame(authenticationComplete: Boolean): Boolean =
    !authenticationComplete

internal class PAPClient(private val bridge: SharedBridge) {
    internal val mailbox = Channel<PAPFrame>(Channel.BUFFERED)
    private var jobAuth: Job? = null

    internal fun launchJobAuth() {
        jobAuth = bridge.service.scope.launch(bridge.handler) {
            val currentID = bridge.allocateNewFrameID()
            var isAuthenticationComplete = false

            sendPAPRequest(currentID)

            while (isActive) {
                val received = mailbox.receive()
                try {
                    if (!canProcessPapAuthenticationFrame(isAuthenticationComplete)) continue
                    if (received.id != currentID) continue

                    when (received.code) {
                        PAP_CODE_AUTHENTICATE_ACK -> {
                            isAuthenticationComplete = true
                            bridge.controlMailbox.send(
                                ControlMessage(Where.PAP, Result.PROCEEDED)
                            )
                        }

                        PAP_CODE_AUTHENTICATE_NAK -> {
                            isAuthenticationComplete = true
                            bridge.controlMailbox.send(
                                ControlMessage(Where.PAP, Result.ERR_AUTHENTICATION_FAILED)
                            )
                        }
                    }
                } finally {
                    received.clearSensitiveData()
                }
            }
        }
    }

    private suspend fun sendPAPRequest(id: Byte) {
        val usernameBytes = bridge.HOME_USERNAME.toByteArray(Charsets.US_ASCII)
        val passwordBytes = bridge.HOME_PASSWORD.toByteArray(Charsets.US_ASCII)
        val request = PAPAuthenticateRequest().also {
            it.id = id
            it.idFiled = usernameBytes
            it.passwordFiled = passwordBytes
        }

        val packet = request.toByteBuffer()
        try {
            bridge.sslTerminal!!.send(packet)
        } finally {
            // SSLTerminal.send() consumes the ByteBuffer synchronously while
            // holding its transport mutex, so all three application-owned
            // credential representations can now be erased safely.
            packet.array().fill(0)
            usernameBytes.fill(0)
            passwordBytes.fill(0)
            request.idFiled = ByteArray(0)
            request.passwordFiled = ByteArray(0)
        }
    }

    private fun clearQueuedFrames() {
        while (true) {
            val received = mailbox.tryReceive().getOrNull() ?: break
            received.clearSensitiveData()
        }
    }

    internal fun cancel() {
        val job = jobAuth
        if (job == null) {
            clearQueuedFrames()
            mailbox.cancel()
        } else {
            // The receiver may still own one frame. Drain only after it has stopped.
            job.invokeOnCompletion {
                clearQueuedFrames()
                mailbox.cancel()
            }
            job.cancel()
        }
    }
}
