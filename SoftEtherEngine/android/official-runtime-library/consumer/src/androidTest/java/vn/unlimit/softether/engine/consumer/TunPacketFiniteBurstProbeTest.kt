package vn.unlimit.softether.engine.consumer

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.VpnService
import android.os.IBinder
import android.os.SystemClock
import android.system.Os
import android.util.Log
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
 * Conservative finite-burst probe for the isolated Android TUN fixture.
 *
 * The UDP receiver is bound before TUN establishment but deliberately does
 * not call receive() until all 16 one-write packet injections have completed.
 * This characterizes bounded queueing/order only; it is not a stress test and
 * does not invoke JNI or production packet-pump code.
 */
@RunWith(AndroidJUnit4::class)
class TunPacketFiniteBurstProbeTest {
    @Test(timeout = 30_000)
    fun pausedReceiverGetsAllSixteenPacketsInOrderAfterFiniteBurst() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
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
            receiver.receiveBufferSize = REQUESTED_RECEIVE_BUFFER_BYTES
            val effectiveReceiveBuffer = receiver.receiveBufferSize
            Log.i(TAG, "BURST_RECEIVER_BOUND port=${receiver.localPort} requestedRcvBuf=$REQUESTED_RECEIVE_BUFFER_BYTES effectiveRcvBuf=$effectiveReceiveBuffer")
            assertTrue("Platform returned invalid UDP receive-buffer size: $effectiveReceiveBuffer", effectiveReceiveBuffer > 0)

            assertTrue("TUN probe Service did not bind", connected.await(10, TimeUnit.SECONDS))
            val boundOwner = service
                ?: throw AssertionError("TUN probe Service binder returned no Service")
            owner = boundOwner
            boundOwner.establishProbeTun()
            val fd = boundOwner.borrowedFileDescriptor()
            assertTrue("Borrowed TUN descriptor is invalid", fd.valid())

            val source = InetAddress.getByName("10.203.0.2")
            val destination = InetAddress.getByName("10.203.0.1")
            val expectedPayloads = Array(PACKET_COUNT) { index ->
                buildPayload(index + 1, PAYLOAD_SIZE)
            }

            // Receiver remains paused: no receive() call occurs in this loop.
            expectedPayloads.forEachIndexed { index, payload ->
                val sequence = index + 1
                val packet = buildIpv4UdpPacket(
                    source = source,
                    destination = destination,
                    sourcePort = SOURCE_PORT,
                    destinationPort = receiver.localPort,
                    identification = IPV4_ID_BASE + sequence,
                    payload = payload
                )
                val startedAt = SystemClock.elapsedRealtimeNanos()
                val written = try {
                    // Exactly one write call for each complete IP packet.
                    Os.write(fd, packet, 0, packet.size)
                } catch (failure: Throwable) {
                    Log.e(TAG, "BURST_TUN_WRITE_FAILED seq=$sequence requested=${packet.size} elapsedRealtimeNanos=${SystemClock.elapsedRealtimeNanos()}", failure)
                    throw failure
                }
                val completedAt = SystemClock.elapsedRealtimeNanos()
                Log.i(TAG, "BURST_TUN_WRITE seq=$sequence requested=${packet.size} returned=$written startNanos=$startedAt endNanos=$completedAt")
                assertEquals(
                    "Packet $sequence was not written in full (requested=${packet.size}, returned=$written)",
                    packet.size,
                    written
                )
            }

            Log.i(TAG, "BURST_RECEIVER_RESUME count=$PACKET_COUNT elapsedRealtimeNanos=${SystemClock.elapsedRealtimeNanos()}")
            expectedPayloads.forEachIndexed { index, expectedPayload ->
                val sequence = index + 1
                val received = DatagramPacket(ByteArray(MAX_RECEIVE_BYTES), MAX_RECEIVE_BYTES)
                receiver.receive(received)
                val actualPayload = received.data.copyOfRange(received.offset, received.offset + received.length)
                Log.i(TAG, "BURST_UDP_RECEIVE seq=$sequence source=${received.address.hostAddress}:${received.port} payloadLength=${received.length} elapsedRealtimeNanos=${SystemClock.elapsedRealtimeNanos()}")
                assertEquals("Packet $sequence: unexpected UDP source address", source.hostAddress, received.address.hostAddress)
                assertEquals("Packet $sequence: unexpected UDP source port", SOURCE_PORT, received.port)
                assertEquals("Packet $sequence: unexpected payload length", expectedPayload.size, received.length)
                assertArrayEquals("Packet $sequence: payload mismatch or out-of-order delivery", expectedPayload, actualPayload)
            }

            receiver.soTimeout = DUPLICATE_WINDOW_MS
            val extra = DatagramPacket(ByteArray(MAX_RECEIVE_BYTES), MAX_RECEIVE_BYTES)
            try {
                receiver.receive(extra)
                throw AssertionError("Unexpected extra UDP datagram after $PACKET_COUNT burst packets")
            } catch (_: SocketTimeoutException) {
                Log.i(TAG, "BURST_DUPLICATE_WINDOW_CLEAR durationMs=$DUPLICATE_WINDOW_MS")
            }
        } finally {
            owner?.closeProbeTun()
            receiver.close()
            context.unbindService(connection)
        }
    }

    private fun buildPayload(sequence: Int, size: Int): ByteArray {
        require(size >= 4)
        val payload = ByteArray(size)
        payload[0] = 'B'.code.toByte()
        payload[1] = 'R'.code.toByte()
        payload[2] = ((sequence ushr 8) and 0xff).toByte()
        payload[3] = (sequence and 0xff).toByte()
        for (index in 4 until size) {
            payload[index] = ((sequence * 37 + index * 3) and 0xff).toByte()
        }
        return payload
    }

    private fun buildIpv4UdpPacket(
        source: InetAddress,
        destination: InetAddress,
        sourcePort: Int,
        destinationPort: Int,
        identification: Int,
        payload: ByteArray
    ): ByteArray {
        require(source.address.size == 4 && destination.address.size == 4)
        require(sourcePort in 1..65535 && destinationPort in 1..65535)

        val ipHeaderLength = 20
        val udpHeaderLength = 8
        val udpLength = udpHeaderLength + payload.size
        val totalLength = ipHeaderLength + udpLength
        require(totalLength <= PROBE_MTU)

        val packet = ByteArray(totalLength)
        packet[0] = 0x45
        packet[1] = 0
        putU16(packet, 2, totalLength)
        putU16(packet, 4, identification)
        putU16(packet, 6, 0x4000)
        packet[8] = 64
        packet[9] = 17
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
        const val TAG = "VpnMTunBurstProbe"
        const val PROBE_MTU = 1400
        const val PACKET_COUNT = 16
        const val PAYLOAD_SIZE = 128
        const val MAX_RECEIVE_BYTES = 2048
        const val REQUESTED_RECEIVE_BUFFER_BYTES = 256 * 1024
        const val SOURCE_PORT = 42003
        const val IPV4_ID_BASE = 0x4200
        const val RECEIVE_TIMEOUT_MS = 3_000
        const val DUPLICATE_WINDOW_MS = 300
    }
}
