package vn.unlimit.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IpPacketMetadataParserTest {
    @Test fun parsesIpv4TcpPortsAndHonorsSliceOffset() {
        val packet = byteArrayOf(9, 9) + ipv4(protocol = 6, payload = tcp(443, 52_000))
        val parsed = IpPacketMetadataParser.parse(packet, offset = 2, length = packet.size - 2)!!

        assertEquals(4, parsed.ipVersion)
        assertEquals("192.0.2.10", parsed.sourceAddress)
        assertEquals("198.51.100.20", parsed.destinationAddress)
        assertEquals(IpPacketMetadataParser.Transport.TCP, parsed.transport)
        assertEquals(443, parsed.sourcePort)
        assertEquals(52_000, parsed.destinationPort)
        assertFalse(parsed.isFragmented)
        assertTrue(parsed.isFirstFragment)
    }

    @Test fun parsesIpv4UdpAndDoesNotInventPortsForNonInitialFragment() {
        val normal = IpPacketMetadataParser.parse(ipv4(protocol = 17, payload = udp(53, 40_000)))!!
        assertEquals(IpPacketMetadataParser.Transport.UDP, normal.transport)
        assertEquals(53, normal.sourcePort)

        val laterFragment = IpPacketMetadataParser.parse(
            ipv4(protocol = 17, payload = byteArrayOf(1, 2, 3, 4), fragmentField = 1),
        )!!
        assertTrue(laterFragment.isFragmented)
        assertFalse(laterFragment.isFirstFragment)
        assertNull(laterFragment.sourcePort)
        assertNull(laterFragment.destinationPort)
        assertNull(laterFragment.transportOffset)
    }

    @Test fun parsesFirstIpv4FragmentAndAllowsUdpDatagramToContinue() {
        val first = IpPacketMetadataParser.parse(
            ipv4(protocol = 17, payload = udp(12_345, 443, declaredLength = 120), fragmentField = 0x2000),
        )!!
        assertTrue(first.isFragmented)
        assertTrue(first.isFirstFragment)
        assertEquals(12_345, first.sourcePort)
        assertEquals(443, first.destinationPort)
    }

    @Test fun parsesIpv6TcpAndHopByHopUdp() {
        val tcpPacket = IpPacketMetadataParser.parse(
            ipv6(nextHeader = 6, payload = tcp(443, 50_000)),
        )!!
        assertEquals(6, tcpPacket.ipVersion)
        assertEquals("2001:db8:0:0:0:0:0:1", tcpPacket.sourceAddress)
        assertEquals(IpPacketMetadataParser.Transport.TCP, tcpPacket.transport)
        assertEquals(443, tcpPacket.sourcePort)

        val hopByHop = byteArrayOf(17, 0, 0, 0, 0, 0, 0, 0)
        val udpPacket = IpPacketMetadataParser.parse(
            ipv6(nextHeader = 0, payload = hopByHop + udp(53, 53)),
        )!!
        assertEquals(IpPacketMetadataParser.Transport.UDP, udpPacket.transport)
        assertEquals(53, udpPacket.destinationPort)
        assertEquals(48, udpPacket.transportOffset)
    }

    @Test fun ipv6NonInitialFragmentDoesNotExposeTransportPorts() {
        val fragmentHeader = byteArrayOf(
            17, 0, 0, 8, // next header UDP; fragment offset = 1
            0, 0, 0, 1,  // identification
        )
        val parsed = IpPacketMetadataParser.parse(
            ipv6(nextHeader = 44, payload = fragmentHeader + byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)),
        )!!
        assertTrue(parsed.isFragmented)
        assertFalse(parsed.isFirstFragment)
        assertEquals(IpPacketMetadataParser.Transport.UDP, parsed.transport)
        assertNull(parsed.sourcePort)
        assertNull(parsed.transportOffset)
    }

    @Test fun rejectsMalformedLengthsHeadersAndTruncatedPackets() {
        assertNull(IpPacketMetadataParser.parse(byteArrayOf(0x45)))
        assertNull(IpPacketMetadataParser.parse(ipv4(protocol = 6, payload = tcp(1, 2)).copyOf(25)))

        val invalidTcp = tcp(1, 2).also { it[12] = 0x40 }
        assertNull(IpPacketMetadataParser.parse(ipv4(protocol = 6, payload = invalidTcp)))

        val invalidExtension = byteArrayOf(17, 20, 0, 0, 0, 0, 0, 0)
        assertNull(IpPacketMetadataParser.parse(ipv6(nextHeader = 0, payload = invalidExtension)))
    }

    @Test fun preservesUnknownIpProtocolsWithoutGuessingPorts() {
        val parsed = IpPacketMetadataParser.parse(ipv4(protocol = 1, payload = byteArrayOf(8, 0, 0, 0)))!!
        assertEquals(IpPacketMetadataParser.Transport.OTHER, parsed.transport)
        assertNull(parsed.sourcePort)
        assertNull(parsed.destinationPort)
    }

    private fun tcp(source: Int, destination: Int): ByteArray =
        byteArrayOf(
            (source ushr 8).toByte(), source.toByte(),
            (destination ushr 8).toByte(), destination.toByte(),
            0, 0, 0, 0, 0, 0, 0, 0,
            0x50, 0x10, 0, 0, 0, 0, 0, 0,
        )

    private fun udp(source: Int, destination: Int, declaredLength: Int = 8): ByteArray =
        byteArrayOf(
            (source ushr 8).toByte(), source.toByte(),
            (destination ushr 8).toByte(), destination.toByte(),
            (declaredLength ushr 8).toByte(), declaredLength.toByte(),
            0, 0,
        )

    private fun ipv4(
        protocol: Int,
        payload: ByteArray,
        fragmentField: Int = 0,
    ): ByteArray {
        val total = 20 + payload.size
        return byteArrayOf(
            0x45, 0, (total ushr 8).toByte(), total.toByte(),
            0, 1, (fragmentField ushr 8).toByte(), fragmentField.toByte(),
            64, protocol.toByte(), 0, 0,
            192.toByte(), 0, 2, 10,
            198.toByte(), 51, 100, 20,
        ) + payload
    }

    private fun ipv6(nextHeader: Int, payload: ByteArray): ByteArray {
        val size = payload.size
        return byteArrayOf(
            0x60, 0, 0, 0, (size ushr 8).toByte(), size.toByte(),
            nextHeader.toByte(), 64,
            0x20, 0x01, 0x0d, 0xb8.toByte(), 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 1,
            0x20, 0x01, 0x0d, 0xb8.toByte(), 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 2,
        ) + payload
    }
}
