package kittoku.osc.client

import kittoku.osc.ControlMessage
import kittoku.osc.Result
import kittoku.osc.SharedBridge
import kittoku.osc.Where
import kittoku.osc.preference.AUTH_PROTOCOL_EAP_MSCHAPv2
import kittoku.osc.preference.AUTH_PROTOCOL_MSCHAPv2
import kittoku.osc.preference.AUTH_PROTOCOl_PAP
import kittoku.osc.unit.sstp.CERT_HASH_PROTOCOL_SHA1
import kittoku.osc.unit.sstp.CERT_HASH_PROTOCOL_SHA256
import kittoku.osc.unit.sstp.ControlPacket
import kittoku.osc.unit.sstp.SSTP_MESSAGE_TYPE_CALL_ABORT
import kittoku.osc.unit.sstp.SSTP_MESSAGE_TYPE_CALL_DISCONNECT
import kittoku.osc.unit.sstp.SSTP_MESSAGE_TYPE_CALL_DISCONNECT_ACK
import kittoku.osc.unit.sstp.SstpCallAbort
import kittoku.osc.unit.sstp.SstpCallConnectAck
import kittoku.osc.unit.sstp.SstpCallConnectNak
import kittoku.osc.unit.sstp.SstpCallConnectRequest
import kittoku.osc.unit.sstp.SstpCallConnected
import kittoku.osc.unit.sstp.SstpCallDisconnect
import kittoku.osc.unit.sstp.SstpCallDisconnectAck
import kittoku.osc.unit.sstp.SstpEchoRequest
import kittoku.osc.unit.sstp.SstpEchoResponse
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec


private const val SSTP_REQUEST_INTERVAL = 60_000L
private const val SSTP_REQUEST_COUNT = 3
// Leave a small scheduling margin so Controller does not time out at
// the same instant the final request window reports exhaustion.
internal const val SSTP_REQUEST_TIMEOUT = SSTP_REQUEST_INTERVAL * SSTP_REQUEST_COUNT + 5_000L

private class HashSetting(hashProtocol: Byte) {
    val digestProtocol: String

    init {
        digestProtocol = when (hashProtocol) {
            CERT_HASH_PROTOCOL_SHA1 -> "SHA-1"
            CERT_HASH_PROTOCOL_SHA256 -> "SHA-256"
            else -> throw NotImplementedError(hashProtocol.toString())
        }
    }
}

internal fun calculateSstpCompoundMac(
    hashProtocol: Byte,
    hlak: ByteArray,
    zeroMacCallConnectedPacket: ByteArray
): ByteArray {
    require(hlak.size == 32) { "SSTP HLAK must be 32 bytes" }
    require(zeroMacCallConnectedPacket.size == 112) { "Invalid Call-Connected packet size" }
    val expectedHeader = byteArrayOf(
        0x10, 0x01, 0x00, 0x70, 0x00, 0x04, 0x00, 0x01,
        0x00, 0x03, 0x00, 0x68
    )
    require(expectedHeader.indices.all { zeroMacCallConnectedPacket[it] == expectedHeader[it] }) {
        "Invalid SSTP Call-Connected header"
    }
    require(zeroMacCallConnectedPacket[15] == hashProtocol) { "Hash protocol mismatch" }
    require((80 until 112).all { zeroMacCallConnectedPacket[it] == 0.toByte() }) {
        "Compound MAC field and padding must be zero during calculation"
    }

    val (macName, outputLength) = when (hashProtocol) {
        CERT_HASH_PROTOCOL_SHA1 -> "HmacSHA1" to 20
        CERT_HASH_PROTOCOL_SHA256 -> "HmacSHA256" to 32
        else -> throw NotImplementedError(hashProtocol.toString())
    }
    val seed = "SSTP inner method derived CMK".toByteArray(Charsets.US_ASCII)
    val cmkInput = ByteBuffer.allocate(seed.size + 3)
        .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        .put(seed)
        .putShort(outputLength.toShort())
        .put(1)
        .array()
    var cmk: ByteArray? = null
    try {
        val mac = Mac.getInstance(macName)
        mac.init(SecretKeySpec(hlak, macName))
        cmk = mac.doFinal(cmkInput)
        mac.init(SecretKeySpec(cmk, macName))
        return mac.doFinal(zeroMacCallConnectedPacket)
    } finally {
        cmk?.fill(0)
        cmkInput.fill(0)
        seed.fill(0)
    }
}

internal class SstpClient(val bridge: SharedBridge) {
    internal val mailbox = Channel<ControlPacket>(Channel.BUFFERED)

    private var jobRequest: Job? = null
    private var jobControl: Job? = null

    internal fun launchJobControl() {
        jobControl = bridge.service.scope.launch(bridge.handler) {
            while (isActive) {
                val packet = mailbox.receive()
                try {
                    when (packet) {
                    is SstpEchoRequest -> {
                        val response = SstpEchoResponse()
                        val encoded = response.toByteBuffer()
                        try {
                            bridge.sslTerminal!!.send(encoded)
                        } finally {
                            response.clearPayloadData()
                            if (encoded.hasArray() && !encoded.isReadOnly) encoded.array().fill(0)
                        }
                    }

                    is SstpEchoResponse -> { }

                    is SstpCallDisconnect -> {
                        bridge.controlMailbox.send(
                            ControlMessage(Where.SSTP_CONTROL, Result.ERR_DISCONNECT_REQUESTED)
                        )
                    }

                    is SstpCallAbort -> {
                        bridge.controlMailbox.send(
                            ControlMessage(Where.SSTP_CONTROL, Result.ERR_ABORT_REQUESTED)
                        )
                    }

                    else -> {
                        bridge.controlMailbox.send(
                            ControlMessage(Where.SSTP_CONTROL, Result.ERR_UNEXPECTED_MESSAGE)
                        )
                    }
                    }
                } finally {
                    packet.clearPayloadData()
                }
            }

        }
    }

    internal fun launchJobRequest() {
        jobRequest = bridge.service.scope.launch(bridge.handler) {
            val request = SstpCallConnectRequest()
            var requestCount = SSTP_REQUEST_COUNT

            val received: ControlPacket
            while (true) {
                requestCount--
                if (requestCount < 0) {
                    bridge.controlMailbox.send(
                        ControlMessage(Where.SSTP_REQUEST, Result.ERR_COUNT_EXHAUSTED)
                    )

                    return@launch
                }

                val encodedRequest = request.toByteBuffer()
                try {
                    bridge.sslTerminal!!.send(encodedRequest)
                } finally {
                    if (encodedRequest.hasArray() && !encodedRequest.isReadOnly) encodedRequest.array().fill(0)
                }

                received = withTimeoutOrNull(SSTP_REQUEST_INTERVAL) { mailbox.receive() } ?: continue

                break
            }

            try {
                when (received) {
                is SstpCallConnectAck -> {
                    bridge.hashProtocol = when (received.request.bitmask.toInt()) {
                        in 2..3 -> CERT_HASH_PROTOCOL_SHA256
                        1 -> CERT_HASH_PROTOCOL_SHA1
                        else -> {
                            bridge.controlMailbox.send(
                                ControlMessage(Where.SSTP_HASH, Result.ERR_UNKNOWN_TYPE)
                            )

                            return@launch
                        }
                    }

                    received.request.nonce.copyInto(bridge.nonce)

                    bridge.controlMailbox.send(
                        ControlMessage(Where.SSTP_REQUEST, Result.PROCEEDED)
                    )
                }

                is SstpCallConnectNak -> {
                    bridge.controlMailbox.send(
                        ControlMessage(Where.SSTP_REQUEST, Result.ERR_NEGATIVE_ACKNOWLEDGED)
                    )
                }

                is SstpCallDisconnect -> {
                    bridge.controlMailbox.send(
                        ControlMessage(Where.SSTP_REQUEST, Result.ERR_DISCONNECT_REQUESTED)
                    )
                }

                is SstpCallAbort -> {
                    bridge.controlMailbox.send(
                        ControlMessage(Where.SSTP_REQUEST, Result.ERR_ABORT_REQUESTED)
                    )
                }

                else -> {
                    bridge.controlMailbox.send(
                        ControlMessage(Where.SSTP_REQUEST, Result.ERR_UNEXPECTED_MESSAGE)
                    )
                }
                }
            } finally {
                received.clearPayloadData()
            }
        }
    }

    internal suspend fun sendCallConnected() {
        val call = SstpCallConnected()
        val cmacInputBuffer = ByteBuffer.allocate(call.length)
        var encodedPacket: ByteBuffer? = null

        try {
            val hashSetting = HashSetting(bridge.hashProtocol)
            bridge.nonce.copyInto(call.binding.nonce)
            val certificateHash = MessageDigest.getInstance(hashSetting.digestProtocol)
                .digest(bridge.sslTerminal!!.getServerCertificate())
            try {
                certificateHash.copyInto(call.binding.certHash)
            } finally {
                certificateHash.fill(0)
            }

            call.binding.hashProtocol = bridge.hashProtocol
            call.write(cmacInputBuffer)

            val hlak = when (bridge.currentAuth) {
                AUTH_PROTOCOl_PAP -> ByteArray(32)
                AUTH_PROTOCOL_MSCHAPv2, AUTH_PROTOCOL_EAP_MSCHAPv2 -> bridge.hlak!!
                else -> throw NotImplementedError(bridge.currentAuth)
            }

            try {
                val cmac = calculateSstpCompoundMac(
                    bridge.hashProtocol,
                    hlak,
                    cmacInputBuffer.array()
                )
                try {
                    cmac.copyInto(call.binding.compoundMac)
                } finally {
                    cmac.fill(0)
                }

                encodedPacket = call.toByteBuffer()
                bridge.sslTerminal!!.send(encodedPacket!!)
            } finally {
                // HLAK is single-use for this SSTP crypto-binding operation.
                // Clear the bridge reference even if the TLS write fails.
                hlak.fill(0)
                if (bridge.currentAuth != AUTH_PROTOCOl_PAP) {
                    bridge.hlak = null
                }
            }
        } finally {
            // The caller-owned serialized packet is consumed synchronously by SSLTerminal.send().
            encodedPacket?.let { if (it.hasArray()) it.array().fill(0) }
            cmacInputBuffer.array().fill(0)
            call.clearPayloadData()
            // The server Nonce is consumed by this single Crypto Binding.
            bridge.nonce.fill(0)
        }
    }

    internal suspend fun sendLastPacket(type: Short) {
        val packet = when (type) {
            SSTP_MESSAGE_TYPE_CALL_DISCONNECT -> SstpCallDisconnect()
            SSTP_MESSAGE_TYPE_CALL_DISCONNECT_ACK -> SstpCallDisconnectAck()
            SSTP_MESSAGE_TYPE_CALL_ABORT -> SstpCallAbort()

            else -> throw NotImplementedError(type.toString())
        }

        var encodedPacket: ByteBuffer? = null
        try { // maybe the socket is no longer available
            encodedPacket = packet.toByteBuffer()
            bridge.sslTerminal!!.send(encodedPacket!!)
        } catch (_: Throwable) {
        } finally {
            encodedPacket?.let { if (it.hasArray()) it.array().fill(0) }
            packet.clearPayloadData()
        }
    }

    internal fun cancel() {
        jobRequest?.cancel()
        jobControl?.cancel()
        mailbox.close()
    }

    /** Wait for both SSTP workers before releasing session state. */
    internal suspend fun joinAndCleanup() {
        jobRequest?.join()
        jobControl?.join()

        // Workers have stopped; any remaining packets are now exclusively owned here.
        while (true) {
            val packet = mailbox.tryReceive().getOrNull() ?: break
            packet.clearPayloadData()
        }
        mailbox.cancel()
    }
}
