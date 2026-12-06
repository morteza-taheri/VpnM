package vn.unlimit.routing

import java.net.InetAddress

/**
 * Bounded, side-effect-free IPv4/IPv6 packet metadata parser for the split-routing
 * proof of concept. It never chooses an outbound or changes Android VPN routes.
 *
 * Non-initial fragments intentionally have no transport ports. Unsupported or
 * malformed extension-header chains fail closed (null), rather than guessing.
 */
object IpPacketMetadataParser {
    enum class Transport { TCP, UDP, OTHER }

    data class Metadata(
        val ipVersion: Int,
        val sourceAddress: String,
        val destinationAddress: String,
        val protocolNumber: Int,
        val transport: Transport,
        val sourcePort: Int?,
        val destinationPort: Int?,
        val isFragmented: Boolean,
        val isFirstFragment: Boolean,
        val packetLength: Int,
        val transportOffset: Int?,
    )

    fun parse(packet: ByteArray, offset: Int = 0, length: Int = packet.size): Metadata? {
        if (offset < 0 || length <= 0 || offset > packet.size - length || length > MAX_PACKET_SIZE) {
            return null
        }
        return when ((packet[offset].toInt() ushr 4) and 0x0f) {
            IPV4 -> parseIpv4(packet, offset, length)
            IPV6 -> parseIpv6(packet, offset, length)
            else -> null
        }
    }

    private fun parseIpv4(bytes: ByteArray, start: Int, available: Int): Metadata? {
        if (available < IPV4_MIN_HEADER) return null
        val headerLength = (u8(bytes, start) and 0x0f) * 4
        val totalLength = u16(bytes, start + 2)
        if (headerLength < IPV4_MIN_HEADER || headerLength > available ||
            totalLength < headerLength || totalLength > available
        ) return null

        val fragment = u16(bytes, start + 6)
        val fragmentOffset = fragment and 0x1fff
        val moreFragments = fragment and 0x2000 != 0
        val firstFragment = fragmentOffset == 0
        val protocol = u8(bytes, start + 9)
        val transportOffset = start + headerLength
        val transportBytes = totalLength - headerLength
        val transport = transport(protocol)
        val ports = if (firstFragment && transport != Transport.OTHER) {
            readPorts(bytes, transportOffset, transportBytes, transport, !moreFragments) ?: return null
        } else null

        return Metadata(
            ipVersion = IPV4,
            sourceAddress = ipv4Address(bytes, start + 12),
            destinationAddress = ipv4Address(bytes, start + 16),
            protocolNumber = protocol,
            transport = transport,
            sourcePort = ports?.first,
            destinationPort = ports?.second,
            isFragmented = fragmentOffset != 0 || moreFragments,
            isFirstFragment = firstFragment,
            packetLength = totalLength,
            transportOffset = if (firstFragment) transportOffset else null,
        )
    }

    private fun parseIpv6(bytes: ByteArray, start: Int, available: Int): Metadata? {
        if (available < IPV6_HEADER) return null
        val payloadLength = u16(bytes, start + 4)
        // Jumbograms need the IPv6 Jumbo Payload option and are deliberately
        // unsupported in this bounded first-stage parser.
        if (payloadLength == 0 || payloadLength + IPV6_HEADER > available) return null
        val packetLength = IPV6_HEADER + payloadLength
        var nextHeader = u8(bytes, start + 6)
        var cursor = start + IPV6_HEADER
        val end = start + packetLength
        var fragmented = false
        var firstFragment = true
        var extensionCount = 0

        while (nextHeader in IPV6_EXTENSION_HEADERS) {
            if (++extensionCount > MAX_EXTENSION_HEADERS) return null
            when (nextHeader) {
                IPV6_FRAGMENT -> {
                    if (cursor + 8 > end) return null
                    val fragmentField = u16(bytes, cursor + 2)
                    val fragmentOffset = (fragmentField ushr 3) and 0x1fff
                    fragmented = true
                    firstFragment = fragmentOffset == 0
                    nextHeader = u8(bytes, cursor)
                    cursor += 8
                    if (!firstFragment) break
                }
                IPV6_AH -> {
                    if (cursor + 2 > end) return null
                    val size = (u8(bytes, cursor + 1) + 2) * 4
                    if (size < 8 || cursor + size > end) return null
                    nextHeader = u8(bytes, cursor)
                    cursor += size
                }
                else -> {
                    if (cursor + 2 > end) return null
                    val size = (u8(bytes, cursor + 1) + 1) * 8
                    if (size < 8 || cursor + size > end) return null
                    nextHeader = u8(bytes, cursor)
                    cursor += size
                }
            }
        }

        val transport = transport(nextHeader)
        val transportBytes = end - cursor
        val ports = if (firstFragment && transport != Transport.OTHER) {
            readPorts(bytes, cursor, transportBytes, transport, !fragmented) ?: return null
        } else null

        return Metadata(
            ipVersion = IPV6,
            sourceAddress = ipv6Address(bytes, start + 8),
            destinationAddress = ipv6Address(bytes, start + 24),
            protocolNumber = nextHeader,
            transport = transport,
            sourcePort = ports?.first,
            destinationPort = ports?.second,
            isFragmented = fragmented,
            isFirstFragment = firstFragment,
            packetLength = packetLength,
            transportOffset = if (firstFragment) cursor else null,
        )
    }

    private fun readPorts(
        bytes: ByteArray,
        offset: Int,
        available: Int,
        transport: Transport,
        requireCompleteDatagram: Boolean,
    ): Pair<Int, Int>? {
        if (available < 4) return null
        val source = u16(bytes, offset)
        val destination = u16(bytes, offset + 2)
        when (transport) {
            Transport.TCP -> {
                if (available < TCP_MIN_HEADER) return null
                val headerLength = ((u8(bytes, offset + 12) ushr 4) and 0x0f) * 4
                if (headerLength < TCP_MIN_HEADER || headerLength > available) return null
            }
            Transport.UDP -> {
                if (available < UDP_HEADER) return null
                val udpLength = u16(bytes, offset + 4)
                if (udpLength < UDP_HEADER || (requireCompleteDatagram && udpLength > available)) return null
            }
            Transport.OTHER -> return null
        }
        return source to destination
    }

    private fun transport(protocol: Int): Transport = when (protocol) {
        PROTOCOL_TCP -> Transport.TCP
        PROTOCOL_UDP -> Transport.UDP
        else -> Transport.OTHER
    }

    private fun ipv4Address(bytes: ByteArray, offset: Int): String =
        (0..3).joinToString(".") { u8(bytes, offset + it).toString() }

    private fun ipv6Address(bytes: ByteArray, offset: Int): String =
        InetAddress.getByAddress(bytes.copyOfRange(offset, offset + 16)).hostAddress.lowercase()

    private fun u8(bytes: ByteArray, offset: Int): Int = bytes[offset].toInt() and 0xff

    private fun u16(bytes: ByteArray, offset: Int): Int =
        (u8(bytes, offset) shl 8) or u8(bytes, offset + 1)

    private const val IPV4 = 4
    private const val IPV6 = 6
    private const val IPV4_MIN_HEADER = 20
    private const val IPV6_HEADER = 40
    private const val TCP_MIN_HEADER = 20
    private const val UDP_HEADER = 8
    private const val PROTOCOL_TCP = 6
    private const val PROTOCOL_UDP = 17
    private const val IPV6_HOP_BY_HOP = 0
    private const val IPV6_ROUTING = 43
    private const val IPV6_FRAGMENT = 44
    private const val IPV6_ESP = 50
    private const val IPV6_AH = 51
    private const val IPV6_NO_NEXT = 59
    private const val IPV6_DESTINATION = 60
    private const val MAX_EXTENSION_HEADERS = 8
    private const val MAX_PACKET_SIZE = 65_575
    private val IPV6_EXTENSION_HEADERS = setOf(
        IPV6_HOP_BY_HOP, IPV6_ROUTING, IPV6_FRAGMENT, IPV6_AH, IPV6_DESTINATION,
    )
}
