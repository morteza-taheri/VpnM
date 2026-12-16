package kittoku.osc.io.incoming

import kittoku.osc.ControlMessage
import kittoku.osc.Result
import kittoku.osc.Where
import kittoku.osc.extension.move
import kittoku.osc.unit.DataUnit
import kittoku.osc.unit.ppp.IpcpConfigureAck
import kittoku.osc.unit.ppp.IpcpConfigureNak
import kittoku.osc.unit.ppp.IpcpConfigureReject
import kittoku.osc.unit.ppp.IpcpConfigureRequest
import kittoku.osc.unit.ppp.Ipv6cpConfigureAck
import kittoku.osc.unit.ppp.Ipv6cpConfigureNak
import kittoku.osc.unit.ppp.Ipv6cpConfigureReject
import kittoku.osc.unit.ppp.Ipv6cpConfigureRequest
import kittoku.osc.unit.ppp.LCPCodeReject
import kittoku.osc.unit.ppp.LCPConfigureAck
import kittoku.osc.unit.ppp.LCPConfigureNak
import kittoku.osc.unit.ppp.LCPConfigureReject
import kittoku.osc.unit.ppp.LCPConfigureRequest
import kittoku.osc.unit.ppp.LCPEchoReply
import kittoku.osc.unit.ppp.LCPEchoRequest
import kittoku.osc.unit.ppp.LCPProtocolReject
import kittoku.osc.unit.ppp.LCPTerminalAck
import kittoku.osc.unit.ppp.LCPTerminalRequest
import kittoku.osc.unit.ppp.LCP_CODE_CODE_REJECT
import kittoku.osc.unit.ppp.LCP_CODE_CONFIGURE_ACK
import kittoku.osc.unit.ppp.LCP_CODE_CONFIGURE_NAK
import kittoku.osc.unit.ppp.LCP_CODE_CONFIGURE_REJECT
import kittoku.osc.unit.ppp.LCP_CODE_CONFIGURE_REQUEST
import kittoku.osc.unit.ppp.LCP_CODE_DISCARD_REQUEST
import kittoku.osc.unit.ppp.LCP_CODE_ECHO_REPLY
import kittoku.osc.unit.ppp.LCP_CODE_ECHO_REQUEST
import kittoku.osc.unit.ppp.LCP_CODE_PROTOCOL_REJECT
import kittoku.osc.unit.ppp.LCP_CODE_TERMINATE_ACK
import kittoku.osc.unit.ppp.LCP_CODE_TERMINATE_REQUEST
import kittoku.osc.unit.ppp.LcpDiscardRequest
import kittoku.osc.unit.ppp.auth.CHAP_CODE_CHALLENGE
import kittoku.osc.unit.ppp.auth.CHAP_CODE_FAILURE
import kittoku.osc.unit.ppp.auth.CHAP_CODE_RESPONSE
import kittoku.osc.unit.ppp.auth.CHAP_CODE_SUCCESS
import kittoku.osc.unit.ppp.auth.ChapChallenge
import kittoku.osc.unit.ppp.auth.ChapFailure
import kittoku.osc.unit.ppp.auth.ChapResponse
import kittoku.osc.unit.ppp.auth.ChapSuccess
import kittoku.osc.unit.ppp.auth.EAPFailure
import kittoku.osc.unit.ppp.auth.EAPRequest
import kittoku.osc.unit.ppp.auth.EAPResponse
import kittoku.osc.unit.ppp.auth.EAPSuccess
import kittoku.osc.unit.ppp.auth.EAP_CODE_FAILURE
import kittoku.osc.unit.ppp.auth.EAP_CODE_REQUEST
import kittoku.osc.unit.ppp.auth.EAP_CODE_RESPONSE
import kittoku.osc.unit.ppp.auth.EAP_CODE_SUCCESS
import kittoku.osc.unit.ppp.auth.PAPAuthenticateAck
import kittoku.osc.unit.ppp.auth.PAPAuthenticateNak
import kittoku.osc.unit.ppp.auth.PAPAuthenticateRequest
import kittoku.osc.unit.ppp.auth.PAP_CODE_AUTHENTICATE_ACK
import kittoku.osc.unit.ppp.auth.PAP_CODE_AUTHENTICATE_NAK
import kittoku.osc.unit.ppp.auth.PAP_CODE_AUTHENTICATE_REQUEST
import kittoku.osc.unit.sstp.SSTP_MESSAGE_TYPE_CALL_ABORT
import kittoku.osc.unit.sstp.SSTP_MESSAGE_TYPE_CALL_CONNECTED
import kittoku.osc.unit.sstp.SSTP_MESSAGE_TYPE_CALL_CONNECT_ACK
import kittoku.osc.unit.sstp.SSTP_MESSAGE_TYPE_CALL_CONNECT_NAK
import kittoku.osc.unit.sstp.SSTP_MESSAGE_TYPE_CALL_CONNECT_REQUEST
import kittoku.osc.unit.sstp.SSTP_MESSAGE_TYPE_CALL_DISCONNECT
import kittoku.osc.unit.sstp.SSTP_MESSAGE_TYPE_CALL_DISCONNECT_ACK
import kittoku.osc.unit.sstp.SSTP_MESSAGE_TYPE_ECHO_REQUEST
import kittoku.osc.unit.sstp.SSTP_MESSAGE_TYPE_ECHO_RESPONSE
import kittoku.osc.unit.sstp.SstpCallAbort
import kittoku.osc.unit.sstp.SstpCallConnectAck
import kittoku.osc.unit.sstp.SstpCallConnectNak
import kittoku.osc.unit.sstp.SstpCallConnectRequest
import kittoku.osc.unit.sstp.SstpCallConnected
import kittoku.osc.unit.sstp.SstpCallDisconnect
import kittoku.osc.unit.sstp.SstpCallDisconnectAck
import kittoku.osc.unit.sstp.SstpEchoRequest
import kittoku.osc.unit.sstp.SstpEchoResponse
import java.nio.ByteBuffer
import kotlinx.coroutines.channels.Channel



/** Erase both the source PPP frame and its serialized copy after synchronous TLS send. */
internal fun clearOutgoingPppFrame(frame: kittoku.osc.unit.ppp.Frame, encoded: ByteBuffer) {
    frame.clearPayloadData()
    if (encoded.hasArray() && !encoded.isReadOnly) {
        encoded.array().fill(0)
    }
}

/** Offer a parsed auth frame without suspending behind a closing/full phase mailbox. */
internal fun <T> offerAuthFrameOrDispose(
    mailbox: Channel<T>?,
    frame: T,
    dispose: (T) -> Unit
): Boolean {
    val result = mailbox?.trySend(frame)
    if (result?.isSuccess == true) return true
    dispose(frame)
    return false
}

private suspend fun IncomingManager.tryReadDataUnit(
    unit: DataUnit,
    buffer: ByteBuffer,
    clearOnFailure: () -> Unit = {}
): Exception? {
    try {
        unit.read(buffer)
    } catch (e: Exception) { // need to save packet log
        // A parser may have allocated payload arrays before discovering a
        // malformed trailing field. Dispose those arrays before abandoning it.
        runCatching(clearOnFailure)
        bridge.controlMailbox.send(
            ControlMessage(Where.INCOMING, Result.ERR_PARSING_FAILED)
        )

        return e
    }

    return null
}

internal suspend fun IncomingManager.processControlPacket(type: Short, buffer: ByteBuffer): Boolean {
    val packet = when (type) {
        SSTP_MESSAGE_TYPE_CALL_CONNECT_REQUEST -> SstpCallConnectRequest()
        SSTP_MESSAGE_TYPE_CALL_CONNECT_ACK -> SstpCallConnectAck()
        SSTP_MESSAGE_TYPE_CALL_CONNECT_NAK -> SstpCallConnectNak()
        SSTP_MESSAGE_TYPE_CALL_CONNECTED -> SstpCallConnected()
        SSTP_MESSAGE_TYPE_CALL_ABORT -> SstpCallAbort()
        SSTP_MESSAGE_TYPE_CALL_DISCONNECT -> SstpCallDisconnect()
        SSTP_MESSAGE_TYPE_CALL_DISCONNECT_ACK -> SstpCallDisconnectAck()
        SSTP_MESSAGE_TYPE_ECHO_REQUEST -> SstpEchoRequest()
        SSTP_MESSAGE_TYPE_ECHO_RESPONSE -> SstpEchoResponse()
        else -> {
            bridge.controlMailbox.send(
                ControlMessage(Where.SSTP_CONTROL, Result.ERR_UNKNOWN_TYPE)
            )

            return false
        }
    }

    if (tryReadDataUnit(packet, buffer) != null) {
        // Parsing may have populated only part of a variable-length attribute.
        packet.clearPayloadData()
        return false
    }

    val mailbox = sstpMailbox
    if (mailbox == null) {
        packet.clearPayloadData()
    } else {
        try {
            mailbox.send(packet)
        } catch (failure: Throwable) {
            // Ownership transfers only when the channel accepts the packet.
            packet.clearPayloadData()
            throw failure
        }
    }
    markSstpActivity()

    return true
}

internal suspend fun IncomingManager.processLcpFrame(code: Byte, buffer: ByteBuffer): Boolean {
    if (code in 1..4) {
        val configureFrame = when (code) {
            LCP_CODE_CONFIGURE_REQUEST -> LCPConfigureRequest()
            LCP_CODE_CONFIGURE_ACK -> LCPConfigureAck()
            LCP_CODE_CONFIGURE_NAK -> LCPConfigureNak()
            LCP_CODE_CONFIGURE_REJECT -> LCPConfigureReject()
            else -> throw NotImplementedError(code.toString())
        }

        tryReadDataUnit(configureFrame, buffer) { configureFrame.clearPayloadData() }?.also {
            return false
        }

        lcpMailbox?.send(configureFrame)
        markSstpActivity()
        markPppActivity()
        return true
    }

    if (code in 5..11) {
        val frame = when (code) {
            LCP_CODE_TERMINATE_REQUEST -> LCPTerminalRequest()
            LCP_CODE_TERMINATE_ACK -> LCPTerminalAck()
            LCP_CODE_CODE_REJECT -> LCPCodeReject()
            LCP_CODE_PROTOCOL_REJECT -> LCPProtocolReject()
            LCP_CODE_ECHO_REQUEST -> LCPEchoRequest()
            LCP_CODE_ECHO_REPLY -> LCPEchoReply()
            LCP_CODE_DISCARD_REQUEST -> LcpDiscardRequest()
            else -> throw NotImplementedError(code.toString())
        }

        tryReadDataUnit(frame, buffer) { frame.clearPayloadData() }?.also {
            return false
        }

        pppMailbox?.send(frame)
        markSstpActivity()
        if (frame is LCPEchoReply) {
            // A stale or unrelated reply is not proof that our probe succeeded.
            acceptPppEchoReply(frame.id)
        } else {
            markPppActivity()
        }
        return true
    }

    bridge.controlMailbox.send(
        ControlMessage(Where.LCP, Result.ERR_UNKNOWN_TYPE)
    )

    return false
}

internal suspend fun IncomingManager.processPAPFrame(code: Byte, buffer: ByteBuffer): Boolean {
    val frame = when (code) {
        PAP_CODE_AUTHENTICATE_REQUEST -> PAPAuthenticateRequest()
        PAP_CODE_AUTHENTICATE_ACK -> PAPAuthenticateAck()
        PAP_CODE_AUTHENTICATE_NAK -> PAPAuthenticateNak()
        else -> {
            bridge.controlMailbox.send(
                ControlMessage(Where.PAP, Result.ERR_UNKNOWN_TYPE)
            )

            return false
        }
    }

    tryReadDataUnit(frame, buffer) { frame.clearSensitiveData() }?.also {
        return false
    }

    offerAuthFrameOrDispose(papMailbox, frame) { it.clearSensitiveData() }
    markSstpActivity()
    markPppActivity()
    return true
}

internal suspend fun IncomingManager.processChapFrame(code: Byte, buffer: ByteBuffer): Boolean {
    val frame = when (code) {
        CHAP_CODE_CHALLENGE -> ChapChallenge()
        CHAP_CODE_RESPONSE -> ChapResponse()
        CHAP_CODE_SUCCESS -> ChapSuccess()
        CHAP_CODE_FAILURE -> ChapFailure()
        else -> {
            bridge.controlMailbox.send(
                ControlMessage(Where.CHAP, Result.ERR_UNKNOWN_TYPE)
            )

            return false
        }
    }

    tryReadDataUnit(frame, buffer) { frame.clearSensitiveData() }?.also {
        return false
    }

    offerAuthFrameOrDispose(chapMailbox, frame) { it.clearSensitiveData() }
    markSstpActivity()
    markPppActivity()
    return true
}

internal suspend fun IncomingManager.processEAPFrame(code: Byte, buffer: ByteBuffer): Boolean {
    val frame = when (code) {
        EAP_CODE_REQUEST -> EAPRequest()
        EAP_CODE_RESPONSE -> EAPResponse()
        EAP_CODE_SUCCESS -> EAPSuccess()
        EAP_CODE_FAILURE -> EAPFailure()
        else -> {
            bridge.controlMailbox.send(
                ControlMessage(Where.EAP, Result.ERR_UNKNOWN_TYPE)
            )

            return false
        }
    }

    tryReadDataUnit(frame, buffer) { frame.clearSensitiveData() }?.also {
        return false
    }

    offerAuthFrameOrDispose(eapMailbox, frame) { it.clearSensitiveData() }
    markSstpActivity()
    markPppActivity()
    return true
}

internal suspend fun IncomingManager.processIpcpFrame(code: Byte, buffer: ByteBuffer): Boolean {
    val frame = when (code) {
        LCP_CODE_CONFIGURE_REQUEST -> IpcpConfigureRequest()
        LCP_CODE_CONFIGURE_ACK -> IpcpConfigureAck()
        LCP_CODE_CONFIGURE_NAK -> IpcpConfigureNak()
        LCP_CODE_CONFIGURE_REJECT -> IpcpConfigureReject()
        else -> {
            bridge.controlMailbox.send(
                ControlMessage(Where.IPCP, Result.ERR_UNKNOWN_TYPE)
            )

            return false
        }
    }

    tryReadDataUnit(frame, buffer) { frame.clearPayloadData() }?.also {
        return false
    }

    ipcpMailbox?.send(frame)
    markSstpActivity()
    markPppActivity()
    return true
}

internal suspend fun IncomingManager.processIpv6cpFrame(code: Byte, buffer: ByteBuffer): Boolean {
    val frame = when (code) {
        LCP_CODE_CONFIGURE_REQUEST -> Ipv6cpConfigureRequest()
        LCP_CODE_CONFIGURE_ACK -> Ipv6cpConfigureAck()
        LCP_CODE_CONFIGURE_NAK -> Ipv6cpConfigureNak()
        LCP_CODE_CONFIGURE_REJECT -> Ipv6cpConfigureReject()
        else -> {
            bridge.controlMailbox.send(
                ControlMessage(Where.IPV6CP, Result.ERR_UNKNOWN_TYPE)
            )

            return false
        }
    }

    tryReadDataUnit(frame, buffer) { frame.clearPayloadData() }?.also {
        return false
    }

    ipv6cpMailbox?.send(frame)
    markSstpActivity()
    markPppActivity()
    return true
}

internal suspend fun IncomingManager.processUnknownProtocol(protocol: Short, packetSize: Int, buffer: ByteBuffer): Boolean {
    val reject = LCPProtocolReject().also {
        it.rejectedProtocol = protocol
        it.id = bridge.allocateNewFrameID()
        val infoStart = buffer.position() + 8
        val infoStop = buffer.position() + packetSize
        it.holder = buffer.array().sliceArray(infoStart until infoStop)
    }
    val encoded = reject.toByteBuffer()
    try {
        bridge.sslTerminal!!.send(encoded)
    } finally {
        // send() consumes the plaintext synchronously; neither retained copy is
        // needed once it returns or throws.
        clearOutgoingPppFrame(reject, encoded)
    }

    buffer.move(packetSize)
    markSstpActivity()
    markPppActivity()

    return true
}

internal suspend fun IncomingManager.processIPPacket(
    protocol: Short,
    isEnabledProtocol: Boolean,
    packetSize: Int,
    buffer: ByteBuffer
): Boolean {
    if (!isValidIPDataFrame(protocol, packetSize, buffer)) {
        bridge.controlMailbox.send(
            ControlMessage(Where.INCOMING, Result.ERR_INVALID_PACKET_SIZE)
        )
        return false
    }

    if (isEnabledProtocol) {
        val start = buffer.position() + MIN_DATA_PACKET_SIZE
        val ipPacketSize = packetSize - MIN_DATA_PACKET_SIZE
        bridge.ipTerminal!!.writePacket(start, ipPacketSize, buffer)
        bridge.service.recordTraffic(inDeltaBytes = ipPacketSize.toLong())
    }

    buffer.move(packetSize)
    markSstpActivity()
    markPppActivity()
    return true
}
