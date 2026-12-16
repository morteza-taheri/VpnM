package kittoku.osc.client.ppp

import kittoku.osc.ControlMessage
import kittoku.osc.Result
import kittoku.osc.SharedBridge
import kittoku.osc.Where
import kittoku.osc.unit.ppp.Frame
import kittoku.osc.unit.ppp.LCPCodeReject
import kittoku.osc.unit.ppp.LCPEchoReply
import kittoku.osc.unit.ppp.LCPEchoRequest
import kittoku.osc.unit.ppp.LCPProtocolReject
import kittoku.osc.unit.ppp.PPP_PROTOCOL_IPv6CP
import kittoku.osc.unit.ppp.LCPTerminalAck
import kittoku.osc.unit.ppp.LCPTerminalRequest
import kittoku.osc.unit.ppp.LcpDiscardRequest
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch


internal fun shouldReplyToLcpEcho(isLcpOpened: Boolean): Boolean = isLcpOpened

internal fun protocolRejectWhere(rejectedProtocol: Short): Where =
    if (rejectedProtocol == PPP_PROTOCOL_IPv6CP) Where.IPV6CP else Where.PPP

/** Build an RFC-compliant LCP Echo-Reply by reflecting the peer's magic number and data. */
internal fun createLcpEchoReply(request: LCPEchoRequest): LCPEchoReply =
    LCPEchoReply().also {
        it.id = request.id
        // This client does not negotiate the LCP Magic-Number option, so RFC 1661 requires zero.
        it.magicNumber = 0
        it.holder = request.holder.copyOf()
    }

internal class PPPClient(val bridge: SharedBridge) {
    internal val mailbox = Channel<Frame>(Channel.BUFFERED)

    private var jobControl: Job? = null

    /** Send a generated PPP frame and erase its source and serialized buffers. */
    private suspend fun sendAndClear(frame: Frame) {
        val encoded = frame.toByteBuffer()
        try {
            bridge.sslTerminal!!.send(encoded)
        } finally {
            frame.clearPayloadData()
            if (encoded.hasArray() && !encoded.isReadOnly) encoded.array().fill(0)
        }
    }

    internal fun launchJobControl() {
        jobControl = bridge.service.scope.launch(bridge.handler) {
            while (isActive) {
                val received = mailbox.receive()
                try {
                when (received) {
                    is LCPEchoRequest -> {
                        // RFC 1661: Echo-Request is answered only while LCP is Opened.
                        if (shouldReplyToLcpEcho(bridge.isLcpOpened)) {
                            sendAndClear(createLcpEchoReply(received))
                        }
                    }

                    is LCPEchoReply -> { }

                    is LcpDiscardRequest -> { }

                    is LCPTerminalRequest -> {
                        sendAndClear(LCPTerminalAck().also { it.id = received.id })

                        bridge.controlMailbox.send(
                            ControlMessage(Where.PPP, Result.ERR_TERMINATE_REQUESTED)
                        )
                    }

                    is LCPProtocolReject -> {
                        bridge.controlMailbox.send(
                            ControlMessage(
                                protocolRejectWhere(received.rejectedProtocol),
                                Result.ERR_PROTOCOL_REJECTED,
                                "Rejected PPP protocol 0x%04X".format(received.rejectedProtocol.toInt() and 0xFFFF)
                            )
                        )
                    }

                    is LCPCodeReject -> {
                        bridge.controlMailbox.send(
                            ControlMessage(Where.PPP, Result.ERR_CODE_REJECTED)
                        )
                    }

                    else -> {
                        bridge.controlMailbox.send(
                            ControlMessage(Where.PPP, Result.ERR_UNEXPECTED_MESSAGE)
                        )
                    }
                }
                } finally {
                    received.clearPayloadData()
                }
            }
        }
    }

    internal fun cancel() {
        jobControl?.cancel()
        mailbox.close()
    }

    /** Join after terminal closure has unblocked any in-flight TLS write. */
    internal suspend fun joinAndCleanup() {
        jobControl?.join()
        while (true) {
            val queued = mailbox.tryReceive().getOrNull() ?: break
            queued.clearPayloadData()
        }
        mailbox.cancel()
    }
}
