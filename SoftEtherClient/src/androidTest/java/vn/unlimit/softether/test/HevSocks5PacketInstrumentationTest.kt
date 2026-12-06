package vn.unlimit.softether.test

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import hev.htproxy.TProxyService
import java.io.DataInputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * End-to-end, loopback-only packet tests for the test APK's Hev 2.20.0 runtime.
 * No physical network, VPN service, or production engine is involved.
 */
@RunWith(AndroidJUnit4::class)
class HevSocks5PacketInstrumentationTest {
    private fun config(port: Int): File {
        val context = androidx.test.platform.app.InstrumentationRegistry
            .getInstrumentation().targetContext
        return File(context.cacheDir, "hev-packet-${System.nanoTime()}.yml").apply {
            writeText(
                """
                tunnel:
                  name: tun0
                  mtu: 1500
                  ipv4: 198.18.0.1
                  ipv6: 'fc00::1'
                  icmp: 'off'
                socks5:
                  port: $port
                  address: 127.0.0.1
                  udp: 'udp'
                """.trimIndent()
            )
        }
    }

    private fun awaitReady() {
        val until = SystemClock.elapsedRealtime() + 5_000
        while (SystemClock.elapsedRealtime() < until &&
            TProxyService.TProxyGetState() != 2) {
            SystemClock.sleep(20)
        }
        assertEquals(
            "Hev init failed: ${TProxyService.TProxyGetLastError()}",
            2, TProxyService.TProxyGetState()
        )
    }

    private fun start(fd: Int, config: File) {
        assertTrue(TProxyService.TProxyStartService(config.absolutePath, fd))
        awaitReady()
    }

    private fun stopAndClose(pair: IntArray, config: File) {
        try {
            TProxyService.TProxyStopService()
        } finally {
            NativePacketSocketPair.nativeClose(pair[0])
            NativePacketSocketPair.nativeClose(pair[1])
            config.delete()
        }
    }

    private fun readSocksRequest(input: DataInputStream): Pair<Int, ByteArray> {
        val head = ByteArray(4)
        input.readFully(head)
        assertEquals(5, head[0].toInt() and 0xff)
        val addressLength = when (head[3].toInt() and 0xff) {
            1 -> 4
            4 -> 16
            3 -> input.readUnsignedByte()
            else -> throw AssertionError("Unsupported SOCKS5 address type")
        }
        val tail = ByteArray(addressLength + 2)
        input.readFully(tail)
        return (head[1].toInt() and 0xff) to (head + tail)
    }

    private fun socksHandshake(socket: Socket, expectedCommand: Int): ByteArray {
        socket.soTimeout = 5_000
        val input = DataInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        val greetingHeader = ByteArray(2)
        input.readFully(greetingHeader)
        assertEquals(5, greetingHeader[0].toInt() and 0xff)
        val methodCount = greetingHeader[1].toInt() and 0xff
        assertTrue("SOCKS5 client offered no authentication methods", methodCount > 0)
        val methods = ByteArray(methodCount)
        input.readFully(methods)
        assertTrue(
            "SOCKS5 client did not offer no-authentication",
            methods.any { (it.toInt() and 0xff) == 0 }
        )
        output.write(byteArrayOf(5, 0))
        val (command, request) = readSocksRequest(input)
        assertEquals(expectedCommand, command)
        return request
    }

    @Test
    fun ipv4TcpSynCreatesSocks5ConnectRequest() {
        val pair = NativePacketSocketPair.nativeCreate()
        assertNotNull(pair)
        val fds = pair!!
        val proxy = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val config = config(proxy.localPort)
        val connected = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val serverThread = Thread {
            try {
                proxy.accept().use { socket ->
                    socksHandshake(socket, 1)
                    socket.getOutputStream().write(
                        byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0x12, 0x34)
                    )
                    connected.countDown()
                    // Keep the SOCKS control channel alive until the test stops Hev.
                    try { while (socket.getInputStream().read() >= 0) Unit } catch (_: Exception) {}
                }
            } catch (t: Throwable) {
                failure.set(t)
                connected.countDown()
            }
        }.apply { isDaemon = true; start() }

        try {
            start(fds[0], config)
            val syn = ipv4TcpSyn(
                source = byteArrayOf(198.toByte(), 18, 0, 1),
                destination = byteArrayOf(203.toByte(), 0, 113, 9),
                sourcePort = 40_001,
                destinationPort = 443
            )
            assertEquals(syn.size, NativePacketSocketPair.nativeWrite(fds[1], syn))

            // Hev's lwIP stack completes the client-side three-way handshake
            // before its TCP accept callback creates the SOCKS5 CONNECT session.
            val synAck = NativePacketSocketPair.nativeRead(fds[1], 5_000)
            assertNotNull("TCP SYN-ACK did not return through the packet fd", synAck)
            val returned = synAck!!
            assertTrue("Returned packet is not IPv4/TCP SYN-ACK",
                returned.size >= 40 &&
                    (returned[0].toInt() and 0x0f) == 5 &&
                    (returned[9].toInt() and 0xff) == 6 &&
                    (returned[33].toInt() and 0x12) == 0x12)
            assertEquals(443, ((returned[20].toInt() and 0xff) shl 8) or
                (returned[21].toInt() and 0xff))
            assertEquals(40_001, ((returned[22].toInt() and 0xff) shl 8) or
                (returned[23].toInt() and 0xff))

            val serverSequence = read32(returned, 24)
            val ack = ipv4TcpAck(
                source = byteArrayOf(198.toByte(), 18, 0, 1),
                destination = byteArrayOf(203.toByte(), 0, 113, 9),
                sourcePort = 40_001,
                destinationPort = 443,
                sequence = 0x10203041L,
                acknowledgment = serverSequence + 1
            )
            assertEquals(ack.size, NativePacketSocketPair.nativeWrite(fds[1], ack))
            assertTrue("Hev did not issue SOCKS5 CONNECT after TCP handshake",
                connected.await(7, TimeUnit.SECONDS))
            failure.get()?.let { throw AssertionError("Fake SOCKS5 server failed", it) }
        } finally {
            TProxyService.TProxyStopService()
            proxy.close()
            serverThread.join(1_000)
            NativePacketSocketPair.nativeClose(fds[0])
            NativePacketSocketPair.nativeClose(fds[1])
            config.delete()
        }
    }

    @Test
    fun ipv4UdpDatagramUsesSocks5UdpAssociateAndRelay() {
        val pair = NativePacketSocketPair.nativeCreate()
        assertNotNull(pair)
        val fds = pair!!
        val proxy = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val relay = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        relay.soTimeout = 7_000
        val config = config(proxy.localPort)
        val relayed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val serverThread = Thread {
            try {
                proxy.accept().use { socket ->
                    socksHandshake(socket, 3)
                    val address = InetAddress.getByName("127.0.0.1").address
                    val port = relay.localPort
                    socket.getOutputStream().write(
                        byteArrayOf(5, 0, 0, 1) + address +
                            byteArrayOf((port shr 8).toByte(), port.toByte())
                    )
                    val buffer = ByteArray(2048)
                    val packet = DatagramPacket(buffer, buffer.size)
                    relay.receive(packet)
                    val bytes = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                    assertTrue("SOCKS5 UDP header missing", bytes.size > 10)
                    assertEquals(0, bytes[0].toInt())
                    assertEquals(0, bytes[1].toInt())
                    assertEquals(0, bytes[2].toInt())
                    assertEquals(1, bytes[3].toInt())
                    assertTrue("UDP payload missing", bytes.takeLast(7).toByteArray()
                        .contentEquals("hev-udp".toByteArray()))
                    // Echo the complete SOCKS5 UDP datagram back to the client.
                    relay.send(DatagramPacket(bytes, bytes.size, packet.address, packet.port))
                    relayed.countDown()
                    try { while (socket.getInputStream().read() >= 0) Unit } catch (_: Exception) {}
                }
            } catch (t: Throwable) {
                failure.set(t)
                relayed.countDown()
            }
        }.apply { isDaemon = true; start() }

        try {
            start(fds[0], config)
            val udp = ipv4UdpDatagram(
                source = byteArrayOf(198.toByte(), 18, 0, 1),
                destination = byteArrayOf(203.toByte(), 0, 113, 9),
                sourcePort = 40_002,
                destinationPort = 53,
                payload = "hev-udp".toByteArray()
            )
            assertEquals(udp.size, NativePacketSocketPair.nativeWrite(fds[1], udp))
            assertTrue("Hev did not relay UDP through SOCKS5", relayed.await(8, TimeUnit.SECONDS))
            failure.get()?.let { throw AssertionError("Fake SOCKS5 UDP relay failed", it) }
            val response = NativePacketSocketPair.nativeRead(fds[1], 5_000)
            assertNotNull("UDP reply did not return through the packet fd", response)
            val returned = response!!
            assertEquals(17, returned[9].toInt() and 0xff)
            assertEquals(28 + "hev-udp".length, returned.size)
            assertArrayEquals(byteArrayOf(203.toByte(), 0, 113, 9), returned.copyOfRange(12, 16))
            assertArrayEquals(byteArrayOf(198.toByte(), 18, 0, 1), returned.copyOfRange(16, 20))
            assertEquals(53, ((returned[20].toInt() and 0xff) shl 8) or
                (returned[21].toInt() and 0xff))
            assertEquals(40_002, ((returned[22].toInt() and 0xff) shl 8) or
                (returned[23].toInt() and 0xff))
            assertArrayEquals("hev-udp".toByteArray(), returned.copyOfRange(28, returned.size))
        } finally {
            TProxyService.TProxyStopService()
            proxy.close()
            relay.close()
            serverThread.join(1_000)
            NativePacketSocketPair.nativeClose(fds[0])
            NativePacketSocketPair.nativeClose(fds[1])
            config.delete()
        }
    }

    private fun ipv4TcpSyn(
        source: ByteArray, destination: ByteArray, sourcePort: Int, destinationPort: Int
    ): ByteArray {
        val packet = ByteArray(40)
        packet[0] = 0x45
        put16(packet, 2, packet.size)
        put16(packet, 4, 0x1234)
        put16(packet, 6, 0x4000)
        packet[8] = 64
        packet[9] = 6
        source.copyInto(packet, 12)
        destination.copyInto(packet, 16)
        put16(packet, 20, sourcePort)
        put16(packet, 22, destinationPort)
        put32(packet, 24, 0x10203040)
        packet[32] = 0x50
        packet[33] = 0x02
        put16(packet, 34, 32_768)
        put16(packet, 36, tcpChecksum(packet))
        put16(packet, 10, checksum(packet, 0, 20))
        return packet
    }

    private fun ipv4TcpAck(
        source: ByteArray, destination: ByteArray, sourcePort: Int, destinationPort: Int,
        sequence: Long, acknowledgment: Long
    ): ByteArray {
        val packet = ByteArray(40)
        packet[0] = 0x45
        put16(packet, 2, packet.size)
        put16(packet, 4, 0x1235)
        put16(packet, 6, 0x4000)
        packet[8] = 64
        packet[9] = 6
        source.copyInto(packet, 12)
        destination.copyInto(packet, 16)
        put16(packet, 20, sourcePort)
        put16(packet, 22, destinationPort)
        put32(packet, 24, sequence)
        put32(packet, 28, acknowledgment)
        packet[32] = 0x50
        packet[33] = 0x10
        put16(packet, 34, 32_768)
        put16(packet, 36, tcpChecksum(packet))
        put16(packet, 10, checksum(packet, 0, 20))
        return packet
    }

    private fun read32(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xff) shl 24) or
            ((bytes[offset + 1].toLong() and 0xff) shl 16) or
            ((bytes[offset + 2].toLong() and 0xff) shl 8) or
            (bytes[offset + 3].toLong() and 0xff)

    private fun ipv4UdpDatagram(
        source: ByteArray, destination: ByteArray, sourcePort: Int,
        destinationPort: Int, payload: ByteArray
    ): ByteArray {
        val packet = ByteArray(28 + payload.size)
        packet[0] = 0x45
        put16(packet, 2, packet.size)
        put16(packet, 4, 0x2345)
        put16(packet, 6, 0x4000)
        packet[8] = 64
        packet[9] = 17
        source.copyInto(packet, 12)
        destination.copyInto(packet, 16)
        put16(packet, 20, sourcePort)
        put16(packet, 22, destinationPort)
        put16(packet, 24, 8 + payload.size)
        payload.copyInto(packet, 28)
        put16(packet, 10, checksum(packet, 0, 20))
        return packet
    }

    private fun put16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value shr 8).toByte()
        bytes[offset + 1] = value.toByte()
    }

    private fun put32(bytes: ByteArray, offset: Int, value: Long) {
        bytes[offset] = (value shr 24).toByte()
        bytes[offset + 1] = (value shr 16).toByte()
        bytes[offset + 2] = (value shr 8).toByte()
        bytes[offset + 3] = value.toByte()
    }

    private fun tcpChecksum(packet: ByteArray): Int {
        val pseudo = ByteArray(12 + 20)
        packet.copyInto(pseudo, 0, 12, 20)
        pseudo[9] = 6
        put16(pseudo, 10, 20)
        packet.copyInto(pseudo, 12, 20, 40)
        return checksum(pseudo, 0, pseudo.size)
    }

    private fun checksum(bytes: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L
        var index = offset
        while (index < offset + length) {
            val high = bytes[index].toInt() and 0xff
            val low = if (index + 1 < offset + length)
                bytes[index + 1].toInt() and 0xff else 0
            sum += (high shl 8) or low
            index += 2
        }
        while ((sum shr 16) != 0L) sum = (sum and 0xffff) + (sum shr 16)
        return sum.inv().toInt() and 0xffff
    }
}
