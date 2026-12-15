package kittoku.osc.io.incoming

import kittoku.osc.unit.ppp.PPP_PROTOCOL_IP
import kittoku.osc.unit.ppp.PPP_PROTOCOL_IPv6
import java.nio.ByteBuffer

/** The SSTP/PPP DATA prefix is eight bytes; the remainder is the PPP Information field. */
internal fun isWithinNegotiatedPppMru(frameSize: Int, negotiatedMru: Int): Boolean =
    frameSize >= MIN_DATA_PACKET_SIZE && negotiatedMru >= 0 &&
        frameSize - MIN_DATA_PACKET_SIZE <= maxOf(kittoku.osc.DEFAULT_MRU, negotiatedMru)

/**
 * Validates the IP packet carried after the 8-byte SSTP/PPP DATA prefix.
 * The supplied buffer is already limited to the current SSTP frame.
 */
internal fun isValidIPDataFrame(protocol: Short, frameSize: Int, buffer: ByteBuffer): Boolean {
    if (frameSize < MIN_DATA_PACKET_SIZE) return false
    val ipStart = buffer.position() + MIN_DATA_PACKET_SIZE
    val ipSize = frameSize - MIN_DATA_PACKET_SIZE
    if (ipStart < 0 || ipStart + ipSize > buffer.limit()) return false
    return isValidIPDatagram(protocol, buffer, ipStart, ipSize)
}

internal fun isValidIPDatagram(protocol: Short, buffer: ByteBuffer, start: Int, size: Int): Boolean {
    if (size <= 0 || start < 0 || start + size > buffer.limit()) return false

    return when (protocol) {
        PPP_PROTOCOL_IP -> {
            if (size < 20) return false
            val first = buffer.get(start).toInt() and 0xFF
            val version = first ushr 4
            val headerLength = (first and 0x0F) * 4
            val totalLength = ((buffer.get(start + 2).toInt() and 0xFF) shl 8) or
                (buffer.get(start + 3).toInt() and 0xFF)
            version == 4 && headerLength >= 20 && headerLength <= size &&
                totalLength >= headerLength && totalLength == size
        }

        PPP_PROTOCOL_IPv6 -> {
            if (size < 40) return false
            val version = (buffer.get(start).toInt() and 0xF0) ushr 4
            val payloadLength = ((buffer.get(start + 4).toInt() and 0xFF) shl 8) or
                (buffer.get(start + 5).toInt() and 0xFF)
            version == 6 && 40 + payloadLength == size
        }

        else -> false
    }
}
