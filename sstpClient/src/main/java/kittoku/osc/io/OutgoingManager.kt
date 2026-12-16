package kittoku.osc.io

import kittoku.osc.ControlMessage
import kittoku.osc.Result
import kittoku.osc.SharedBridge
import kittoku.osc.Where
import kittoku.osc.io.incoming.isValidIPDatagram
import kittoku.osc.unit.ppp.PPP_HDLC_HEADER
import kittoku.osc.unit.ppp.PPP_PROTOCOL_IP
import kittoku.osc.unit.ppp.PPP_PROTOCOL_IPv6
import kittoku.osc.unit.sstp.SSTP_PACKET_TYPE_DATA
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer


private const val PREFIX_SIZE = 8

/** Erase a TUN datagram after the sender has copied or rejected it. */
internal fun clearOutgoingPacketBuffer(buffer: ByteBuffer) {
    if (buffer.hasArray() && !buffer.isReadOnly) {
        buffer.array().fill(0)
        buffer.clear()
    }
}

internal class OutgoingManager(private val bridge: SharedBridge) {
    private var jobMain: Job? = null
    private var jobRetrieve: Job? = null

    private val mainBuffer = ByteBuffer.allocate(bridge.sslTerminal!!.getApplicationBufferSize())
    private val channel = Channel<ByteBuffer>(0)

    internal fun launchJobMain() {
        jobMain = bridge.service.scope.launch(bridge.handler) {
            try {
                launchJobRetrieve()

                val minCapacity = PREFIX_SIZE + bridge.PPP_MTU

                while (isActive) {
                    mainBuffer.clear()

                    val firstPacket = channel.receiveCatching().getOrNull() ?: return@launch
                    try {
                        load(firstPacket)
                    } finally {
                        clearOutgoingPacketBuffer(firstPacket)
                    }

                    while (isActive) {
                        val nextPacket = channel.tryReceive().getOrNull() ?: break
                        try {
                            load(nextPacket)
                        } finally {
                            clearOutgoingPacketBuffer(nextPacket)
                        }

                        if (mainBuffer.remaining() < minCapacity) break
                    }

                    mainBuffer.flip()
                    try {
                        bridge.sslTerminal!!.send(mainBuffer)
                    } finally {
                        // The TLS engine has finished consuming this plaintext
                        // aggregate; erase it before the next TUN batch.
                        mainBuffer.array().fill(0)
                        mainBuffer.clear()
                    }
                }
            } catch (exception: Exception) {
                // Closing the socket to interrupt a blocking write is part of
                // normal teardown. Suppress only failures observed after this
                // worker has already been cancelled.
                if (isActive) throw exception
            }
        }
    }

    private fun launchJobRetrieve() {
        jobRetrieve = bridge.service.scope.launch(bridge.handler) {
            try {
                val bufferAlpha = ByteBuffer.allocate(bridge.PPP_MTU)
                val bufferBeta = ByteBuffer.allocate(bridge.PPP_MTU)
                var isBlockingAlpha = true

                try {
                    while (isActive) {
                    isBlockingAlpha = if (isBlockingAlpha) {
                        when (bridge.ipTerminal!!.readPacket(bufferAlpha)) {
                            -1 -> {
                                channel.close()
                                return@launch
                            }
                            0 -> continue
                            else -> channel.send(bufferAlpha)
                        }
                        false
                    } else {
                        when (bridge.ipTerminal!!.readPacket(bufferBeta)) {
                            -1 -> {
                                channel.close()
                                return@launch
                            }
                            0 -> continue
                            else -> channel.send(bufferBeta)
                        }
                        true
                    }
                    }
                } finally {
                    // Both TUN read buffers are owned by this worker. The
                    // Controller closes the descriptor and joins this job
                    // before session teardown proceeds, so no read can race wipe.
                    bufferAlpha.array().fill(0)
                    bufferBeta.array().fill(0)
                }
            } catch (exception: Exception) {
                // Closing the TUN descriptor interrupts FileInputStream.read().
                if (isActive) throw exception
            }
        }
    }

    private suspend fun load(packet: ByteBuffer): Boolean { // true if data protocol is enabled
        val payloadSize = packet.remaining()
        if (payloadSize == 0) return false

        val firstByte = packet.get(packet.position()).toInt() and 0xFF
        val protocol = when (firstByte ushr 4) {
            4 -> {
                if (!bridge.PPP_IPv4_ENABLED) return false

                PPP_PROTOCOL_IP
            }

            6 -> {
                if (!bridge.PPP_IPv6_ENABLED) return false

                PPP_PROTOCOL_IPv6
            }

            else -> {
                bridge.controlMailbox.send(ControlMessage(Where.OUTGOING, Result.ERR_UNKNOWN_TYPE))

                return false
            }
        }

        if (!isValidIPDatagram(protocol, packet, packet.position(), payloadSize)) {
            bridge.controlMailbox.send(ControlMessage(Where.OUTGOING, Result.ERR_INVALID_PACKET_SIZE))
            return false
        }

        mainBuffer.putShort(SSTP_PACKET_TYPE_DATA)
        mainBuffer.putShort((packet.remaining() + PREFIX_SIZE).toShort())
        mainBuffer.putShort(PPP_HDLC_HEADER)
        mainBuffer.putShort(protocol)
        mainBuffer.put(packet)
        bridge.service.recordTraffic(outDeltaBytes = payloadSize.toLong())

        return true
    }

    /**
     * Stop both data-plane coroutines and release the blocking resources they
     * may be waiting on. TUN reads and socket writes are blocking Java I/O, so
     * coroutine cancellation alone cannot guarantee either job will finish.
     *
     * Controller calls this only after the incoming dispatcher has stopped and
     * the final SSTP control packet has been sent.
     */
    internal suspend fun cancelAndJoin() {
        channel.close()
        jobMain?.cancel()
        jobRetrieve?.cancel()

        // Closing the descriptors unblocks FileInputStream.read() and socket
        // OutputStream.write() respectively. SSLTerminal.close() is safe here:
        // the final control packet has already been sent by Controller.
        runCatching { bridge.ipTerminal?.close() }
        runCatching { bridge.sslTerminal?.close() }

        jobMain?.cancelAndJoin()
        jobRetrieve?.cancelAndJoin()
    }
}
