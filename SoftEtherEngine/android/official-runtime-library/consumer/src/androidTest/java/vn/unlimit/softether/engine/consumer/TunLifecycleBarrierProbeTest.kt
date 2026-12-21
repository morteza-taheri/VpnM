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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Test-fixture lifecycle contract only. This does not exercise the production
 * SoftEther packet worker or native packet pump.
 */
@RunWith(AndroidJUnit4::class)
class TunLifecycleBarrierProbeTest {
    @Test(timeout = 60_000)
    fun workerMustStopAndJoinBeforeOwnerClosesTunDescriptor() {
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
            override fun onServiceDisconnected(name: ComponentName) { service = null }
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
        val workers = mutableListOf<Thread>()
        try {
            assertTrue("TUN probe Service did not bind", connected.await(WAIT_SECONDS, TimeUnit.SECONDS))
            val boundOwner = service ?: throw AssertionError("Service binder returned no owner")
            owner = boundOwner
            boundOwner.establishProbeTun()
            val fd = boundOwner.borrowedFileDescriptor()
            assertTrue("Borrowed TUN FD is invalid", fd.valid())

            // Phase A: stop while parked before the next operation.
            val stopA = AtomicBoolean(false)
            val readyA = CountDownLatch(1)
            val allowA = CountDownLatch(1)
            val operationsA = java.util.concurrent.atomic.AtomicInteger(0)
            val workerA = Thread({
                readyA.countDown()
                allowA.await()
                if (!stopA.get()) {
                    operationsA.incrementAndGet()
                    Os.fstat(fd)
                }
                Log.i(TAG, "PHASE_A_EXIT ops=${operationsA.get()} stop=${stopA.get()} t=${SystemClock.elapsedRealtimeNanos()}")
            }, "tun-lifecycle-phase-a").apply { isDaemon = true }
            workers += workerA
            boundOwner.registerProbeWorker(workerA)
            workerA.start()
            await(readyA, "phase A worker ready")
            Log.i(TAG, "PHASE_A_READY workerAlive=${workerA.isAlive} t=${SystemClock.elapsedRealtimeNanos()}")
            stopA.set(true)
            Log.i(TAG, "PHASE_A_STOP_SET t=${SystemClock.elapsedRealtimeNanos()}")
            allowA.countDown()
            join(workerA, "phase A worker")
            assertEquals("Phase A worker started an operation after stop", 0, operationsA.get())
            boundOwner.closeProbeTunAfterWorkerStopped(workerA)
            assertFalse("TUN remained open after phase A owner close", boundOwner.isProbeTunOpen())
            assertFalse("Borrowed FD remained valid after phase A close", fd.valid())

            // Re-establish for phase B; the same service remains the sole owner.
            boundOwner.establishProbeTun()
            val phaseBFd = boundOwner.borrowedFileDescriptor()
            val stopB = AtomicBoolean(false)
            val operationCompleted = CountDownLatch(1)
            val allowExit = CountDownLatch(1)
            val operationsB = java.util.concurrent.atomic.AtomicInteger(0)
            val workerFailure = AtomicReference<Throwable?>(null)
            val packet = minimalIpv4UdpPacket()
            val workerB = Thread({
                try {
                    if (!stopB.get()) {
                        val started = SystemClock.elapsedRealtimeNanos()
                        val written = Os.write(phaseBFd, packet, 0, packet.size)
                        assertEquals("Lifecycle probe TUN write was short", packet.size, written)
                        operationsB.incrementAndGet()
                        Log.i(TAG, "PHASE_B_OPERATION_COMPLETE bytes=$written startNanos=$started endNanos=${SystemClock.elapsedRealtimeNanos()}")
                    }
                } catch (failure: Throwable) {
                    workerFailure.set(failure)
                } finally {
                    operationCompleted.countDown()
                }
                allowExit.await()
                Log.i(TAG, "PHASE_B_EXIT stop=${stopB.get()} ops=${operationsB.get()} t=${SystemClock.elapsedRealtimeNanos()}")
            }, "tun-lifecycle-phase-b").apply { isDaemon = true }
            workers += workerB
            boundOwner.registerProbeWorker(workerB)
            workerB.start()
            Log.i(TAG, "PHASE_B_WORKER_STARTED t=${SystemClock.elapsedRealtimeNanos()}")
            await(operationCompleted, "phase B operation completion")
            workerFailure.get()?.let { throw AssertionError("Phase B TUN operation failed", it) }
            assertEquals("Phase B must perform exactly one operation", 1, operationsB.get())
            assertTrue("Worker should still be alive at the post-operation barrier", workerB.isAlive)
            stopB.set(true)
            Log.i(TAG, "PHASE_B_STOP_SET t=${SystemClock.elapsedRealtimeNanos()}")

            // Exercise the legacy close entry point too: it must enforce the
            // same worker-liveness invariant, not merely the new guarded API.
            var legacyCloseRejected = false
            try {
                boundOwner.closeProbeTun()
            } catch (expected: IllegalStateException) {
                legacyCloseRejected = true
                Log.i(TAG, "PHASE_B_LEGACY_CLOSE_REJECTED workerAlive=${workerB.isAlive} t=${SystemClock.elapsedRealtimeNanos()}")
            }
            assertTrue("Legacy owner close was not rejected while worker was alive", legacyCloseRejected)
            assertTrue("Legacy rejected close mutated owner PFD", boundOwner.isProbeTunOpen())
            assertTrue("Legacy rejected close invalidated borrowed FD", phaseBFd.valid())

            var rejected = false
            try {
                boundOwner.closeProbeTunAfterWorkerStopped(workerB)
            } catch (expected: IllegalStateException) {
                rejected = true
                Log.i(TAG, "PHASE_B_CLOSE_REJECTED workerAlive=${workerB.isAlive} t=${SystemClock.elapsedRealtimeNanos()}")
            }
            assertTrue("Owner close was not rejected while worker was alive", rejected)
            assertTrue("Rejected close mutated owner PFD", boundOwner.isProbeTunOpen())
            assertTrue("Rejected close invalidated borrowed FD", phaseBFd.valid())

            allowExit.countDown()
            join(workerB, "phase B worker")
            workerFailure.get()?.let { throw AssertionError("Phase B worker failed", it) }
            assertFalse("Phase B worker still alive after join", workerB.isAlive)
            boundOwner.closeProbeTunAfterWorkerStopped(workerB)
            assertFalse("Owner PFD remained open after joined worker close", boundOwner.isProbeTunOpen())
            assertFalse("Borrowed FD remained valid after owner close", phaseBFd.valid())
            Log.i(TAG, "LIFECYCLE_PROBE_PASS phaseAOps=${operationsA.get()} phaseBOps=${operationsB.get()}")
        } finally {
            // Release all test barriers before attempting bounded joins. Never
            // close the PFD from cleanup while any borrowed-FD worker is alive.
            workers.forEach { it.interrupt() }
            workers.forEach { worker ->
                try { worker.join(JOIN_TIMEOUT_MS) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            val anyAlive = workers.any { it.isAlive }
            if (!anyAlive) {
                owner?.closeProbeTun()
                context.unbindService(connection)
            } else {
                Log.e(TAG, "CLEANUP_PRESERVED_TUN workerAlive=true; owner left bound and descriptor not closed by test")
            }
        }
    }

    private fun await(latch: CountDownLatch, label: String) {
        assertTrue("Timed out waiting for $label", latch.await(WAIT_SECONDS, TimeUnit.SECONDS))
    }

    private fun join(worker: Thread, label: String) {
        worker.join(JOIN_TIMEOUT_MS)
        assertFalse("Timed out joining $label; descriptor must remain open", worker.isAlive)
    }

    private fun minimalIpv4UdpPacket(): ByteArray {
        val packet = ByteArray(28)
        packet[0] = 0x45
        packet[2] = 0
        packet[3] = packet.size.toByte()
        packet[8] = 64
        packet[9] = 17
        val source = InetAddress.getByName("10.203.0.2").address
        val destination = InetAddress.getByName("10.203.0.1").address
        System.arraycopy(source, 0, packet, 12, 4)
        System.arraycopy(destination, 0, packet, 16, 4)
        packet[20] = 0x10
        packet[21] = 0x6d
        packet[22] = 0x10
        packet[23] = 0x6e
        packet[24] = 0
        packet[25] = 8
        val checksum = ipv4Checksum(packet)
        packet[10] = (checksum ushr 8).toByte()
        packet[11] = checksum.toByte()
        return packet
    }

    private fun ipv4Checksum(packet: ByteArray): Int {
        var sum = 0
        for (i in 0 until 20 step 2) {
            sum += ((packet[i].toInt() and 0xff) shl 8) or (packet[i + 1].toInt() and 0xff)
        }
        while ((sum ushr 16) != 0) sum = (sum and 0xffff) + (sum ushr 16)
        return sum.inv() and 0xffff
    }

    private companion object {
        const val TAG = "VpnMTunLifecycleProbe"
        const val WAIT_SECONDS = 10L
        const val JOIN_TIMEOUT_MS = 10_000L
    }
}
