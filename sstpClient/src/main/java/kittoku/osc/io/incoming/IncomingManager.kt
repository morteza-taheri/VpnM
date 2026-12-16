package kittoku.osc.io.incoming

import kittoku.osc.ControlMessage
import kittoku.osc.MAX_MRU
import kittoku.osc.Result
import kittoku.osc.SharedBridge
import kittoku.osc.Where
import kittoku.osc.client.SstpClient
import kittoku.osc.client.ppp.IpcpClient
import kittoku.osc.client.ppp.Ipv6cpClient
import kittoku.osc.client.ppp.LCPClient
import kittoku.osc.client.ppp.PPPClient
import kittoku.osc.client.ppp.auth.ChapClient
import kittoku.osc.client.ppp.auth.EAPClient
import kittoku.osc.client.ppp.auth.PAPClient
import kittoku.osc.extension.probeByte
import kittoku.osc.extension.probeShort
import kittoku.osc.extension.toIntAsUShort
import kittoku.osc.unit.ppp.Frame
import kittoku.osc.unit.ppp.IpcpConfigureFrame
import kittoku.osc.unit.ppp.Ipv6cpConfigureFrame
import kittoku.osc.unit.ppp.LCPConfigureFrame
import kittoku.osc.unit.ppp.LCPEchoRequest
import kittoku.osc.unit.ppp.PPP_HDLC_HEADER
import kittoku.osc.unit.ppp.PPP_PROTOCOL_CHAP
import kittoku.osc.unit.ppp.PPP_PROTOCOL_EAP
import kittoku.osc.unit.ppp.PPP_PROTOCOL_IP
import kittoku.osc.unit.ppp.PPP_PROTOCOL_IPCP
import kittoku.osc.unit.ppp.PPP_PROTOCOL_IPv6
import kittoku.osc.unit.ppp.PPP_PROTOCOL_IPv6CP
import kittoku.osc.unit.ppp.PPP_PROTOCOL_LCP
import kittoku.osc.unit.ppp.PPP_PROTOCOL_PAP
import kittoku.osc.unit.ppp.auth.ChapFrame
import kittoku.osc.unit.ppp.auth.EAPFrame
import kittoku.osc.unit.ppp.auth.PAPFrame
import kittoku.osc.unit.sstp.ControlPacket
import kittoku.osc.unit.sstp.SSTP_PACKET_TYPE_CONTROL
import kittoku.osc.unit.sstp.SSTP_PACKET_TYPE_DATA
import kittoku.osc.unit.sstp.SstpEchoRequest
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer

/**
 * BLOCK v1.0.78 (deep-review fix) — the smallest legal SSTP DATA frame.
 *
 * 4 bytes of SSTP header + 2 bytes of PPP HDLC framing + 2 bytes of PPP protocol
 * = 8. A peer that declares less than this used to pass the `4..bufferSize`
 * check, reach `processIPPacket`, and produce a NEGATIVE payload length that was
 * handed to `writePacket` — an invalid write into the TUN instead of a controlled
 * protocol shutdown.
 */
internal const val MIN_DATA_PACKET_SIZE = 8

/** SEC-F13: a PPP control frame must also carry the 1-byte code at offset 8. */
internal const val MIN_CONTROL_PACKET_SIZE = 9

/** SEC-F13: SSTP control header = version(2) + length(2) + type(2) + count(2). */
internal const val MIN_SSTP_CONTROL_HEADER_SIZE = 8

/** Zero a consumed region of a heap buffer without disturbing unread frames. */
internal fun clearByteBufferRange(buffer: ByteBuffer, start: Int, end: Int) {
    require(start >= 0 && end >= start && end <= buffer.capacity())
    if (buffer.hasArray() && !buffer.isReadOnly) {
        buffer.array().fill(0, start, end)
    }
}

internal fun shouldRunPppEchoMonitoring(isLcpOpened: Boolean): Boolean = isLcpOpened

/** Preserve a newer phase registration when a delayed owner unregisters. */
internal fun <T> unregisterMailboxIfSame(current: Channel<T>?, candidate: Channel<T>): Channel<T>? =
    if (current === candidate) null else current


private const val SSTP_ECHO_INTERVAL = 20_000L
private const val PPP_ECHO_INTERVAL = 20_000L

internal class IncomingManager(internal val bridge: SharedBridge) {
    private val bufferSize = bridge.sslTerminal!!.getApplicationBufferSize() + MAX_MRU + 8 // MAX_MRU + 8 for fragment

    private var jobMain: Job? = null
    private val mailboxRegistrationLock = Any()

    @Volatile
    internal var lcpMailbox: Channel<LCPConfigureFrame>? = null
    @Volatile
    internal var papMailbox: Channel<PAPFrame>? = null
    @Volatile
    internal var chapMailbox: Channel<ChapFrame>? = null
    @Volatile
    internal var eapMailbox: Channel<EAPFrame>? = null
    @Volatile
    internal var ipcpMailbox: Channel<IpcpConfigureFrame>? = null
    @Volatile
    internal var ipv6cpMailbox: Channel<Ipv6cpConfigureFrame>? = null
    @Volatile
    internal var pppMailbox: Channel<Frame>? = null
    @Volatile
    internal var sstpMailbox: Channel<ControlPacket>? = null

    private val sstpTimer = EchoTimer(SSTP_ECHO_INTERVAL) {
        val packet = SstpEchoRequest()
        val encoded = packet.toByteBuffer()
        try {
            bridge.sslTerminal!!.send(encoded)
        } finally {
            packet.clearPayloadData()
            if (encoded.hasArray() && !encoded.isReadOnly) encoded.array().fill(0)
        }
    }

    private val pppEchoTracker = PppEchoTracker()

    private val pppTimer = EchoTimer(PPP_ECHO_INTERVAL) {
        val frame = LCPEchoRequest().also {
            it.id = bridge.allocateNewFrameID()
            it.holder = "Abura Mashi Mashi".toByteArray(Charsets.US_ASCII)
        }
        val encoded = frame.toByteBuffer()
        try {
            // Register before writing: a fast peer may reply as soon as send() completes.
            pppEchoTracker.markSent(frame.id)
            bridge.sslTerminal!!.send(encoded)
        } finally {
            clearOutgoingPppFrame(frame, encoded)
        }
    }

    internal fun markSstpActivity() {
        sstpTimer.tick()
    }

    internal fun markLcpOpened() {
        bridge.isLcpOpened = true
        pppTimer.tick()
    }

    internal fun markPppActivity() {
        pppEchoTracker.clear()
        pppTimer.tick()
    }

    internal fun acceptPppEchoReply(identifier: Byte): Boolean {
        if (!pppEchoTracker.acceptReply(identifier)) return false
        pppTimer.tick()
        return true
    }

    internal fun <T> registerMailbox(client: T) {
        synchronized(mailboxRegistrationLock) {
            when (client) {
                is LCPClient -> lcpMailbox = client.mailbox
                is PAPClient -> papMailbox = client.mailbox
                is ChapClient -> chapMailbox = client.mailbox
                is EAPClient -> eapMailbox = client.mailbox
                is IpcpClient -> ipcpMailbox = client.mailbox
                is Ipv6cpClient -> ipv6cpMailbox = client.mailbox
                is PPPClient -> pppMailbox = client.mailbox
                is SstpClient -> sstpMailbox = client.mailbox
                else -> throw NotImplementedError(client?.toString() ?: "")
            }
        }
    }

    internal fun <T> unregisterMailbox(client: T) {
        synchronized(mailboxRegistrationLock) {
            when (client) {
                is LCPClient -> lcpMailbox = unregisterMailboxIfSame(lcpMailbox, client.mailbox)
                is PAPClient -> papMailbox = unregisterMailboxIfSame(papMailbox, client.mailbox)
                is ChapClient -> chapMailbox = unregisterMailboxIfSame(chapMailbox, client.mailbox)
                is EAPClient -> eapMailbox = unregisterMailboxIfSame(eapMailbox, client.mailbox)
                is IpcpClient -> ipcpMailbox = unregisterMailboxIfSame(ipcpMailbox, client.mailbox)
                is Ipv6cpClient -> ipv6cpMailbox = unregisterMailboxIfSame(ipv6cpMailbox, client.mailbox)
                is PPPClient -> pppMailbox = unregisterMailboxIfSame(pppMailbox, client.mailbox)
                is SstpClient -> sstpMailbox = unregisterMailboxIfSame(sstpMailbox, client.mailbox)
                else -> throw NotImplementedError(client?.toString() ?: "")
            }
        }
    }

    internal fun launchJobMain() {
        // Allocate outside the coroutine so the completion callback can be
        // registered even if the worker exits through an early return.
        val buffer = ByteBuffer.allocate(bufferSize).also { it.limit(0) }
        jobMain = bridge.service.scope.launch(bridge.handler) {

            sstpTimer.tick()
            markPppActivity()

            while (isActive) {
                if (!sstpTimer.checkAlive()) {
                    bridge.controlMailbox.send(
                        ControlMessage(Where.SSTP_CONTROL, Result.ERR_TIMEOUT)
                    )

                    return@launch
                }

                if (shouldRunPppEchoMonitoring(bridge.isLcpOpened) && !pppTimer.checkAlive()) {
                    bridge.controlMailbox.send(
                        ControlMessage(Where.PPP, Result.ERR_TIMEOUT)
                    )

                    return@launch
                }


                val size = getPacketSize(buffer)
                when (size) {
                    in 4..bufferSize -> { }

                    -1 -> {
                        bridge.sslTerminal!!.receive(buffer)
                        continue
                    }

                    else -> {
                        bridge.controlMailbox.send(
                            ControlMessage(Where.INCOMING, Result.ERR_INVALID_PACKET_SIZE)
                        )
                        return@launch
                    }
                }

                if (size > buffer.remaining()) {
                    bridge.sslTerminal!!.receive(buffer)
                    continue
                }

                /*
                 * SEC-F13: confine every parser to the bytes this frame
                 * actually declared. The receive buffer is an aggregate that
                 * can already hold the next frame, so unbounded probes/read()
                 * could walk into it and desynchronise the control protocol.
                 */
                val frameStart = buffer.position()
                val frameEnd = frameStart + size
                val savedLimit = buffer.limit()
                buffer.limit(frameEnd)
                try {
                when (buffer.probeShort(0)) {
                    SSTP_PACKET_TYPE_DATA -> {
                        // BLOCK v1.0.78: a DATA frame shorter than its own header
                        // chain is malformed, not merely odd — refuse it before
                        // probeShort(4)/probeShort(6) read past the frame.
                        if (size < MIN_DATA_PACKET_SIZE) {
                            bridge.controlMailbox.send(
                                ControlMessage(Where.INCOMING, Result.ERR_INVALID_PACKET_SIZE)
                            )
                            return@launch
                        }

                        // LCP MRU is the maximum PPP Information-field size we
                        // agreed to receive. The eight-byte SSTP/PPP prefix is
                        // outside that field; reject oversized DATA before any
                        // parser or TUN write can consume it.
                        if (!isWithinNegotiatedPppMru(size, bridge.currentMRU)) {
                            bridge.controlMailbox.send(
                                ControlMessage(Where.INCOMING, Result.ERR_INVALID_PACKET_SIZE)
                            )
                            return@launch
                        }

                        if (buffer.probeShort(4) != PPP_HDLC_HEADER) {
                            bridge.controlMailbox.send(
                                ControlMessage(Where.SSTP_DATA, Result.ERR_UNKNOWN_TYPE)
                            )
                            return@launch
                        }

                                val protocol = buffer.probeShort(6)


                        // DATA
                        if (protocol == PPP_PROTOCOL_IP) {
                            if (!processIPPacket(PPP_PROTOCOL_IP, bridge.PPP_IPv4_ENABLED, size, buffer)) {
                                return@launch
                            }
                            continue
                        }

                        if (protocol == PPP_PROTOCOL_IPv6) {
                            if (!processIPPacket(PPP_PROTOCOL_IPv6, bridge.PPP_IPv6_ENABLED, size, buffer)) {
                                return@launch
                            }
                            continue
                        }
                        

                        // CONTROL
                        // SEC-F13: a PPP control frame needs its 1-byte code
                        // at offset 8, i.e. at least 9 bytes of frame.
                        if (size < MIN_CONTROL_PACKET_SIZE) {
                            bridge.controlMailbox.send(
                                ControlMessage(Where.INCOMING, Result.ERR_INVALID_PACKET_SIZE)
                            )
                            return@launch
                        }
                        val code = buffer.probeByte(8)
                        val isGo = when (protocol) {
                            PPP_PROTOCOL_LCP -> processLcpFrame(code, buffer)
                            PPP_PROTOCOL_PAP -> processPAPFrame(code, buffer)
                            PPP_PROTOCOL_CHAP -> processChapFrame(code, buffer)
                            PPP_PROTOCOL_EAP -> processEAPFrame(code, buffer)
                            PPP_PROTOCOL_IPCP -> processIpcpFrame(code, buffer)
                            PPP_PROTOCOL_IPv6CP -> processIpv6cpFrame(code, buffer)
                            else -> processUnknownProtocol(protocol, size, buffer)
                        }

                        if (!isGo) {
                            return@launch
                        }
                    }

                    SSTP_PACKET_TYPE_CONTROL -> {
                        // SEC-F13: readHeader() consumes 8 bytes (version,
                        // length, type, attribute count). A shorter declared
                        // frame must be rejected before any probe/read.
                        if (size < MIN_SSTP_CONTROL_HEADER_SIZE) {
                            bridge.controlMailbox.send(
                                ControlMessage(Where.INCOMING, Result.ERR_INVALID_PACKET_SIZE)
                            )
                            return@launch
                        }
                        if (!processControlPacket(buffer.probeShort(4), buffer)) {
                            return@launch
                        }
                    }

                    else -> {
                        bridge.controlMailbox.send(
                            ControlMessage(Where.INCOMING, Result.ERR_UNKNOWN_TYPE)
                        )

                        return@launch
                    }
                }
                } finally {
                    // SEC-F13: restore the aggregate buffer's limit and make
                    // consumption exactly one frame, even if a parser stopped
                    // early. Otherwise a malformed frame would be re-parsed or
                    // would swallow the beginning of the next one.
                    buffer.limit(savedLimit)
                    if (buffer.position() < frameEnd) {
                        buffer.position(frameEnd)
                    }
                    // This frame has been synchronously parsed/dispatched (IP
                    // payloads have already been written to TUN); preserve any
                    // coalesced following frame while erasing this one.
                    clearByteBufferRange(buffer, frameStart, frameEnd)
                }
            }
        }

        // Registered outside the coroutine body, so early returns, cancellation,
        // and exceptions all erase a partial frame or unread tail after worker exit.
        jobMain?.invokeOnCompletion {
            buffer.array().fill(0)
            buffer.clear()
            buffer.limit(0)
        }
    }

    private fun getPacketSize(buffer: ByteBuffer): Int {
        return if (buffer.remaining() < 4) {
            -1
        } else {
            buffer.probeShort(2).toIntAsUShort()
        }
    }

    internal suspend fun cancelAndJoin() {
        pppEchoTracker.clear()
        jobMain?.cancelAndJoin()

        // No dispatcher coroutine can access these mailboxes after the join.
        lcpMailbox = null
        papMailbox = null
        chapMailbox = null
        eapMailbox = null
        ipcpMailbox = null
        ipv6cpMailbox = null
        pppMailbox = null
        sstpMailbox = null
    }
}
