package vn.unlimit.vpngate.automode

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket

/**
 * VpnM Phase 5 — [TunnelLivenessProbe].
 *
 * A real loopback server stands in for the internet: a connect that reaches it
 * is the same shape of event as a round trip through the tunnel, and closing
 * the listener makes every later probe fail, which is how a black-holed path
 * behaves. The behaviours pinned here are the ones a user would notice: an
 * idle-but-healthy tunnel must never be declared dead, and a tunnel that stops
 * carrying traffic must stop producing proof.
 */
class TunnelLivenessProbeTest {

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun probe(
        scope: CoroutineScope,
        port: Int,
        intervalMs: Long = 60L,
        timeoutMs: Int = 500,
    ) = TunnelLivenessProbe(
        scope = scope,
        probeHost = "127.0.0.1",
        probePort = port,
        probeTimeoutMs = timeoutMs,
        intervalMs = intervalMs,
    )

    private fun awaitProof(p: TunnelLivenessProbe, timeoutMs: Long = 5_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (p.consumeProof()) return true
            Thread.sleep(20)
        }
        return false
    }

    @Test
    fun noInTunnelTargetsAreNotTreatedAsFailedProbeAndNoSocketIsOpened() = runBlocking {
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val s = scope()
        val p = TunnelLivenessProbe(
            scope = s,
            targetProvider = { ProbeTargets(tcp = emptyList(), udp = emptyList()) },
            connect = { _, _, _ -> attempts.incrementAndGet() },
        )
        p.start(AutoModeProtocol.OPENVPN_TCP)
        try {
            withTimeout(2_000L) {
                while (!p.consumeRouteNotApplicable()) delay(10L)
            }
            assertEquals("a bypassed/no-route target must never be probed", 0, attempts.get())
            assertFalse("no route is not positive liveness proof", p.consumeProof())
        } finally {
            p.stop()
            s.cancel()
        }
    }

    @Test
    fun unknownVpnNetworkOwnershipIsNotApplicableRatherThanLost() = runBlocking {
        val s = scope()
        val p = TunnelLivenessProbe(
            scope = s,
            targetProvider = { null },
            connect = { _, _, _ -> throw AssertionError("must not open a socket without owned routes") },
        )
        p.start(AutoModeProtocol.SOFTETHER_UDP)
        try {
            withTimeout(2_000L) {
                while (!p.consumeRouteNotApplicable()) delay(10L)
            }
            assertFalse(p.consumeProof())
        } finally {
            p.stop()
            s.cancel()
        }
    }

    @Test
    fun noProofIsReportedBeforeTheFirstProbeCompletes() = runBlocking {
        ServerSocket(0).use { listener ->
            val s = scope()
            val p = probe(s, listener.localPort)
            // Not started: a probe that was never armed must not claim life.
            assertFalse(p.hasProof)
            assertFalse(p.consumeProof())
            s.cancel()
        }
    }

    @Test
    fun aReachableEndpointProducesConsumableProof() = runBlocking {
        ServerSocket(0).use { listener ->
            val s = scope()
            val p = probe(s, listener.localPort)
            p.start(AutoModeProtocol.SOFTETHER_TCP)
            try {
                assertTrue(
                    "probe should report a completed round trip",
                    awaitProof(p),
                )
            } finally {
                p.stop()
                s.cancel()
            }
        }
    }

    @Test
    fun anIdleButReachableTunnelKeepsProducingProof() = runBlocking {
        ServerSocket(0).use { listener ->
            val s = scope()
            val p = probe(s, listener.localPort, intervalMs = 40L)
            p.start(AutoModeProtocol.OPENVPN_TCP)
            try {
                // Three separate successes: an idle tunnel must not fall silent
                // just because no user traffic is flowing.
                repeat(3) { i ->
                    assertTrue("idle proof $i missing", awaitProof(p))
                }
            } finally {
                p.stop()
                s.cancel()
            }
        }
    }

    @Test
    fun proofStopsOnceThePathStopsCarryingTraffic() = runBlocking {
        val listener = ServerSocket(0)
        val port = listener.localPort
        val s = scope()
        val p = probe(s, port, intervalMs = 40L)
        p.start(AutoModeProtocol.SOFTETHER_TCP)
        try {
            assertTrue("initial proof missing", awaitProof(p))
            // Drain any proof still queued by the first probe, then black-hole
            // the path exactly as a dropped route would.
            p.consumeProof()
            listener.close()

            Thread.sleep(250)
            assertFalse("a dead path must not keep proving life", p.consumeProof())
        } finally {
            p.stop()
            s.cancel()
        }
    }

    @Test
    fun proofIsConsumedExactlyOncePerSuccessfulProbe() = runBlocking {
        ServerSocket(0).use { listener ->
            val s = scope()
            val p = probe(s, listener.localPort, intervalMs = 10_000L)
            p.start(AutoModeProtocol.MS_SSTP)
            try {
                assertTrue(awaitProof(p))
                // The watchdog samples far more often than the probe runs; the
                // same proof must not satisfy two consecutive samples or the
                // silence window could never elapse.
                assertFalse(p.consumeProof())
                assertFalse(p.consumeProof())
            } finally {
                p.stop()
                s.cancel()
            }
        }
    }

    @Test
    fun stopClearsProofAndPreventsFurtherProbing() = runBlocking {
        ServerSocket(0).use { listener ->
            val s = scope()
            val p = probe(s, listener.localPort, intervalMs = 40L)
            p.start(AutoModeProtocol.SOFTETHER_TCP)
            assertTrue(awaitProof(p))
            p.stop()
            assertFalse("a stopped probe must forget its proof", p.hasProof)
            // A stopped probe must not resurrect itself on the next tick.
            delay(150)
            assertFalse(p.consumeProof())
            s.cancel()
        }
    }

    @Test
    fun startIsIdempotentSoReconnectsDoNotStackProbes() = runBlocking {
        ServerSocket(0).use { listener ->
            val s = scope()
            val p = probe(s, listener.localPort, intervalMs = 40L)
            p.start(AutoModeProtocol.SOFTETHER_TCP)
            // Repeated starts must not create overlapping loops.
            repeat(5) { p.start(AutoModeProtocol.SOFTETHER_TCP) }
            try {
                assertTrue(awaitProof(p))
            } finally {
                p.stop()
                s.cancel()
            }
        }
    }


    @Test
    fun cancellationDuringEndpointProbeDoesNotTryNextTarget() = runBlocking {
        val entered = CompletableDeferred<String>()
        val cancelled = CompletableDeferred<Unit>()
        val attempts = java.util.Collections.synchronizedList(mutableListOf<String>())
        val s = scope()
        val p = TunnelLivenessProbe(
            scope = s,
            // The default host/port selects the production multi-target list.
            connect = { host, _, _ ->
                attempts += host
                entered.complete(host)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            },
        )
        p.start(AutoModeProtocol.OPENVPN_TCP)
        try {
            val firstTarget = withTimeout(2_000L) { entered.await() }
            assertEquals(TunnelLivenessProbe.DEFAULT_TARGETS.first().first, firstTarget)

            // stop() must cancel the in-flight attempt. Cancellation is not an
            // endpoint failure, so the remaining fallback targets must not run.
            p.stop()
            withTimeout(2_000L) { cancelled.await() }
            delay(50L)
            assertEquals(listOf(firstTarget), attempts.toList())
        } finally {
            p.stop()
            s.cancel()
        }
    }

    @Test
    fun staleCancelledLoopCannotClearTheReplacementLoopsRunningFlag() = runBlocking {
        val firstEntered = CompletableDeferred<Unit>()
        val firstFinally = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val s = scope()
        val p = TunnelLivenessProbe(
            scope = s,
            probeHost = "127.0.0.1",
            probePort = 443,
            connect = { _, _, _ ->
                when (attempts.incrementAndGet()) {
                    1 -> {
                        firstEntered.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            withContext(NonCancellable) {
                                firstFinally.complete(Unit)
                                releaseFirst.await()
                            }
                        }
                    }
                    else -> {
                        secondEntered.complete(Unit)
                        awaitCancellation()
                    }
                }
            },
        )

        p.start(AutoModeProtocol.OPENVPN_TCP)
        try {
            withTimeout(2_000L) { firstEntered.await() }
            p.stop()
            // Hold the old loop inside its cancellation cleanup while a new
            // generation is installed. This makes the stale-finally race deterministic.
            withTimeout(2_000L) { firstFinally.await() }
            p.start(AutoModeProtocol.OPENVPN_TCP)
            releaseFirst.complete(Unit)
            withTimeout(2_000L) { secondEntered.await() }

            // If the old finally cleared running after the new start, this call
            // would incorrectly launch a third loop.
            p.start(AutoModeProtocol.OPENVPN_TCP)
            delay(100L)
            assertEquals("the replacement loop must remain the only active loop", 2, attempts.get())
        } finally {
            releaseFirst.complete(Unit)
            p.stop()
            s.cancel()
        }
    }

    @Test
    fun staleProbeCompletionCannotPublishProofIntoReplacementGeneration() = runBlocking {
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val s = scope()
        val p = TunnelLivenessProbe(
            scope = s,
            probeHost = "127.0.0.1",
            probePort = 443,
            connect = { _, _, _ ->
                when (calls.incrementAndGet()) {
                    1 -> {
                        firstEntered.complete(Unit)
                        withContext(NonCancellable) { releaseFirst.await() }
                    }
                    else -> {
                        secondEntered.complete(Unit)
                        awaitCancellation()
                    }
                }
            },
        )
        p.start(AutoModeProtocol.OPENVPN_TCP)
        try {
            withTimeout(2_000L) { firstEntered.await() }
            p.stop()
            p.start(AutoModeProtocol.OPENVPN_TCP)
            releaseFirst.complete(Unit)
            withTimeout(2_000L) { secondEntered.await() }
            assertFalse(
                "a completion from the retired generation must not become proof for the replacement",
                p.hasProof,
            )
        } finally {
            releaseFirst.complete(Unit)
            p.stop()
            s.cancel()
        }
    }

    @Test
    fun udpProtocolsUseDnsResponseProofAndNeverUseTcpConnect() = runBlocking {
        val udpCalls = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Int>>())
        val tcpCalls = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Int>>())
        val s = scope()
        val p = TunnelLivenessProbe(
            scope = s,
            probeHost = "127.0.0.1",
            probePort = 53,
            intervalMs = 40L,
            connect = { host, port, _ -> tcpCalls += host to port },
            connectUdp = { host, port, _ -> udpCalls += host to port },
        )
        p.start(AutoModeProtocol.SOFTETHER_UDP)
        try {
            assertTrue("a matching UDP DNS response should produce proof", awaitProof(p))
            assertTrue("UDP protocol must not use TCP connect", tcpCalls.isEmpty())
            assertEquals(listOf("127.0.0.1" to 53), udpCalls.toList())
        } finally {
            p.stop()
            s.cancel()
        }
    }

    @Test
    fun udpProbeRequiresMatchingDnsResponseTransactionId() = runBlocking {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { responder ->
            val s = scope()
            val server = s.launch {
                val requestBytes = ByteArray(512)
                val request = DatagramPacket(requestBytes, requestBytes.size)
                responder.receive(request)
                val idHigh = requestBytes[0]
                val idLow = requestBytes[1]
                val response = ByteArray(12)
                response[0] = idHigh
                response[1] = idLow
                response[2] = 0x81.toByte() // QR + recursion available
                response[3] = 0x80.toByte()
                responder.send(DatagramPacket(response, response.size, request.address, request.port))
            }
            val p = TunnelLivenessProbe(
                scope = s,
                probeHost = "127.0.0.1",
                probePort = responder.localPort,
                probeTimeoutMs = 500,
                intervalMs = 10_000L,
            )
            p.start(AutoModeProtocol.OPENVPN_UDP)
            try {
                assertTrue("a matching DNS response must prove the UDP path", awaitProof(p))
                withTimeout(2_000L) { server.join() }
            } finally {
                p.stop()
                s.cancel()
            }
        }
    }

    @Test
    fun udpProbeRejectsMismatchedDnsTransactionId() = runBlocking {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { responder ->
            val s = scope()
            val server = s.launch {
                val requestBytes = ByteArray(512)
                val request = DatagramPacket(requestBytes, requestBytes.size)
                responder.receive(request)
                val response = ByteArray(12)
                response[0] = requestBytes[0]
                response[1] = (requestBytes[1].toInt() xor 0x01).toByte()
                response[2] = 0x81.toByte()
                response[3] = 0x80.toByte()
                responder.send(DatagramPacket(response, response.size, request.address, request.port))
            }
            val p = TunnelLivenessProbe(
                scope = s,
                probeHost = "127.0.0.1",
                probePort = responder.localPort,
                probeTimeoutMs = 500,
                intervalMs = 10_000L,
            )
            p.start(AutoModeProtocol.SOFTETHER_UDP)
            try {
                withTimeout(2_000L) { server.join() }
                delay(100L)
                assertFalse("an unrelated UDP packet must not count as proof", p.hasProof)
            } finally {
                p.stop()
                s.cancel()
            }
        }
    }

    @Test
    fun udpProbeFailureFallsBackToTcpForGeneralTunnelHealth() = runBlocking {
        val udpCalls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val tcpCalls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val s = scope()
        val p = TunnelLivenessProbe(
            scope = s,
            probeHost = "127.0.0.1",
            probePort = 53,
            intervalMs = 40L,
            connect = { host, _, _ -> tcpCalls += host },
            connectUdp = { host, _, _ ->
                udpCalls += host
                throw java.io.IOException("UDP/53 filtered")
            },
        )
        p.start(AutoModeProtocol.OPENVPN_UDP)
        try {
            assertTrue("TCP reachability through the UDP-based tunnel must prove general tunnel health", awaitProof(p))
            assertEquals(listOf("127.0.0.1"), udpCalls.toList())
            assertEquals(listOf("127.0.0.1"), tcpCalls.toList())
        } finally {
            p.stop()
            s.cancel()
        }
    }

    @Test
    fun udpFailureWithoutAnyInTunnelTcpFallbackIsNotApplicable() = runBlocking {
        val udpCalls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val tcpCalls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val s = scope()
        val p = TunnelLivenessProbe(
            scope = s,
            targetProvider = { ProbeTargets(tcp = emptyList(), udp = listOf("1.1.1.1" to 53)) },
            connect = { host, _, _ -> tcpCalls += host },
            connectUdp = { host, _, _ ->
                udpCalls += host
                throw java.io.IOException("UDP/53 filtered")
            },
            intervalMs = 40L,
        )
        p.start(AutoModeProtocol.SOFTETHER_UDP)
        try {
            withTimeout(2_000L) {
                while (!p.consumeRouteNotApplicable()) delay(10L)
            }
            assertEquals(listOf("1.1.1.1"), udpCalls.toList())
            assertTrue("no eligible TCP fallback means no TCP socket may be opened", tcpCalls.isEmpty())
            assertFalse("filtered UDP/53 without fallback is not proof of tunnel loss", p.consumeProof())
        } finally {
            p.stop()
            s.cancel()
        }
    }
    @Test
    fun udpAndTcpProbeFailureDoesNotProduceProof() = runBlocking {
        val tcpCalls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val s = scope()
        val p = TunnelLivenessProbe(
            scope = s,
            probeHost = "127.0.0.1",
            probePort = 53,
            connect = { host, _, _ ->
                tcpCalls += host
                throw java.io.IOException("TCP endpoint unavailable")
            },
            connectUdp = { _, _, _ -> throw java.io.IOException("UDP endpoint blocked") },
        )
        p.start(AutoModeProtocol.OPENVPN_UDP)
        try {
            delay(200L)
            assertFalse("failed UDP and TCP probes must not create proof", p.hasProof)
            assertEquals(listOf("127.0.0.1"), tcpCalls.toList())
        } finally {
            p.stop()
            s.cancel()
        }
    }

    @Test
    fun anUnreachableEndpointNeverClaimsProof() = runBlocking {
        val listener = ServerSocket(0)
        val port = listener.localPort
        listener.close() // nothing is listening on this port any more
        val s = scope()
        val p = probe(s, port, intervalMs = 40L)
        p.start(AutoModeProtocol.OPENVPN_UDP)
        try {
            delay(300)
            assertFalse(p.hasProof)
            assertFalse(p.consumeProof())
        } finally {
            p.stop()
            s.cancel()
        }
    }

    @Test
    fun theDefaultProbeTargetIsAValidAnycastEndpoint() {
        // Guards the shipped default: a blank host or an out-of-range port would
        // silently disable the watchdog on every device.
        assertTrue(TunnelLivenessProbe.DEFAULT_PROBE_HOST.isNotBlank())
        assertTrue(TunnelLivenessProbe.DEFAULT_PROBE_PORT in 1..65535)
        assertTrue(TunnelLivenessProbe.DEFAULT_PROBE_TIMEOUT_MS > 0)
        assertTrue(TunnelLivenessProbe.DEFAULT_UDP_TARGETS.isNotEmpty())
        assertTrue(TunnelLivenessProbe.DEFAULT_UDP_TARGETS.all { it.second == 53 })
        // A healthy tunnel must always have time to deliver the next proof
        // before the watchdog's silence window expires, otherwise a good
        // tunnel would be declared lost between two probes.
        assertTrue(
            "probe interval plus timeout must fit inside the silence window",
            TunnelLivenessProbe.DEFAULT_INTERVAL_MS + TunnelLivenessProbe.DEFAULT_PROBE_TIMEOUT_MS <
                TunnelLivenessWatchdog.DEFAULT_SILENCE_TIMEOUT_MS,
        )
    }
}