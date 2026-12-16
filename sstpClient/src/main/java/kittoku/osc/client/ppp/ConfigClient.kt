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
        if (options.size - offset < 2) {
            parsed.forEach { it.fill(0) }
            return null
        }
        val length = options[offset + 1].toInt() and 0xFF
        if (length < 2 || length > options.size - offset) {
            // A malformed trailing option must not strand copies of earlier options.
            parsed.forEach { it.fill(0) }
            return null
        }
        parsed += options.copyOfRange(offset, offset + length)
        offset += length
    }
    return parsed
}

/**
 * Match response options as an ordered, one-to-one subset of the request.
 * PPP Configure-Nak may alter option values, while Configure-Reject must
 * echo the complete option bytes exactly.
 */
private fun areOrderedConfigureOptionsSubset(
    requestOptions: ByteArray,
    responseOptions: ByteArray,
    requireExactBytes: Boolean
): Boolean {
    if (responseOptions.isEmpty()) return false
    val requested = splitConfigureOptions(requestOptions) ?: return false
    val response = splitConfigureOptions(responseOptions)
    if (response == null) {
        requested.forEach { it.fill(0) }
        return false
    }

    try {
        if (response.isEmpty()) return false

        var requestIndex = 0
        for (responseOption in response) {
            while (requestIndex < requested.size) {
                val requestOption = requested[requestIndex]
                val matches = if (requireExactBytes) {
                    requestOption.contentEquals(responseOption)
                } else {
                    requestOption[0] == responseOption[0]
                }
                if (matches) break
                requestIndex++
            }
            if (requestIndex >= requested.size) return false
            requestIndex++
        }
        return true
    } finally {
        // These parsed option slices are temporary validation copies, not state.
        requested.forEach { it.fill(0) }
        response.forEach { it.fill(0) }
    }
}

/** A Configure-Nak may only modify requested options, preserving order and multiplicity. */
internal fun areConfigureNakOptionsSubset(requestOptions: ByteArray, nakOptions: ByteArray): Boolean =
    areOrderedConfigureOptionsSubset(requestOptions, nakOptions, requireExactBytes = false)

/** Configure-Reject must echo an ordered, one-to-one subset of requested option bytes. */
internal fun areConfigureRejectOptionsSubset(requestOptions: ByteArray, rejectOptions: ByteArray): Boolean =
    areOrderedConfigureOptionsSubset(requestOptions, rejectOptions, requireExactBytes = true)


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

    /** Serialize and synchronously send a generated PPP frame, then erase both copies. */
    private suspend fun sendAndClear(frame: T) {
        val encoded = frame.toByteBuffer()
        try {
            bridge.sslTerminal!!.send(encoded)
        } finally {
            frame.clearPayloadData()
            if (encoded.hasArray() && !encoded.isReadOnly) encoded.array().fill(0)
        }
    }

    private suspend fun sendClientRequest(): Boolean {
        val remaining = consumePppRequestBudget(requestCount)
        if (remaining == null) {
            bridge.controlMailbox.send(ControlMessage(where, Result.ERR_COUNT_EXHAUSTED))
            return false
        }
        requestCount = remaining
        requestID = bridge.allocateNewFrameID()

        val request = createClientRequest().also { it.id = requestID }
        val encoded = request.toByteBuffer()
        try {
            // PPP Configure-Ack must repeat the Configure-Request options exactly.
            // Cache only the option bytes (the code and identifier necessarily differ).
            outstandingRequestOptions.fill(0)
            outstandingRequestOptions = encoded.array().copyOfRange(12, encoded.limit())
            bridge.sslTerminal!!.send(encoded)
        } finally {
            request.clearPayloadData()
            if (encoded.hasArray() && !encoded.isReadOnly) encoded.array().fill(0)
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

                try {
                if (received.code == LCP_CODE_CONFIGURE_REQUEST) {
                    isServerReady = false

                    val reject = tryCreateServerReject(received)
                    if (reject != null) {
                        sendAndClear(reject)
                        continue
                    }

                    val nak = tryCreateServerNak(received)
                    if (nak != null) {
                        sendAndClear(nak)
                        continue
                    }

                    sendAndClear(createServerAck(received))
                    isServerReady = true
                } else {
                    // Configure responses are meaningful only for the outstanding
                    // request. Duplicate ACKs and stale NAK/Reject frames must not
                    // restart negotiation or consume the bounded retry budget.
                    if (shouldIgnoreClientConfigureResponse(isClientReady, received.id, requestID)) {
                        continue
                    }

                    when(received.code) {
                        LCP_CODE_CONFIGURE_ACK -> {
                            val encoded = received.toByteBuffer()
                            val ackOptions = encoded.array().copyOfRange(12, encoded.limit())
                            val identical = try {
                                areConfigureAckOptionsIdentical(outstandingRequestOptions, ackOptions)
                            } finally {
                                ackOptions.fill(0)
                                if (encoded.hasArray() && !encoded.isReadOnly) encoded.array().fill(0)
                            }
                            if (!identical) {
                                // A matching identifier alone is insufficient: an
                                // altered ACK is not an acknowledgement of our request.
                                continue
                            }
                            isClientReady = true
                        }

                        LCP_CODE_CONFIGURE_NAK -> {
                            val encoded = received.toByteBuffer()
                            val nakOptions = encoded.array().copyOfRange(12, encoded.limit())
                            val validSubset = try {
                                areConfigureNakOptionsSubset(outstandingRequestOptions, nakOptions)
                            } finally {
                                nakOptions.fill(0)
                                if (encoded.hasArray() && !encoded.isReadOnly) encoded.array().fill(0)
                            }
                            if (!validSubset) continue
                            tryAcceptClientNak(received)
                            if (!sendClientRequest()) return@launch
                        }

                        LCP_CODE_CONFIGURE_REJECT -> {
                            val encoded = received.toByteBuffer()
                            val rejectOptions = encoded.array().copyOfRange(12, encoded.limit())
                            val validSubset = try {
                                areConfigureRejectOptionsSubset(outstandingRequestOptions, rejectOptions)
                            } finally {
                                rejectOptions.fill(0)
                                if (encoded.hasArray() && !encoded.isReadOnly) encoded.array().fill(0)
                            }
                            if (!validSubset) continue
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
                } finally {
                    received.clearPayloadData()
                }
            }
        }
    }

    internal fun cancel() {
        jobNegotiation?.cancel()
        mailbox.close()
    }

    /** Wait until the negotiation worker has fully stopped before teardown releases shared terminals. */
    internal suspend fun joinAndCleanup() {
        jobNegotiation?.join()
        while (true) {
            val queued = mailbox.tryReceive().getOrNull() ?: break
            queued.clearPayloadData()
        }
        outstandingRequestOptions.fill(0)
        outstandingRequestOptions = ByteArray(0)
        mailbox.cancel()
    }
}
