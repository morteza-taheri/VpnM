package vn.unlimit.softether.engine.consumer

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.VpnService
import android.os.IBinder
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Kotlin-only Gate B2 prototype.
 *
 * Writes exactly one complete IPv4/UDP packet to the real VpnService TUN FD
 * using one Os.write() call, then verifies local UDP delivery. No JNI and no
 * production packet-pump code is involved.
 */
@RunWith(AndroidJUnit4::class)
class TunPacketDeliveryProbeTest {
    @Test(timeout = 20_000)
    fun oneTunWriteDeliversExactlyOneLocalUdpDatagram() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertTrue(
            "VPN consent is not granted; run TunDescriptorProbeTest consent flow first",
            VpnService.prepare(context) == null
        )

        val connected = CountDownLatch(1)
        var service: TunDescriptorProbeService? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                service = (binder as TunDescriptorProbeService.LocalBinder).service
                connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                service = null
            }
        }

        assertTrue(
            "Could not bind isolated TUN probe Service",
            context.bindService(
                Intent(context, TunDescriptorProbeService::class.java),
                connection,
                Context.BIND_AUTO_CREATE
            )
        )

        val receiver = DatagramSocket(null)
        var owner: TunDescriptorProbeService? = null
        try {
            receiver.reuseAddress = false
            receiver.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), 0))
            receiver.soTimeout = RECEIVE_TIMEOUT_MS

            assertTrue("TUN probe Service did not bind", connected.await(10, TimeUnit.SECONDS))
            val boundOwner = service ?: throw AssertionError("TUN probe Service binder returned no Service")
            owner = boundOwner
            boundOwner.establishProbeTun()
            val fd = boundOwner.borrowedFileDescriptor()
            assertTrue("Borrowed TUN descriptor is invalid", fd.valid())

            val expectedPayload = "VpnM-TUN-PROBE-0001".toByteArray(Charsets.US_ASCII)
            val packet = buildIpv4UdpPacket(
                source = InetAddress.getByName("10.203.0.2"),
                destination = InetAddress.getByName("10.203.0.1"),
                sourcePort = 42001,
                destinationPort = receiver.localPort,
                payload = expectedPayload
            )

            // Deliberately exactly one write syscall wrapper invocation; no retry or suffix write.
            val written = Os.write(fd, packet, 0, packet.size)
            assertEquals(
                "TUN write was not a full-packet write (requested=${packet.size}, returned=$written)",
                packet.size,
                written
            )

            val receiveBuffer = ByteArray(2048)
            val received = DatagramPacket(receiveBuffer, receiveBuffer.size)
            receiver.receive(received)
            assertEquals("Unexpected UDP source address", "10.203.0.2", received.address.hostAddress)
            assertEquals("Unexpected UDP source port", 42001, received.port)
            assertEquals("Unexpected UDP payload length", expectedPayload.size, received.length)
            assertArrayEquals(
                "UDP receiver did not receive the exact injected payload",
                expectedPayload,
                received.data.copyOfRange(received.offset, received.offset + received.length)
            )

            // A bounded quiet window catches an immediate duplicate for this single write.
            receiver.soTimeout = DUPLICATE_WINDOW_MS
            val duplicate = DatagramPacket(ByteArray(2048), 2048)
            try {
                receiver.receive(duplicate)
                throw AssertionError("A second UDP datagram arrived after one TUN packet write")
            } catch (_: SocketTimeoutException) {
                // Expected: no duplicate datagram in the bounded observation window.
            }
        } finally {
            owner?.closeProbeTun()
            receiver.close()
            context.unbindService(connection)
        }
    }

    private fun buildIpv4UdpPacket(
        source: InetAddress,
        destination: InetAddress,
        sourcePort: Int,
        destinationPort: Int,
        payload: ByteArray
    ): ByteArray {
        require(source.address.size == 4 && destination.address.size == 4)
        require(sourcePort in 1..65535 && destinationPort in 1..65535)

        val ipHeaderLength = 20
        val udpHeaderLength = 8
        val udpLength = udpHeaderLength + payload.size
        val totalLength = ipHeaderLength + udpLength
        require(totalLength <= 1400)

        val packet = ByteArray(totalLength)
        packet[0] = 0x45 // IPv4, IHL=5
        packet[1] = 0
        putU16(packet, 2, totalLength)
        putU16(packet, 4, 0x2031)
        putU16(packet, 6, 0x4000) // Don't fragment
        packet[8] = 64
        packet[9] = 17 // UDP
        putU16(packet, 10, 0)
        System.arraycopy(source.address, 0, packet, 12, 4)
        System.arraycopy(destination.address, 0, packet, 16, 4)
        putU16(packet, 10, internetChecksum(packet, 0, ipHeaderLength))

        val udpOffset = ipHeaderLength
        putU16(packet, udpOffset, sourcePort)
        putU16(packet, udpOffset + 2, destinationPort)
        putU16(packet, udpOffset + 4, udpLength)
        putU16(packet, udpOffset + 6, 0) // Legal zero UDP checksum for IPv4.
        System.arraycopy(payload, 0, packet, udpOffset + udpHeaderLength, payload.size)
        return packet
    }

    private fun putU16(target: ByteArray, offset: Int, value: Int) {
        target[offset] = ((value ushr 8) and 0xff).toByte()
        target[offset + 1] = (value and 0xff).toByte()
    }

    private fun internetChecksum(bytes: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L
        var index = offset
        val end = offset + length
        while (index < end) {
            val high = bytes[index].toInt() and 0xff
            val low = if (index + 1 < end) bytes[index + 1].toInt() and 0xff else 0
            sum += (high shl 8) or low
            index += 2
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xffffL) + (sum ushr 16)
        }
        return sum.inv().toInt() and 0xffff
    }

    private companion object {
        const val RECEIVE_TIMEOUT_MS = 3_000
        const val DUPLICATE_WINDOW_MS = 300
    }
}
