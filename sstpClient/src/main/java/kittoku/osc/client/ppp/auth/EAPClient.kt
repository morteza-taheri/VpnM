package kittoku.osc.client.ppp.auth

import kittoku.osc.ControlMessage
import kittoku.osc.Result
import kittoku.osc.SharedBridge
import kittoku.osc.Where
import kittoku.osc.unit.ppp.auth.EAPFailure
import kittoku.osc.unit.ppp.auth.EAPFrame
import kittoku.osc.unit.ppp.auth.EAPRequest
import kittoku.osc.unit.ppp.auth.EAPResponse
import kittoku.osc.unit.ppp.auth.EAPResultFrame
import kittoku.osc.unit.ppp.auth.EAPSuccess
import kittoku.osc.unit.ppp.auth.EAP_TYPE_IDENTITY
import kittoku.osc.unit.ppp.auth.EAP_TYPE_NAK
import kittoku.osc.unit.ppp.auth.EAP_TYPE_NOTIFICATION
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer


internal fun buildEapNotificationResponse(identifier: Byte): EAPResponse =
    EAPResponse().also {
        it.id = identifier
        it.type = EAP_TYPE_NOTIFICATION
        it.typeData = ByteArray(0)
    }

internal fun matchesEapResultIdentifier(resultIdentifier: Byte, lastResponseIdentifier: Byte?): Boolean =
    lastResponseIdentifier != null && resultIdentifier == lastResponseIdentifier

internal fun canAcceptEapResult(
    resultIdentifier: Byte,
    lastResponseIdentifier: Byte?,
    outstandingRequestIdentifier: Byte?,
    authenticationComplete: Boolean = false
): Boolean =
    !authenticationComplete &&
        outstandingRequestIdentifier == null &&
        matchesEapResultIdentifier(resultIdentifier, lastResponseIdentifier)

internal fun canSendEapNak(hasSentMethodResponse: Boolean): Boolean =
    !hasSentMethodResponse

internal fun isEapAuthenticationMethodResponse(type: Byte): Boolean =
    (type.toInt() and 0xFF) >= 4

internal fun canRespondToEapIdentity(hasSentMethodResponse: Boolean): Boolean =
    !hasSentMethodResponse

internal fun clearUnansweredEapRequestIdentifier(
    outstandingIdentifier: Byte?,
    processedRequestIdentifier: Byte
): Byte? = if (outstandingIdentifier == processedRequestIdentifier) null else outstandingIdentifier

internal class EapResponseCache {
    private var lastRequest: ByteArray? = null
    private var lastRequestIdentifier: Byte? = null
    private var lastResponse: ByteArray? = null

    /** A new EAP Request must not reuse the immediately previous identifier with different bytes. */
    fun hasConflictingIdentifier(identifier: Byte, request: ByteArray): Boolean =
        lastRequestIdentifier == identifier && lastRequest?.contentEquals(request) != true

    /** True when the packet is byte-for-byte identical to the most recent Request. */
    fun isExactDuplicateRequest(request: ByteArray): Boolean =
        lastRequest?.contentEquals(request) == true

    /** Returns the cached response for an exact retransmission, if available. */
    fun beginRequest(request: ByteArray, identifier: Byte? = null): ByteArray? {
        if (lastRequest?.contentEquals(request) == true) {
            return lastResponse?.copyOf()
        }
        lastRequest?.fill(0)
        lastResponse?.fill(0)
        lastRequest = request.copyOf()
        lastRequestIdentifier = identifier
        lastResponse = null
        return null
    }

    fun storeResponse(response: ByteArray) {
        if (lastRequest != null) {
            lastResponse?.fill(0)
            lastResponse = response.copyOf()
        }
    }

    /** Erase application-owned request/response copies when this method ends. */
    fun clear() {
        lastRequest?.fill(0)
        lastResponse?.fill(0)
        lastRequest = null
        lastRequestIdentifier = null
        lastResponse = null
    }
}

internal abstract class EAPClient(protected val bridge: SharedBridge) {
    protected abstract val algorithm: Byte
    internal val mailbox = Channel<EAPFrame>(Channel.BUFFERED)
    protected var isResultAcceptable = false
    private val responseCache = EapResponseCache()
    private var lastResponseIdentifier: Byte? = null
    private var outstandingRequestIdentifier: Byte? = null
    private var hasSentMethodResponse = false
    private var isAuthenticationComplete = false
    private var jobAuth: Job? = null

    internal fun launchJobAuth() {
        jobAuth = bridge.service.scope.launch(bridge.handler) {
            while (isActive) {
                val received = mailbox.receive()
                try {
                if (isAuthenticationComplete) continue
                when (received) {
                    is EAPRequest -> {
                        val requestBytes = received.toByteBuffer().array()
                        if (responseCache.hasConflictingIdentifier(received.id, requestBytes)) {
                            // RFC 3748: a new Request must change Identifier; only an
                            // exact retransmission may reuse the previous Identifier.
                            requestBytes.fill(0)
                            continue
                        }
                        val isExactRetransmission = responseCache.isExactDuplicateRequest(requestBytes)
                        val cachedResponse = responseCache.beginRequest(requestBytes, received.id)
                        requestBytes.fill(0)
                        outstandingRequestIdentifier = received.id
                        if (isExactRetransmission) {
                            // A duplicate with a cached response replays it; one whose
                            // original was ignored/malformed has no response to replay
                            // and must not be dispatched a second time.
                            if (cachedResponse != null) {
                                try {
                                    bridge.sslTerminal!!.send(ByteBuffer.wrap(cachedResponse))
                                } finally {
                                    cachedResponse.fill(0)
                                }
                            }
                            outstandingRequestIdentifier = null
                            continue
                        }

                        when (received.type) {
                            EAP_TYPE_IDENTITY -> {
                                if (canRespondToEapIdentity(hasSentMethodResponse)) {
                                    sendIdentity(received)
                                }
                            }
                            EAP_TYPE_NOTIFICATION -> sendNotificationResponse(received)
                            EAP_TYPE_NAK -> {}
                            algorithm -> responseRequest(received)
                            else -> sendNak(received)
                        }

                        // Ignored or malformed Requests must not leave a stale identifier
                        // that blocks a result for the preceding completed exchange.
                        outstandingRequestIdentifier = clearUnansweredEapRequestIdentifier(
                            outstandingRequestIdentifier,
                            received.id
                        )
                    }

                    is EAPResultFrame -> {
                        if (canAcceptEapResult(
                                received.id,
                                lastResponseIdentifier,
                                outstandingRequestIdentifier,
                                isAuthenticationComplete
                            )) {
                            when (received) {
                                is EAPSuccess -> {
                                    // Success is valid only after the method's mutual
                                    // authentication checks have completed.
                                    if (isResultAcceptable) {
                                        isAuthenticationComplete = true
                                        responseCache.clear()
                                        lastResponseIdentifier = null
                                        bridge.controlMailbox.send(
                                            ControlMessage(Where.EAP, Result.PROCEEDED)
                                        )
                                    }
                                }

                                is EAPFailure -> {
                                    // Failure is terminal too; suppress queued duplicate results.
                                    isAuthenticationComplete = true
                                    responseCache.clear()
                                    lastResponseIdentifier = null
                                    clearAuthenticationSecrets()
                                    bridge.controlMailbox.send(
                                        ControlMessage(Where.EAP, Result.ERR_AUTHENTICATION_FAILED)
                                    )
                                }
                            }
                        }
                    }
                }
                } finally {
                    received.clearSensitiveData()
                }
            }
        }
    }

    protected suspend fun sendResponse(response: EAPResponse) {
        val bytes = response.toByteBuffer().array()
        val transportBytes = bytes.copyOf()
        try {
            responseCache.storeResponse(bytes)
            if (response.id == outstandingRequestIdentifier) {
                lastResponseIdentifier = response.id
                outstandingRequestIdentifier = null
            }
            // Identity (1) and Notification (2) are pre-method exchanges.
            // Nak remains legal until the first authentication-method response (type >= 4).
            if (isEapAuthenticationMethodResponse(response.type)) hasSentMethodResponse = true
            bridge.sslTerminal!!.send(ByteBuffer.wrap(transportBytes))
        } finally {
            // Erase the separate plaintext copy after the synchronous TLS write.
            transportBytes.fill(0)
            bytes.fill(0)
            response.clearSensitiveData()
        }
    }

    private suspend fun sendIdentity(serverIdentity: EAPRequest) {
        EAPResponse().also {
            it.id = serverIdentity.id
            it.type = EAP_TYPE_IDENTITY
            it.typeData = bridge.HOME_USERNAME.toByteArray(Charsets.US_ASCII)
            sendResponse(it)
        }
    }

    private suspend fun sendNotificationResponse(serverRequest: EAPRequest) {
        sendResponse(buildEapNotificationResponse(serverRequest.id))
    }

    private suspend fun sendNak(serverRequest: EAPRequest) {
        if (!canSendEapNak(hasSentMethodResponse)) return
        EAPResponse().also {
            it.id = serverRequest.id
            it.type = EAP_TYPE_NAK
            it.typeData = ByteArray(1) { algorithm }
            sendResponse(it)
        }
    }

    protected abstract suspend fun responseRequest(request: EAPRequest)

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
