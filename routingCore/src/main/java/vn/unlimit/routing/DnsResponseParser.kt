package vn.unlimit.routing

import java.net.InetAddress

/**
 * Small, allocation-bounded parser for DNS responses observed by a future
 * VPN-engine DNS relay. It does not perform DNS I/O or change routes itself.
 *
 * Compression pointers are supported and bounded; malformed/truncated packets
 * are rejected as a whole. Only IN-class A, AAAA and CNAME answers are exposed.
 */
object DnsResponseParser {
    data class AddressAnswer(
        val hostname: String,
        val address: String,
        val ttlSeconds: Long,
    )

    data class ParsedResponse(
        val questions: List<String>,
        val addresses: List<AddressAnswer>,
        val cnames: Map<String, String>,
        /** TTL for each CNAME edge, in seconds. */
        val cnameTtls: Map<String, Long> = emptyMap(),
    )

    fun parse(packet: ByteArray): ParsedResponse? {
        if (packet.size !in MIN_PACKET_SIZE..MAX_PACKET_SIZE) return null
        return try {
            val flags = u16(packet, 2)
            if (flags and 0x8000 == 0 || flags and 0x000f != 0) return null
            val qd = u16(packet, 4)
            val an = u16(packet, 6)
            val ns = u16(packet, 8)
            val ar = u16(packet, 10)
            if (qd > MAX_QUESTIONS || an + ns + ar > MAX_RECORDS) return null

            var offset = HEADER_SIZE
            val questions = ArrayList<String>(qd)
            repeat(qd) {
                val name = readName(packet, offset) ?: return null
                questions += name.first
                offset = name.second
                if (offset + 4 > packet.size) return null
                offset += 4 // QTYPE + QCLASS
            }

            val addresses = ArrayList<AddressAnswer>()
            val cnames = LinkedHashMap<String, String>()
            val cnameTtls = LinkedHashMap<String, Long>()
            repeat(an + ns + ar) { index ->
                val name = readName(packet, offset) ?: return null
                offset = name.second
                if (offset + 10 > packet.size) return null
                val type = u16(packet, offset)
                val clazz = u16(packet, offset + 2)
                val ttl = u32(packet, offset + 4)
                val rdLength = u16(packet, offset + 8)
                val dataOffset = offset + 10
                val end = dataOffset + rdLength
                if (end > packet.size) return null

                // Only answer-section IN records affect domain-to-IP mapping.
                if (index < an && clazz == CLASS_IN) {
                    when (type) {
                        TYPE_A -> if (rdLength == 4) {
                            addresses += AddressAnswer(
                                name.first,
                                InetAddress.getByAddress(packet.copyOfRange(dataOffset, end)).hostAddress,
                                ttl,
                            )
                        }
                        TYPE_AAAA -> if (rdLength == 16) {
                            addresses += AddressAnswer(
                                name.first,
                                InetAddress.getByAddress(packet.copyOfRange(dataOffset, end)).hostAddress,
                                ttl,
                            )
                        }
                        TYPE_CNAME -> {
                            val target = readName(packet, dataOffset) ?: return null
                            if (target.second != end) return null
                            cnames[name.first] = target.first
                            cnameTtls[name.first] = ttl
                        }
                    }
                }
                offset = end
            }
            ParsedResponse(questions, addresses, cnames, cnameTtls)
        } catch (_: IndexOutOfBoundsException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** Returns normalized name and offset immediately after its encoded form. */
    private fun readName(packet: ByteArray, start: Int): Pair<String, Int>? {
        if (start !in packet.indices) return null
        val labels = ArrayList<String>()
        var cursor = start
        var nextOffset = -1
        var jumps = 0
        var totalLength = 0
        while (true) {
            if (cursor !in packet.indices || jumps > MAX_POINTER_JUMPS) return null
            val length = packet[cursor].toInt() and 0xff
            when {
                length == 0 -> {
                    if (nextOffset < 0) nextOffset = cursor + 1
                    break
                }
                length and 0xc0 == 0xc0 -> {
                    if (cursor + 1 >= packet.size) return null
                    val pointer = ((length and 0x3f) shl 8) or (packet[cursor + 1].toInt() and 0xff)
                    if (pointer >= packet.size || pointer >= cursor) return null
                    if (nextOffset < 0) nextOffset = cursor + 2
                    cursor = pointer
                    jumps++
                }
                length and 0xc0 != 0 || length > 63 -> return null
                else -> {
                    val end = cursor + 1 + length
                    if (end > packet.size) return null
                    val label = packet.copyOfRange(cursor + 1, end).toString(Charsets.US_ASCII)
                    if (label.isEmpty() || label.any { it.code !in 0x21..0x7e || it == '.' }) return null
                    totalLength += length + if (labels.isEmpty()) 0 else 1
                    if (totalLength > 253) return null
                    labels += label
                    cursor = end
                }
            }
        }
        val normalized = DomainRule.exact(labels.joinToString("."))?.value ?: return null
        return normalized to nextOffset
    }

    private fun u16(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)

    private fun u32(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xff) shl 24) or
            ((bytes[offset + 1].toLong() and 0xff) shl 16) or
            ((bytes[offset + 2].toLong() and 0xff) shl 8) or
            (bytes[offset + 3].toLong() and 0xff)

    private const val HEADER_SIZE = 12
    private const val MIN_PACKET_SIZE = 12
    private const val MAX_PACKET_SIZE = 65535
    private const val MAX_QUESTIONS = 16
    private const val MAX_RECORDS = 512
    private const val MAX_POINTER_JUMPS = 16
    private const val CLASS_IN = 1
    private const val TYPE_A = 1
    private const val TYPE_CNAME = 5
    private const val TYPE_AAAA = 28
}
