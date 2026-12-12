package kittoku.osc.io.incoming

import kittoku.osc.unit.ppp.PPP_PROTOCOL_IP
import kittoku.osc.unit.ppp.PPP_PROTOCOL_IPv6
import java.nio.ByteBuffer

/**
 * Validates the IP packet carried after the 8-byte SSTP/PPP DATA prefix.
 * The supplied buffer is already limited to the current SSTP frame.
 */
internal fun isValidIPDataFrame(protocol: Short, frameSize: Int, buffer: ByteBuffer): Boolean {
    if (frameSize < MIN_DATA_PACKET_SIZE) return false

    val ipStart = buffer.position() + MIN_DATA_PACKET_SIZE
    val ipSize = frameSize - MIN_DATA_PACKET_SIZE
    if (ipSize <= 0 || ipStart < 0 || ipStart + ipSize > buffer.limit()) return false

    return when (protocol) {
        PPP_PROTOCOL_IP -> {
            if (ipSize < 20) return false
            val first = buffer.get(ipStart).toInt() and 0xFF
            val version = first ushr 4
            val headerLength = (first and 0x0F) * 4
            val totalLength = ((buffer.get(ipStart + 2).toInt() and 0xFF) shl 8) or
                (buffer.get(ipStart + 3).toInt() and 0xFF)
            version == 4 && headerLength >= 20 && headerLength <= ipSize &&
                totalLength >= headerLength && totalLength == ipSize
        }

        PPP_PROTOCOL_IPv6 -> {
            if (ipSize < 40) return false
            val version = (buffer.get(ipStart).toInt() and 0xF0) ushr 4
            val payloadLength = ((buffer.get(ipStart + 4).toInt() and 0xFF) shl 8) or
                (buffer.get(ipStart + 5).toInt() and 0xFF)
            version == 6 && 40 + payloadLength == ipSize
        }

        else -> false
    }
}
