package vn.unlimit.softether.engine.consumer

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.VpnService
import android.os.IBinder
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructMsghdr
import android.util.Log
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Isolated API-31+ implementation. Keep references to StructMsghdr and
 * StructCmsghdr out of the test entrypoint so API24/29 can discover tests.
 */
object TunUdpRxqOverflowApi31 {
    private const val TAG = "VpnMTunRxqOvflProbe"
    private const val SOL_SOCKET = 1
    private const val SO_RXQ_OVFL = 40
    private const val PAYLOAD_SIZE = 128
    private const val PACKET_COUNT = 256
    private const val PROBE_MTU = 1400
    private const val SOURCE_PORT = 42005
    private const val IPV4_ID_BASE = 0x5100
    private const val SMALL_RCVBUF = 4096
    private const val LARGE_RCVBUF = 262144
    // Quiet-window duration after the concurrent producer has completed.
    private const val RECEIVE_TIMEOUT_MS = 150
    private const val CONCURRENT_TIMEOUT_MS = 12000

    @JvmStatic
    fun run(context: Context): String {
        check(VpnService.prepare(context) == null) {
            "VPN consent is not granted; run TunDescriptorProbeTest consent flow first"
        }
        val connected = CountDownLatch(1)
        var service: TunDescriptorProbeService? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                service = (binder as TunDescriptorProbeService.LocalBinder).service
                connected.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName) { service = null }
        }
        check(context.bindService(Intent(context, TunDescriptorProbeService::class.java), connection, Context.BIND_AUTO_CREATE)) {
            "Could not bind isolated TUN probe Service"
        }

        var owner: TunDescriptorProbeService? = null
        try {
            check(connected.await(10, TimeUnit.SECONDS)) { "TUN probe Service bind timeout" }
            val boundOwner = service ?: error("TUN probe Service binder returned null")
            owner = boundOwner
            boundOwner.establishProbeTun()
            val tunFd = boundOwner.borrowedFileDescriptor()
            check(tunFd.valid()) { "Borrowed TUN FD invalid" }
            val source = InetAddress.getByName("10.203.0.2")
            val destination = InetAddress.getByName("10.203.0.1")
            val summaries = listOf(
                runPausedTier(tunFd, source, destination, "paused-small", SMALL_RCVBUF, 1),
                runPausedTier(tunFd, source, destination, "paused-large", LARGE_RCVBUF, 2),
                runConcurrentTier(tunFd, source, destination, "concurrent-small", SMALL_RCVBUF, 3)
            )
            return summaries.joinToString(" || ")
        } finally {
            owner?.closeProbeTun()
            context.unbindService(connection)
        }
    }

    private data class Metrics(
        val label: String,
        val requestedBuffer: Int,
        val effectiveBuffer: String,
        val optionStatus: String,
        val received: MutableSet<Int> = linkedSetOf(),
        val arrival: MutableList<Int> = mutableListOf(),
        var malformed: Int = 0,
        var duplicates: Int = 0,
        var overflowCounter: Long? = null,
        var cmsgCount: Int = 0,
        var sentinelSeen: Boolean = false,
        var fullDataWrites: Int = 0,
        var sentinelWrites: Int = 0,
        @Volatile var receiverStopReason: String = "NOT_STARTED"
    ) {
        val malformedSamples: MutableList<String> = mutableListOf()

        fun summary(): String {
            val missing = (1..PACKET_COUNT).filterNot { it in received }
            val receiverExitedCleanly = sentinelSeen ||
                receiverStopReason == "IDLE_AFTER_SENTINEL_WRITE" ||
                receiverStopReason == "IDLE_AFTER_PRODUCER_DONE"
            // SO_RXQ_OVFL counts every datagram dropped from this socket,
            // including the sentinel if it was dropped. Account for that
            // separately from the 256 numbered data datagrams.
            val expectedSocketDrops = missing.size.toLong() + if (sentinelSeen) 0L else 1L
            val lossAccountingValid = when {
                expectedSocketDrops == 0L -> overflowCounter == null || overflowCounter == 0L
                optionStatus != "ENABLED" -> false
                else -> overflowCounter == expectedSocketDrops
            }
            val valid = malformed == 0 && duplicates == 0 &&
                fullDataWrites == PACKET_COUNT && sentinelWrites == 1 &&
                receiverExitedCleanly && lossAccountingValid
            val lossAccounting = when {
                !lossAccountingValid -> "UNATTRIBUTED_OR_INCONSISTENT"
                missing.isEmpty() -> "NO_LOSS"
                else -> "SO_RXQ_OVFL_CONFIRMED"
            }
            return "mode=$label valid=$valid lossAccounting=$lossAccounting expected=$PACKET_COUNT fullDataWrites=$fullDataWrites sentinelWrites=$sentinelWrites received=${received.size} missing=${missing.size} missingSeq=$missing duplicates=$duplicates malformed=$malformed malformedSamples=$malformedSamples requestedRcvBuf=$requestedBuffer effectiveRcvBuf=$effectiveBuffer rxqOption=$optionStatus rxqCounter=${overflowCounter ?: "NOT_OBSERVED"} cmsgCount=$cmsgCount sentinel=$sentinelSeen receiverStopReason=$receiverStopReason arrival=$arrival"
        }
    }

    private fun openReceiver(requestedBuffer: Int): Pair<java.io.FileDescriptor, Metrics> {
        val fd = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_DGRAM, OsConstants.IPPROTO_UDP)
        try {
            Os.setsockoptInt(fd, SOL_SOCKET, OsConstants.SO_RCVBUF, requestedBuffer)
            val effective = "NOT_READABLE_PUBLIC_API"
            // Keep recvmsg non-blocking so the concurrent receiver can always
            // observe producer completion and terminate without closing a
            // descriptor from another thread.
            val currentFlags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
            Os.fcntlInt(fd, OsConstants.F_SETFL, currentFlags or OsConstants.O_NONBLOCK)
            val optionStatus = try {
                Os.setsockoptInt(fd, SOL_SOCKET, SO_RXQ_OVFL, 1)
                "ENABLED"
            } catch (failure: ErrnoException) {
                "UNSUPPORTED_ERRNO_${failure.errno}"
            }
            Os.bind(fd, InetAddress.getByName("0.0.0.0"), 0)
            return fd to Metrics("pending", requestedBuffer, effective, optionStatus)
        } catch (failure: Throwable) {
            try { Os.close(fd) } catch (_: Throwable) {}
            throw failure
        }
    }

    private fun runPausedTier(
        tunFd: java.io.FileDescriptor,
        source: InetAddress,
        destination: InetAddress,
        label: String,
        requestedBuffer: Int,
        tier: Int
    ): String {
        val (receiverFd, base) = openReceiver(requestedBuffer)
        val metrics = base.copy(label = label)
        try {
            val port = (Os.getsockname(receiverFd) as InetSocketAddress).port
            Log.i(TAG, "TIER_START mode=$label port=$port requestedRcvBuf=$requestedBuffer effectiveRcvBuf=${metrics.effectiveBuffer} rxqOption=${metrics.optionStatus}")
            writeDataBatch(tunFd, source, destination, port, tier, metrics)
            drainUntilIdle(receiverFd, metrics, tier)
            writeSentinel(tunFd, source, destination, port, tier, metrics)
            receiveUntilSentinelOrIdle(receiverFd, metrics, tier, 1500)
            val result = metrics.summary()
            Log.i(TAG, "TIER_SUMMARY $result")
            return result
        } finally {
            Os.close(receiverFd)
        }
    }

    private fun runConcurrentTier(
        tunFd: java.io.FileDescriptor,
        source: InetAddress,
        destination: InetAddress,
        label: String,
        requestedBuffer: Int,
        tier: Int
    ): String {
        val (receiverFd, base) = openReceiver(requestedBuffer)
        val metrics = base.copy(label = label)
        val ready = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val port = (Os.getsockname(receiverFd) as InetSocketAddress).port
        val producerDone = CountDownLatch(1)
        val worker = Thread({
            try {
                ready.countDown()
                val deadline = SystemClock.elapsedRealtime() + CONCURRENT_TIMEOUT_MS
                var producerIdleSince: Long? = null
                while (!metrics.sentinelSeen && SystemClock.elapsedRealtime() < deadline) {
                    val receivedDatagram = receiveOne(receiverFd, metrics, tier)
                    if (receivedDatagram) {
                        producerIdleSince = null
                    } else if (producerDone.count == 0L) {
                        // Start the quiet window only after producer completion.
                        // Any late-arriving packet resets it. Non-blocking recvmsg
                        // ensures this loop can observe completion deterministically.
                        val now = SystemClock.elapsedRealtime()
                        if (producerIdleSince == null) producerIdleSince = now
                        if (now - producerIdleSince >= RECEIVE_TIMEOUT_MS) {
                            metrics.receiverStopReason = "IDLE_AFTER_PRODUCER_DONE"
                            break
                        }
                    }
                    if (!receivedDatagram) SystemClock.sleep(1)
                }
                if (metrics.sentinelSeen) metrics.receiverStopReason = "SENTINEL"
                if (metrics.receiverStopReason == "NOT_STARTED") metrics.receiverStopReason = "DEADLINE"
            } catch (problem: Throwable) {
                metrics.receiverStopReason = "WORKER_EXCEPTION"
                failure.set(problem)
            }
        }, "tun-rxq-overflow-receiver")
        try {
            Log.i(TAG, "TIER_START mode=$label port=$port requestedRcvBuf=$requestedBuffer effectiveRcvBuf=${metrics.effectiveBuffer} rxqOption=${metrics.optionStatus}")
            worker.start()
            check(ready.await(3, TimeUnit.SECONDS)) { "Concurrent receiver did not start" }
            try {
                writeDataBatch(tunFd, source, destination, port, tier, metrics)
                writeSentinel(tunFd, source, destination, port, tier, metrics)
            } finally {
                producerDone.countDown()
            }
            // The receiver is non-blocking and has an internal deadline;
            // keep join strictly outside that deadline.
            worker.join(CONCURRENT_TIMEOUT_MS.toLong() + 3000L)
            if (worker.isAlive) {
                worker.interrupt()
                worker.join(1000)
            }
            check(!worker.isAlive) { "Concurrent receiver remained alive; metrics=${metrics.summary()}" }
            failure.get()?.let { throw AssertionError("Concurrent receiver failed; metrics=${metrics.summary()}", it) }
            val result = metrics.summary()
            Log.i(TAG, "TIER_SUMMARY $result")
            return result
        } finally {
            producerDone.countDown()
            if (worker.isAlive) {
                worker.interrupt()
                worker.join(1000)
            }
            check(!worker.isAlive) { "Refusing to close receiver FD while worker remains alive; metrics=${metrics.summary()}" }
            Os.close(receiverFd)
        }
    }

    private fun writeDataBatch(
        tunFd: java.io.FileDescriptor,
        source: InetAddress,
        destination: InetAddress,
        port: Int,
        tier: Int,
        metrics: Metrics
    ) {
        for (sequence in 1..PACKET_COUNT) {
            val packet = buildIpv4UdpPacket(source, destination, SOURCE_PORT, port, IPV4_ID_BASE + (tier - 1) * PACKET_COUNT + sequence, payload(tier, sequence))
            val written = Os.write(tunFd, packet, 0, packet.size)
            check(written == packet.size) {
                "TUN write incomplete modeTier=$tier seq=$sequence requested=${packet.size} returned=$written; no retry/split performed"
            }
            metrics.fullDataWrites++
        }
    }

    private fun writeSentinel(
        tunFd: java.io.FileDescriptor,
        source: InetAddress,
        destination: InetAddress,
        port: Int,
        tier: Int,
        metrics: Metrics
    ) {
        val packet = buildIpv4UdpPacket(source, destination, SOURCE_PORT, port, IPV4_ID_BASE + (tier - 1) * PACKET_COUNT + 300, payload(tier, -1))
        val written = Os.write(tunFd, packet, 0, packet.size)
        check(written == packet.size) { "Sentinel TUN write incomplete: $written/${packet.size}" }
        metrics.sentinelWrites++
    }

    private fun drainUntilIdle(fd: java.io.FileDescriptor, metrics: Metrics, tier: Int) {
        while (true) {
            if (!receiveOne(fd, metrics, tier)) return
        }
    }

    private fun receiveUntilSentinelOrIdle(fd: java.io.FileDescriptor, metrics: Metrics, tier: Int, maxMs: Long) {
        val deadline = SystemClock.elapsedRealtime() + maxMs
        var idleSince: Long? = null
        while (!metrics.sentinelSeen && SystemClock.elapsedRealtime() < deadline) {
            if (receiveOne(fd, metrics, tier)) {
                idleSince = null
            } else {
                val now = SystemClock.elapsedRealtime()
                if (idleSince == null) idleSince = now
                if (now - idleSince >= RECEIVE_TIMEOUT_MS) {
                    metrics.receiverStopReason = "IDLE_AFTER_SENTINEL_WRITE"
                    return
                }
                SystemClock.sleep(1)
            }
        }
        if (metrics.sentinelSeen) metrics.receiverStopReason = "SENTINEL"
        else if (metrics.receiverStopReason == "NOT_STARTED") metrics.receiverStopReason = "SENTINEL_DEADLINE"
    }

    /** Returns false only for the bounded SO_RCVTIMEO idle timeout. */
    private fun receiveOne(fd: java.io.FileDescriptor, metrics: Metrics, tier: Int): Boolean {
        val buffer = ByteBuffer.allocate(2048)
        val header = StructMsghdr(null, arrayOf(buffer), null, 0)
        val count = try {
            Os.recvmsg(fd, header, 0)
        } catch (failure: ErrnoException) {
            if (failure.errno == OsConstants.EAGAIN) return false
            throw failure
        }
        // Android libcore's recvmsg writes directly into the ByteBuffer's
        // backing storage but does not advance its Java position. Calling
        // flip() here would therefore set limit=0 and make every datagram
        // appear empty/malformed. The syscall return value is the payload
        // length; this buffer is heap-allocated, so copy exactly that prefix.
        check(count in 0..buffer.capacity()) {
            "recvmsg returned invalid datagram length=$count capacity=${buffer.capacity()}"
        }
        val bytes = buffer.array().copyOf(count)
        val controls = header.msg_control
        if (controls != null) {
            for (control in controls) {
                if (control.cmsg_level == SOL_SOCKET && control.cmsg_type == SO_RXQ_OVFL && control.cmsg_data.size >= 4) {
                    val value = ByteBuffer.wrap(control.cmsg_data).order(ByteOrder.nativeOrder()).int
                    metrics.overflowCounter = Integer.toUnsignedLong(value)
                    metrics.cmsgCount++
                }
            }
        }
        if (bytes.size != PAYLOAD_SIZE || bytes[0] != 'R'.code.toByte() ||
            bytes[1] != 'X'.code.toByte() || (bytes[2].toInt() and 0xff) != tier) {
            metrics.malformed++
            if (metrics.malformedSamples.size < 8) {
                val prefix = bytes.take(16).joinToString("") { "%02x".format(it.toInt() and 0xff) }
                metrics.malformedSamples += "len=${bytes.size},count=$count,src=${header.msg_name},flags=0x${header.msg_flags.toString(16)},prefix=$prefix"
            }
            return true
        }
        val sequence = readInt(bytes, 4)
        if (sequence == -1) {
            metrics.sentinelSeen = true
            return true
        }
        if (sequence !in 1..PACKET_COUNT || !bytes.contentEquals(payload(tier, sequence))) {
            metrics.malformed++
            return true
        }
        if (!metrics.received.add(sequence)) metrics.duplicates++ else metrics.arrival += sequence
        return true
    }

    private fun payload(tier: Int, sequence: Int): ByteArray {
        val result = ByteArray(PAYLOAD_SIZE)
        result[0] = 'R'.code.toByte()
        result[1] = 'X'.code.toByte()
        result[2] = tier.toByte()
        putInt(result, 4, sequence)
        for (index in 8 until result.size) result[index] = ((tier * 41 + sequence * 13 + index * 5) and 0xff).toByte()
        return result
    }

    private fun readInt(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 24) or
            ((bytes[offset + 1].toInt() and 0xff) shl 16) or
            ((bytes[offset + 2].toInt() and 0xff) shl 8) or
            (bytes[offset + 3].toInt() and 0xff)

    private fun putInt(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value ushr 24).toByte()
        bytes[offset + 1] = (value ushr 16).toByte()
        bytes[offset + 2] = (value ushr 8).toByte()
        bytes[offset + 3] = value.toByte()
    }

    private fun buildIpv4UdpPacket(
        source: InetAddress,
        destination: InetAddress,
        sourcePort: Int,
        destinationPort: Int,
        identification: Int,
        payload: ByteArray
    ): ByteArray {
        val ipLength = 20
        val udpLength = 8 + payload.size
        val total = ipLength + udpLength
        require(total <= PROBE_MTU)
        val packet = ByteArray(total)
        packet[0] = 0x45
        putU16(packet, 2, total)
        putU16(packet, 4, identification)
        putU16(packet, 6, 0x4000)
        packet[8] = 64
        packet[9] = 17
        System.arraycopy(source.address, 0, packet, 12, 4)
        System.arraycopy(destination.address, 0, packet, 16, 4)
        putU16(packet, 10, checksum(packet, 0, ipLength))
        putU16(packet, ipLength, sourcePort)
        putU16(packet, ipLength + 2, destinationPort)
        putU16(packet, ipLength + 4, udpLength)
        System.arraycopy(payload, 0, packet, ipLength + 8, payload.size)
        return packet
    }

    private fun putU16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = ((value ushr 8) and 0xff).toByte()
        bytes[offset + 1] = (value and 0xff).toByte()
    }

    private fun checksum(bytes: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L
        var index = offset
        while (index < offset + length) {
            val low = if (index + 1 < offset + length) bytes[index + 1].toInt() and 0xff else 0
            sum += ((bytes[index].toInt() and 0xff) shl 8) or low
            index += 2
        }
        while ((sum ushr 16) != 0L) sum = (sum and 0xffffL) + (sum ushr 16)
        return sum.inv().toInt() and 0xffff
    }
}
