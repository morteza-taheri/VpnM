package kittoku.osc.client.ppp

import kittoku.osc.ControlMessage
import kittoku.osc.Result
import kittoku.osc.SharedBridge
import kittoku.osc.Where
import kittoku.osc.unit.ppp.Frame
import kittoku.osc.unit.ppp.LCP_CODE_CONFIGURE_ACK
import kittoku.osc.unit.ppp.LCP_CODE_CONFIGURE_NAK
import kittoku.osc.unit.ppp.LCP_CODE_CONFIGURE_REJECT
import kittoku.osc.unit.ppp.LCP_CODE_CONFIGURE_REQUEST
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull


private const val PPP_REQUEST_INTERVAL = 3000L
private const val PPP_REQUEST_COUNT = 10
internal const val PPP_NEGOTIATION_TIMEOUT = PPP_REQUEST_INTERVAL * PPP_REQUEST_COUNT + 5_000L

internal fun consumePppRequestBudget(remainingRequests: Int): Int? =
    if (remainingRequests > 0) remainingRequests - 1 else null

/** Ignore stale or duplicate Configure responses without disturbing an open negotiation. */
internal fun shouldIgnoreClientConfigureResponse(
    isClientReady: Boolean,
    receivedIdentifier: Byte,
    outstandingIdentifier: Byte
): Boolean = isClientReady || receivedIdentifier != outstandingIdentifier

internal fun areConfigureAckOptionsIdentical(requestOptions: ByteArray, ackOptions: ByteArray): Boolean =
    requestOptions.contentEquals(ackOptions)

private fun splitConfigureOptions(options: ByteArray): List<ByteArray>? {
    val parsed = mutableListOf<ByteArray>()
    var offset = 0
    while (offset < options.size) {
        if (options.size - offset < 2) return null
        val length = options[offset + 1].toInt() and 0xFF
        if (length < 2 || length > options.size - offset) return null
        parsed += options.copyOfRange(offset, offset + length)
        offset += length
    }
    return parsed
}

/** A Configure-Nak may only propose options present in our outstanding request. */
internal fun areConfigureNakOptionsSubset(requestOptions: ByteArray, nakOptions: ByteArray): Boolean {
    if (nakOptions.isEmpty()) return false
    val requested = splitConfigureOptions(requestOptions) ?: return false
    val proposed = splitConfigureOptions(nakOptions) ?: return false
    val requestedTypes = requested.map { it[0] }.toSet()
    return proposed.isNotEmpty() && proposed.all { it[0] in requestedTypes }
}

/** Configure-Reject must echo exact option bytes that appeared in our request. */
internal fun areConfigureRejectOptionsSubset(requestOptions: ByteArray, rejectOptions: ByteArray): Boolean {
    if (rejectOptions.isEmpty()) return false
    val requested = splitConfigureOptions(requestOptions) ?: return false
    val rejected = splitConfigureOptions(rejectOptions) ?: return false
    return rejected.isNotEmpty() && rejected.all { rejectedOption ->
        requested.any { it.contentEquals(rejectedOption) }
    }
}


internal abstract class ConfigClient<T: Frame>(private val where: Where, protected val bridge: SharedBridge) {
    internal val mailbox = Channel<T>(Channel.BUFFERED)

    private var jobNegotiation: Job? = null

    private var requestID: Byte = 0 // for only client
    private var requestCount = PPP_REQUEST_COUNT
    private var outstandingRequestOptions = ByteArray(0)

    private var isClientReady = false
    private var isServerReady = false

    private val isOpen: Boolean
        get() = isClientReady && isServerReady

    protected abstract fun tryCreateServerReject(request: T): T?

    protected abstract fun tryCreateServerNak(request: T): T?

    protected abstract fun createServerAck(request: T): T

    protected abstract fun createClientRequest(): T

    protected abstract suspend fun tryAcceptClientReject(reject: T)

    protected abstract suspend fun tryAcceptClientNak(nak: T)

    private suspend fun sendClientRequest(): Boolean {
        val remaining = consumePppRequestBudget(requestCount)
        if (remaining == null) {
            bridge.controlMailbox.send(ControlMessage(where, Result.ERR_COUNT_EXHAUSTED))
            return false
        }
        requestCount = remaining
        requestID = bridge.allocateNewFrameID()

        createClientRequest().also {
            it.id = requestID
            val frame = it.toByteBuffer()
            // PPP Configure-Ack must repeat the Configure-Request options exactly.
            // Cache only the option bytes (the code and identifier necessarily differ).
            outstandingRequestOptions = frame.array().copyOfRange(12, frame.limit())
            bridge.sslTerminal!!.send(frame)
        }
        return true
    }

    internal fun launchJobNegotiation() {
        jobNegotiation = bridge.service.scope.launch(bridge.handler) {
            if (!sendClientRequest()) return@launch

            while (isActive) {
                val tried  = withTimeoutOrNull(PPP_REQUEST_INTERVAL) { mailbox.receive() }


                val received: T // accept only CONFIGURE_[REQUEST|ACK|NAK|REJECT]
                if (tried == null) {
                    isClientReady = false

                    if (!sendClientRequest()) return@launch

                    continue
                } else {
                    received = tried
                }


                if (received.code == LCP_CODE_CONFIGURE_REQUEST) {
                    isServerReady = false

                    val reject = tryCreateServerReject(received)
                    if (reject != null) {
                        bridge.sslTerminal!!.send(reject.toByteBuffer())
                        continue
                    }

                    val nak = tryCreateServerNak(received)
                    if (nak != null) {
                        bridge.sslTerminal!!.send(nak.toByteBuffer())
                        continue
                    }

                    createServerAck(received).also {
                        bridge.sslTerminal!!.send(it.toByteBuffer())
                        isServerReady = true
                    }
                } else {
                    // Configure responses are meaningful only for the outstanding
                    // request. Duplicate ACKs and stale NAK/Reject frames must not
                    // restart negotiation or consume the bounded retry budget.
                    if (shouldIgnoreClientConfigureResponse(isClientReady, received.id, requestID)) {
                        continue
                    }

                    when(received.code) {
                        LCP_CODE_CONFIGURE_ACK -> {
                            val ack = received.toByteBuffer()
                            val ackOptions = ack.array().copyOfRange(12, ack.limit())
                            if (!areConfigureAckOptionsIdentical(outstandingRequestOptions, ackOptions)) {
                                // A matching identifier alone is insufficient: an
                                // altered ACK is not an acknowledgement of our request.
                                continue
                            }
                            isClientReady = true
                        }

                        LCP_CODE_CONFIGURE_NAK -> {
                            val nakOptions = received.toByteBuffer().let { frame ->
                                frame.array().copyOfRange(12, frame.limit())
                            }
                            if (!areConfigureNakOptionsSubset(outstandingRequestOptions, nakOptions)) {
                                continue
                            }
                            tryAcceptClientNak(received)
                            if (!sendClientRequest()) return@launch
                        }

                        LCP_CODE_CONFIGURE_REJECT -> {
                            val rejectOptions = received.toByteBuffer().let { frame ->
                                frame.array().copyOfRange(12, frame.limit())
                            }
                            if (!areConfigureRejectOptionsSubset(outstandingRequestOptions, rejectOptions)) {
                                continue
                            }
                            tryAcceptClientReject(received)
                            if (!sendClientRequest()) return@launch
                        }
                    }
                }

                if (isOpen) {
                    requestCount = PPP_REQUEST_COUNT
                    bridge.controlMailbox.send(ControlMessage(where, Result.PROCEEDED))

                    break
                }
            }
        }
    }

    internal fun cancel() {
        jobNegotiation?.cancel()
        mailbox.close()
    }
}
