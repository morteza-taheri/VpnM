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
 * Bounded characterization of the local UDP receiver queue behind a real
 * Android VpnService TUN descriptor.
 *
 * The receiver is deliberately paused during each finite write batch. TUN
 * syscall outcomes and UDP delivery counts are recorded independently:
 * missing UDP datagrams are observations, not failed TUN writes.
 *
 * This is not a production packet-pump, JNI, or high-load network test.
 */
@RunWith(AndroidJUnit4::class)
class TunUdpReceiverPressureProbeTest {
    @Test(timeout = 60_000)
    fun characterizesPausedUdpReceiverAtThreeFiniteBatchSizes() {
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

        var owner: TunDescriptorProbeService? = null
        val receivers = mutableListOf<DatagramSocket>()
        try {
            assertTrue("TUN probe Service did not bind", connected.await(10, TimeUnit.SECONDS))
            val boundOwner = service
                ?: throw AssertionError("TUN probe Service binder returned no Service")
            owner = boundOwner
            boundOwner.establishProbeTun()
            val fd = boundOwner.borrowedFileDescriptor()
            assertTrue("Borrowed TUN descriptor is invalid", fd.valid())

            val source = InetAddress.getByName("10.203.0.2")
            val destination = InetAddress.getByName("10.203.0.1")
            var globalSequence = 0

            BATCH_SIZES.forEachIndexed { tierIndex, packetCount ->
                val receiver = DatagramSocket(null)
                receivers += receiver
                receiver.reuseAddress = false
                receiver.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), 0))
                receiver.receiveBufferSize = REQUESTED_RECEIVE_BUFFER_BYTES
                val effectiveReceiveBuffer = receiver.receiveBufferSize
                assertTrue(
                    "Platform returned invalid UDP receive-buffer size: $effectiveReceiveBuffer",
                    effectiveReceiveBuffer > 0
                )

                Log.i(
                    TAG,
                    "PRESSURE_TIER_START tier=${tierIndex + 1} packets=$packetCount port=${receiver.localPort} requestedRcvBuf=$REQUESTED_RECEIVE_BUFFER_BYTES effectiveRcvBuf=$effectiveReceiveBuffer"
                )

                // No receive() call is made until every packet in this tier has
                // completed exactly one full-length TUN write.
                repeat(packetCount) {
                    globalSequence++
                    val sequence = globalSequence
                    val payload = buildPayload(tierIndex + 1, sequence)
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
                        Os.write(fd, packet, 0, packet.size)
                    } catch (failure: Throwable) {
                        Log.e(
                            TAG,
                            "PRESSURE_TUN_WRITE_FAILED tier=${tierIndex + 1} seq=$sequence requested=${packet.size} elapsedRealtimeNanos=${SystemClock.elapsedRealtimeNanos()}",
                            failure
                        )
                        throw failure
                    }
                    val completedAt = SystemClock.elapsedRealtimeNanos()
                    Log.i(
                        TAG,
                        "PRESSURE_TUN_WRITE tier=${tierIndex + 1} seq=$sequence requested=${packet.size} returned=$written startNanos=$startedAt endNanos=$completedAt"
                    )
                    assertEquals(
                        "TUN packet write was not full; stop rather than retry/split (tier=${tierIndex + 1}, seq=$sequence)",
                        packet.size,
                        written
                    )
                }

                Log.i(
                    TAG,
                    "PRESSURE_RECEIVER_RESUME tier=${tierIndex + 1} expected=$packetCount elapsedRealtimeNanos=${SystemClock.elapsedRealtimeNanos()}"
                )
                receiver.soTimeout = IDLE_WINDOW_MS
                val receivedSequences = HashSet<Int>()
                val arrivalOrder = mutableListOf<Int>()
                var malformed = 0
                var duplicates = 0
                var unexpected = 0
                var outOfOrder = 0
                var previousSequence = 0
                val drainDeadline = SystemClock.elapsedRealtime() + MAX_DRAIN_MS

                while (SystemClock.elapsedRealtime() < drainDeadline) {
                    val remaining = (drainDeadline - SystemClock.elapsedRealtime()).toInt()
                    receiver.soTimeout = minOf(IDLE_WINDOW_MS, remaining.coerceAtLeast(1))
                    val datagram = DatagramPacket(ByteArray(MAX_RECEIVE_BYTES), MAX_RECEIVE_BYTES)
                    try {
                        receiver.receive(datagram)
                    } catch (_: SocketTimeoutException) {
                        // An idle window ends this tier's bounded drain.
                        break
                    }

                    val bytes = datagram.data.copyOfRange(
                        datagram.offset,
                        datagram.offset + datagram.length
                    )
                    if (datagram.address.hostAddress != source.hostAddress ||
                        datagram.port != SOURCE_PORT ||
                        bytes.size != PAYLOAD_SIZE ||
                        !hasPayloadHeader(bytes, tierIndex + 1)
                    ) {
                        malformed++
                        Log.w(
                            TAG,
                            "PRESSURE_UDP_MALFORMED tier=${tierIndex + 1} source=${datagram.address.hostAddress}:${datagram.port} payloadLength=${bytes.size}"
                        )
                        continue
                    }

                    val sequence = readSequence(bytes)
                    val tierStartSequence = globalSequence - packetCount + 1
                    val tierEndSequence = globalSequence
                    if (sequence !in tierStartSequence..tierEndSequence) {
                        unexpected++
                        Log.w(TAG, "PRESSURE_UDP_UNEXPECTED tier=${tierIndex + 1} seq=$sequence")
                        continue
                    }

                    val expectedPayload = buildPayload(tierIndex + 1, sequence)
                    if (!bytes.contentEquals(expectedPayload)) {
                        malformed++
                        Log.w(TAG, "PRESSURE_UDP_PAYLOAD_MISMATCH tier=${tierIndex + 1} seq=$sequence")
                        continue
                    }

                    if (!receivedSequences.add(sequence)) {
                        duplicates++
                        Log.w(TAG, "PRESSURE_UDP_DUPLICATE tier=${tierIndex + 1} seq=$sequence")
                    } else {
                        if (previousSequence != 0 && sequence < previousSequence) {
                            outOfOrder++
                        }
                        previousSequence = sequence
                        arrivalOrder += sequence
                        Log.i(
                            TAG,
                            "PRESSURE_UDP_RECEIVE tier=${tierIndex + 1} seq=$sequence source=${datagram.address.hostAddress}:${datagram.port} payloadLength=${bytes.size} elapsedRealtimeNanos=${SystemClock.elapsedRealtimeNanos()}"
                        )
                    }
                }

                val tierStartSequence = globalSequence - packetCount + 1
                val tierEndSequence = globalSequence
                val missingSequences = (tierStartSequence..tierEndSequence)
                    .filterNot { it in receivedSequences }
                val missing = missingSequences.size
                Log.i(
                    TAG,
                    "PRESSURE_TIER_SUMMARY tier=${tierIndex + 1} expected=$packetCount fullWrites=$packetCount received=${receivedSequences.size} missing=$missing missingSeq=$missingSequences duplicates=$duplicates outOfOrder=$outOfOrder arrivalOrder=$arrivalOrder malformed=$malformed unexpected=$unexpected requestedRcvBuf=$REQUESTED_RECEIVE_BUFFER_BYTES effectiveRcvBuf=$effectiveReceiveBuffer"
                )

                // Loss is the measurement target. Corruption, duplicates, or
                // cross-tier/unexpected datagrams invalidate the observation.
                assertEquals("Malformed UDP datagrams in tier ${tierIndex + 1}", 0, malformed)
                assertEquals("Duplicate UDP datagrams in tier ${tierIndex + 1}", 0, duplicates)
                assertEquals("Unexpected UDP datagrams in tier ${tierIndex + 1}", 0, unexpected)
                assertTrue(
                    "Received count outside valid bounds in tier ${tierIndex + 1}",
                    receivedSequences.size in 0..packetCount
                )
            }
        } finally {
            // The test has no background writer: all Os.write calls are
            // synchronous and complete before the owner closes the PFD.
            owner?.closeProbeTun()
            receivers.forEach { it.close() }
            context.unbindService(connection)
        }
    }

    private fun buildPayload(tier: Int, sequence: Int): ByteArray {
        val payload = ByteArray(PAYLOAD_SIZE)
        payload[0] = 'P'.code.toByte()
        payload[1] = 'R'.code.toByte()
        payload[2] = 'S'.code.toByte()
        payload[3] = tier.toByte()
        putU32(payload, 4, sequence)
        for (index in 8 until payload.size) {
            payload[index] = ((tier * 53 + sequence * 17 + index * 7) and 0xff).toByte()
        }
        return payload
    }

    private fun hasPayloadHeader(payload: ByteArray, tier: Int): Boolean =
        payload.size == PAYLOAD_SIZE &&
            payload[0] == 'P'.code.toByte() &&
            payload[1] == 'R'.code.toByte() &&
            payload[2] == 'S'.code.toByte() &&
            (payload[3].toInt() and 0xff) == tier

    private fun readSequence(payload: ByteArray): Int =
        ((payload[4].toInt() and 0xff) shl 24) or
            ((payload[5].toInt() and 0xff) shl 16) or
            ((payload[6].toInt() and 0xff) shl 8) or
            (payload[7].toInt() and 0xff)

    private fun putU32(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value ushr 24).toByte()
        target[offset + 1] = (value ushr 16).toByte()
        target[offset + 2] = (value ushr 8).toByte()
        target[offset + 3] = value.toByte()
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
        const val TAG = "VpnMTunPressureProbe"
        const val PROBE_MTU = 1400
        const val PAYLOAD_SIZE = 128
        const val MAX_RECEIVE_BYTES = 2048
        const val REQUESTED_RECEIVE_BUFFER_BYTES = 4096
        const val SOURCE_PORT = 42004
        const val IPV4_ID_BASE = 0x4400
        const val RECEIVE_TIMEOUT_MS = 3_000
        const val IDLE_WINDOW_MS = 250
        const val MAX_DRAIN_MS = 5_000
        val BATCH_SIZES = intArrayOf(16, 64, 256)
    }
}
