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

    fun isExactDuplicateChallenge(challenge: ByteArray): Boolean =
        lastChallenge?.contentEquals(challenge) == true

    fun beginChallenge(challenge: ByteArray): ByteArray? {
        if (isExactDuplicateChallenge(challenge)) {
            return lastResponse?.copyOf()
        }
        lastChallenge?.fill(0)
        lastResponse?.fill(0)
        lastChallenge = challenge.copyOf()
        lastResponse = null
        return null
    }

    fun storeResponse(response: ByteArray) {
        if (lastChallenge != null) {
            lastResponse?.fill(0)
            lastResponse = response.copyOf()
        }
    }

    /** Erase application-owned challenge/response copies after authentication. */
    fun clear() {
        lastChallenge?.fill(0)
        lastResponse?.fill(0)
        lastChallenge = null
        lastResponse = null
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
                try {
                if (!canProcessChapAuthenticationFrame(isAuthenticationComplete)) continue
                when(received) {
                    is ChapChallenge -> {
                        val challengeBytes = received.toByteBuffer().array()
                        val isExactRetransmission = responseCache.isExactDuplicateChallenge(challengeBytes)
                        val cachedResponse = responseCache.beginChallenge(challengeBytes)
                        challengeBytes.fill(0)
                        if (isExactRetransmission) {
                            // Replay a response if one exists; otherwise discard the
                            // duplicate rather than re-running a failed challenge handler.
                            if (cachedResponse != null) {
                                try {
                                    bridge.sslTerminal!!.send(ByteBuffer.wrap(cachedResponse))
                                } finally {
                                    cachedResponse.fill(0)
                                }
                            }
                            continue
                        }
                        challengeID = received.id
                        responseChallenge(received)
                    }

                    is ChapMessageFrame -> {
                        if (received.id == challengeID) {
                            processResult(received)
                            if (isAuthenticationComplete) responseCache.clear()
                        }
                    }
                }
                } finally {
                    received.clearSensitiveData()
                }
            }
        }
    }

    protected suspend fun sendResponse(response: ChapResponse) {
        val bytes = response.toByteBuffer().array()
        val transportBytes = bytes.copyOf()
        try {
            responseCache.storeResponse(bytes)
            bridge.sslTerminal!!.send(ByteBuffer.wrap(transportBytes))
        } finally {
            // The TLS send consumes the buffer before returning; erase both
            // the serialization array and the distinct transport copy.
            transportBytes.fill(0)
            bytes.fill(0)
            response.clearSensitiveData()
        }
    }

        protected abstract suspend fun responseChallenge(challenge: ChapChallenge)

    protected abstract suspend fun processResult(result: ChapMessageFrame)

    protected open fun clearAuthenticationSecrets() {}

    internal fun cancel() {
        val job = jobAuth
        if (job == null) {
            clearQueuedFrames()
            responseCache.clear()
            clearAuthenticationSecrets()
        } else {
            // Wait for the auth coroutine to stop touching auth state before wiping it.
            job.invokeOnCompletion {
                clearQueuedFrames()
                responseCache.clear()
                clearAuthenticationSecrets()
            }
            job.cancel()
        }
        mailbox.close()
    }

    private fun clearQueuedFrames() {
        while (true) {
            val queued = mailbox.tryReceive().getOrNull() ?: break
            queued.clearSensitiveData()
        }
    }
}
