package kittoku.osc.client.ppp.auth

import kittoku.osc.SharedBridge
import kittoku.osc.unit.ppp.auth.ChapChallenge
import kittoku.osc.unit.ppp.auth.ChapFrame
import kittoku.osc.unit.ppp.auth.ChapMessageFrame
import kittoku.osc.unit.ppp.auth.ChapResponse
import java.nio.ByteBuffer
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch


internal fun canProcessChapAuthenticationFrame(authenticationComplete: Boolean): Boolean =
    !authenticationComplete

internal class ChapResponseCache {
    private var lastChallenge: ByteArray? = null
    private var lastResponse: ByteArray? = null

    fun beginChallenge(challenge: ByteArray): ByteArray? {
        if (lastChallenge?.contentEquals(challenge) == true) {
            return lastResponse?.copyOf()
        }
        lastChallenge = challenge.copyOf()
        lastResponse = null
        return null
    }

    fun storeResponse(response: ByteArray) {
        if (lastChallenge != null) lastResponse = response.copyOf()
    }
}

internal abstract class ChapClient(protected val bridge: SharedBridge) {
    internal val mailbox = Channel<ChapFrame>(Channel.BUFFERED)
    protected var challengeID: Byte = 0
    protected var isAuthenticationComplete = false
    private val responseCache = ChapResponseCache()
    private var jobAuth: Job? = null

    internal fun launchJobAuth() {
        jobAuth = bridge.service.scope.launch(bridge.handler) {
            while (isActive) {
                val received = mailbox.receive()
                if (!canProcessChapAuthenticationFrame(isAuthenticationComplete)) continue
                when(received) {
                    is ChapChallenge -> {
                        val challengeBytes = received.toByteBuffer().array()
                        val cachedResponse = responseCache.beginChallenge(challengeBytes)
                        if (cachedResponse != null) {
                            bridge.sslTerminal!!.send(ByteBuffer.wrap(cachedResponse))
                            continue
                        }
                        challengeID = received.id
                        responseChallenge(received)
                    }

                    is ChapMessageFrame -> {
                        if (received.id == challengeID) {
                            processResult(received)
                        }
                    }
                }
            }
        }
    }

    protected suspend fun sendResponse(response: ChapResponse) {
        val bytes = response.toByteBuffer().array()
        responseCache.storeResponse(bytes)
        bridge.sslTerminal!!.send(ByteBuffer.wrap(bytes.copyOf()))
    }

        protected abstract suspend fun responseChallenge(challenge: ChapChallenge)

    protected abstract suspend fun processResult(result: ChapMessageFrame)

    internal fun cancel() {
        jobAuth?.cancel()
        mailbox.close()
    }
}
