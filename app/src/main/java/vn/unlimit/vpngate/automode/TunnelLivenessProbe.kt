package vn.unlimit.vpngate.automode

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger


/**
 * A UDP DNS request/response round trip. Sending a datagram alone is not proof:
 * UDP has no handshake, so the response must carry our transaction id and the
 * DNS response bit before it is accepted as liveness evidence.
 */
private suspend fun connectProbeDnsUdp(host: String, port: Int, timeoutMs: Int) {
    val socket = DatagramSocket()
    try {
        coroutineScope {
            val probeJob = async(Dispatchers.IO) {
                val transactionId = nextDnsTransactionId()
                val query = buildDnsQuery(transactionId)
                socket.soTimeout = timeoutMs.coerceAtLeast(1)
                socket.connect(InetSocketAddress(host, port))
                socket.send(DatagramPacket(query, query.size))
                val responseBytes = ByteArray(512)
                val response = DatagramPacket(responseBytes, responseBytes.size)
                socket.receive(response)
                if (response.length < 12) throw IOException("DNS response header is truncated")
                val responseId = ((responseBytes[0].toInt() and 0xff) shl 8) or
                    (responseBytes[1].toInt() and 0xff)
                val flags = ((responseBytes[2].toInt() and 0xff) shl 8) or
                    (responseBytes[3].toInt() and 0xff)
                if (responseId != transactionId || (flags and 0x8000) == 0) {
                    throw IOException("DNS response does not match the liveness query")
                }
            }
            try {
                probeJob.await()
            } catch (cancelled: CancellationException) {
                // DatagramSocket.receive() is blocking; closing the socket is
                // what makes stop() release the IO worker immediately.
                runCatching { socket.close() }
                probeJob.cancel()
                throw cancelled
            }
        }
    } finally {
        runCatching { socket.close() }
    }
}

private val dnsTransactionIds = AtomicInteger(0x4d00)

private fun nextDnsTransactionId(): Int = dnsTransactionIds.getAndIncrement() and 0xffff

private fun buildDnsQuery(transactionId: Int): ByteArray {
    // Standard recursive A query for example.com. A response is accepted even
    // when it carries NXDOMAIN: the response itself proves a working UDP path.
    val qname = byteArrayOf(7, 101, 120, 97, 109, 112, 108, 101, 3, 99, 111, 109, 0)
    val query = ByteArray(12 + qname.size + 4)
    query[0] = (transactionId ushr 8).toByte()
    query[1] = transactionId.toByte()
    query[2] = 0x01 // recursion desired
    query[5] = 0x01 // QDCOUNT = 1
    qname.copyInto(query, destinationOffset = 12)
    val questionEnd = 12 + qname.size
    query[questionEnd + 1] = 0x01 // QTYPE = A
    query[questionEnd + 3] = 0x01 // QCLASS = IN
    return query
}

/**
 * Perform a bounded TCP connect while making cancellation close the underlying
 * socket. Socket.connect() is blocking and does not itself suspend; merely
 * cancelling its coroutine can otherwise leave the worker occupied until the
 * connect timeout. Closing the socket on cancellation unblocks that operation.
 */
private suspend fun connectProbeSocket(host: String, port: Int, timeoutMs: Int) {
    val socket = Socket()
    try {
        coroutineScope {
            val connectJob = async(Dispatchers.IO) {
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            }
            try {
                connectJob.await()
            } catch (cancelled: CancellationException) {
                runCatching { socket.close() }
                connectJob.cancel()
                throw cancelled
            }
        }
    } finally {
        runCatching { socket.close() }
    }
}

/**
 * VpnM Phase 5 — genuine proof of life for a connected tunnel.
 *
 * ## Why this exists and why it is not a byte counter
 *
 * The stacks' own keepalive bookkeeping cannot be reused as proof of life.
 * Verified in this repository:
 *
 * - SoftEther: `KeepAliveManager.recordReceived()` is called from the receive
 *   loop whenever `softether_receive_batch` returns 0. In
 *   `packet_handler.c:softether_fill_recv_queue_locked` a plain `poll()`
 *   timeout also returns 0, so on an idle-but-healthy tunnel the method fires
 *   roughly every 100 ms regardless of the network. It proves the local loop
 *   is turning, not that the server is reachable. That also makes
 *   `KeepAliveManager.isConnectionDead()` structurally unable to reach its
 *   threshold.
 * - OpenVPN: `VpnStatus.updateByteCount` is driven by the management
 *   interface's periodic `bytecount` command, which the local management
 *   thread answers on its own; it does not require the encrypted path to
 *   deliver anything to the peer.
 * - SSTP (kittoku OSC): exposes only the `ROOT_STATE` preference flip, which
 *   is itself a passive one-shot notification.
 *
 * None of them answers the question the watchdog asks: *can the tunnel still
 * carry traffic?*
 *
 * ## What this probes
 *
 * TCP-based protocols use a TCP connect to independent anycast endpoints
 * on 443. UDP-based protocols first send a DNS query to independent resolver
 * endpoints on UDP/53 and require a matching DNS response; sending a datagram
 * without a response is not proof. Because UDP/53 is commonly filtered even
 * when a tunnel is healthy, UDP protocols then fall back to the same TCP/443
 * reachability checks. A TCP success proves general tunnel traffic, not inner
 * UDP availability; failure of both transports is still only absence of proof
 * and is subject to the watchdog's long silence window and hysteresis. Both
 * probes use ordinary app sockets, which Android routes through the active
 * VpnService TUN interface.
 *
 * This is transport-aware route evidence, not a direct VPN peer heartbeat:
 * it proves that traffic of the selected transport can traverse the tunnel to
 * an independent endpoint. It must not be interpreted as proof that the remote
 * VPN server itself is healthy.
 *
 * ## Cost control
 *
 * The probe is not a heartbeat the protocol already pays for, so it is kept
 * cheap and infrequent: [intervalMs] between probes and a short
 * [probeTimeoutMs] timeout. TCP protocols perform a connect handshake; UDP
 * protocols send one small DNS query and receive one bounded response. Between
 * probes this object performs no I/O, so an idle user pays one small round trip
 * per interval.
 *
 * ## Failure semantics
 *
 * A single failed probe is **not** a loss. Failures are simply not recorded as
 * proof; the watchdog applies its own hysteresis. This class only answers
 * "alive since last call". Before the first probe completes the answer is
 * `false`, and the watchdog treats "no proof yet" as *not lost* rather than
 * dead, so a slow first probe cannot cause a spurious disconnect.
 */
internal class TunnelLivenessProbe(
    private val scope: CoroutineScope,
    private val probeHost: String = DEFAULT_PROBE_HOST,
    private val probePort: Int = DEFAULT_PROBE_PORT,
    private val probeTimeoutMs: Int = DEFAULT_PROBE_TIMEOUT_MS,
    private val intervalMs: Long = DEFAULT_INTERVAL_MS,
    /** Injectable suspendable connector keeps cancellation/target iteration deterministic in tests. */
    private val connect: suspend (String, Int, Int) -> Unit = ::connectProbeSocket,
    private val connectUdp: suspend (String, Int, Int) -> Unit = ::connectProbeDnsUdp,
    /** Re-read the exact app-owned VPN route table before every probe round. */
    private val targetProvider: () -> ProbeTargets? = {
        ProbeTargets(DEFAULT_TARGETS, DEFAULT_UDP_TARGETS)
    },
) {
    /**
     * BLOCK v1.0.81 (review finding #2): every endpoint a probe may use.
     *
     * A single hard-coded target made the whole watchdog hostage to one
     * address: if the VPN exit filtered `1.1.1.1:443`, no probe could ever
     * succeed, and because the watchdog is seeded with proof when a tunnel
     * comes up, EVERY tunnel would be declared lost roughly
     * `silence + hysteresis` after connecting. That is a false disconnect on a
     * perfectly healthy tunnel, which is precisely the symptom being fixed.
     *
     * Several independent anycast/public resolvers are tried in order and the
     * probe succeeds on the first that completes a round trip, so no single
     * filtered address can condemn a live tunnel. The cost on a healthy tunnel
     * is unchanged: the first target answers and the rest are never touched.
     *
     * When a caller overrides [probeHost] (the unit tests point at a local
     * listener, diagnostics may point somewhere specific) only that target is
     * used — an override means "probe exactly this", never "probe this and
     * also the internet".
     */
    private val tcpTargets: List<Pair<String, Int>> =
        if (probeHost == DEFAULT_PROBE_HOST && probePort == DEFAULT_PROBE_PORT) {
            DEFAULT_TARGETS
        } else {
            listOf(probeHost to probePort)
        }

    private val udpTargets: List<Pair<String, Int>> =
        if (probeHost == DEFAULT_PROBE_HOST && probePort == DEFAULT_PROBE_PORT) {
            DEFAULT_UDP_TARGETS
        } else {
            listOf(probeHost to probePort)
        }

    @Volatile
    private var activeTransport: ProbeTransport = ProbeTransport.TCP

    /**
     * Monotonic timestamp of the last successful round trip, or
     * [TunnelLivenessWatchdog.NO_PROOF] before the first one succeeds.
     */
    @Volatile
    private var lastProofAtMs: Long = TunnelLivenessWatchdog.NO_PROOF

    /** The value of [lastProofAtMs] already handed to the watchdog. */
    @Volatile
    private var consumedProofAtMs: Long = TunnelLivenessWatchdog.NO_PROOF

    private val running = AtomicBoolean(false)
    private val routeNotApplicable = AtomicBoolean(false)
    private var job: Job? = null

    /** True once when the latest round had no provably in-tunnel destination. */
    fun consumeRouteNotApplicable(): Boolean = routeNotApplicable.getAndSet(false)

    private enum class ProbeAttemptResult { ALIVE, FAILED, NOT_APPLICABLE }

    /**
     * BLOCK v1.0.81 (review finding #6): identifies the CURRENT loop.
     *
     * `running` alone could not express this. `stop()` cancels the job and
     * clears the flag, but the cancelled loop still runs its `finally` block
     * later — on another thread, after `start()` may already have launched a
     * replacement. That stale `finally` then cleared `running` while the new
     * loop was live, so a subsequent `start()` saw `false`, acquired the flag
     * and launched a SECOND concurrent loop against the same socket budget.
     *
     * Each `start()` takes a new generation; a loop only clears `running` if
     * its own generation is still the current one.
     */
    @Volatile
    private var generation: Long = 0

    /** Serialises probes so a slow attempt cannot overlap the next interval. */
    private val probeLock = Mutex()

    /** True when a round trip has succeeded at least once since [reset]. */
    val hasProof: Boolean
        get() = lastProofAtMs != TunnelLivenessWatchdog.NO_PROOF

    /**
     * True when the tunnel has shown a sign of life *since this method was
     * last called*. This is the shape `AutoModeController` expects: it
     * consumes the signal once per sample, and the watchdog turns the gap into
     * a loss decision.
     */
    fun consumeProof(): Boolean {
        val last = lastProofAtMs
        if (last == TunnelLivenessWatchdog.NO_PROOF) return false
        if (last == consumedProofAtMs) return false
        consumedProofAtMs = last
        return true
    }
    /**
     * Start probing for [protocol]. Idempotent: a call while already running
     * is ignored, so a reconnect cannot start two overlapping loops.
     */
    @Synchronized
    fun start(protocol: AutoModeProtocol) {
        if (!running.compareAndSet(false, true)) return
        activeTransport = protocol.probeTransport
        val myGeneration = ++generation
        lastProofAtMs = TunnelLivenessWatchdog.NO_PROOF
        consumedProofAtMs = TunnelLivenessWatchdog.NO_PROOF
        routeNotApplicable.set(false)
        job = scope.launch(Dispatchers.IO) {
            try {
                while (isActive && myGeneration == generation) {
                    val result = probeOnce()
                    // A connector may complete concurrently with stop()/start().
                    // Never publish proof from a retired generation into the
                    // replacement tunnel's liveness state.
                    if (!isActive || myGeneration != generation) break
                    when (result) {
                        ProbeAttemptResult.ALIVE -> lastProofAtMs = System.nanoTime()
                        ProbeAttemptResult.NOT_APPLICABLE -> routeNotApplicable.set(true)
                        ProbeAttemptResult.FAILED -> Unit
                    }
                    // BLOCK v1.0.81 (review finding #1): a failed probe retries
                    // quickly instead of waiting a whole interval.
                    //
                    // The old code slept [intervalMs] unconditionally, so one
                    // probe that timed out created a gap of
                    // `timeout + interval` (3 s + 8 s = 11 s) before the next
                    // attempt could even start, and up to
                    // `timeout + interval + timeout` (14 s) before the next
                    // success could be recorded. With a 15 s silence window
                    // that left almost no margin, and on a slow-but-working
                    // link a single timed-out probe could push the gap past
                    // the window and get a healthy tunnel torn down — the
                    // exact "connects, then drops for no reason" behaviour.
                    //
                    // Retrying after [PROBE_RETRY_MS] bounds the gap caused by
                    // one failure to `timeout + retry` (5 s), which the 30 s
                    // silence window absorbs with a wide margin.
                    delay(if (result == ProbeAttemptResult.ALIVE) intervalMs else PROBE_RETRY_MS)
                }
            } finally {
                // Check the generation and clear the flag under the same monitor
                // used by start()/stop(). Without this, an old loop could pass
                // the generation check, pause, then clear running after a new
                // start() has installed its generation.
                synchronized(this@TunnelLivenessProbe) {
                    if (myGeneration == generation) running.set(false)
                }
            }
        }
    }

    /** Stop probing and forget all proof. */
    @Synchronized
    fun stop() {
        generation++
        job?.cancel()
        job = null
        running.set(false)
        lastProofAtMs = TunnelLivenessWatchdog.NO_PROOF
        consumedProofAtMs = TunnelLivenessWatchdog.NO_PROOF
        routeNotApplicable.set(false)
        activeTransport = ProbeTransport.TCP
    }

    /**
     * One transport-matched round trip, trying independent targets in turn.
     *
     * Returns false on any failure, which is the normal state while the network
     * is down and must not throw.
     */
    private suspend fun probeOnce(): ProbeAttemptResult = probeLock.withLock {
        val transport = activeTransport
        val selected = if (probeHost == DEFAULT_PROBE_HOST && probePort == DEFAULT_PROBE_PORT) {
            runCatching { targetProvider() }.getOrNull()
                ?: return@withLock ProbeAttemptResult.NOT_APPLICABLE
        } else {
            ProbeTargets(tcp = tcpTargets, udp = udpTargets)
        }
        val primaryTargets = if (transport == ProbeTransport.UDP) selected.udp else selected.tcp
        val fallbackTargets = if (transport == ProbeTransport.UDP) selected.tcp else emptyList()
        if (primaryTargets.isEmpty() && fallbackTargets.isEmpty()) {
            return@withLock ProbeAttemptResult.NOT_APPLICABLE
        }
        for ((host, port) in primaryTargets) {
            if (host.isBlank() || port <= 0 || port > 65535) continue
            try {
                if (transport == ProbeTransport.UDP) {
                    connectUdp(host, port, probeTimeoutMs)
                } else {
                    connect(host, port, probeTimeoutMs)
                }
                return@withLock ProbeAttemptResult.ALIVE
            } catch (cancelled: CancellationException) {
                // Cancellation is a lifecycle signal, not a failed endpoint.
                // Propagate it immediately; never walk the remaining targets.
                throw cancelled
            } catch (_: IOException) {
                // A filtered endpoint is not a verdict about the tunnel.
                // Programming errors and fatal JVM errors are deliberately not swallowed.
            }
        }
        // UDP/53 is frequently filtered by Wi-Fi, mobile carriers, captive
        // networks, or VPN egress policy. A failed DNS probe therefore cannot
        // condemn the tunnel: inner TCP traffic still traverses a UDP-based
        // VPN's outer datagram transport. Use the independent TCP/443 targets
        // as a general tunnel-health fallback. A successful TCP handshake is
        // positive evidence that the tunnel still carries traffic; it does not
        // claim that inner UDP/53 is available.
        if (transport == ProbeTransport.UDP) {
            for ((host, port) in fallbackTargets) {
                if (host.isBlank() || port <= 0 || port > 65535) continue
                try {
                    connect(host, port, probeTimeoutMs)
                    return@withLock ProbeAttemptResult.ALIVE
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: IOException) {
                    // Continue to the next independent TCP endpoint.
                }
            }
            // UDP/53 can be filtered independently of tunnel health. With no
            // eligible TCP fallback, this round has no valid negative evidence.
            if (fallbackTargets.isEmpty()) return@withLock ProbeAttemptResult.NOT_APPLICABLE
        }
        ProbeAttemptResult.FAILED
    }

    companion object {
        /**
         * Cloudflare anycast front door on 443. Chosen because it is anycast
         * (no single point of failure), served on 443 in every region, and
         * needs no request payload to establish the connection.
         */
        const val DEFAULT_PROBE_HOST = "1.1.1.1"

        /** TCP liveness port, open on the default anycast probe host. */
        const val DEFAULT_PROBE_PORT = 443

        /** Long enough to ride out a slow mobile link, short enough to retry. */
        const val DEFAULT_PROBE_TIMEOUT_MS = 3_000

        /**
         * BLOCK v1.0.81: how soon a FAILED probe is retried.
         *
         * Short on purpose. A failure is the moment the silence window is
         * burning down, so waiting a full [DEFAULT_INTERVAL_MS] after one
         * timeout is what used to let a healthy tunnel be declared dead.
         */
        const val PROBE_RETRY_MS = 2_000L

        /**
         * Independent targets, tried in order, success on the first round trip.
         *
         * These TCP endpoints are independent anycast/public services on 443.
         * UDP-based protocols use [DEFAULT_UDP_TARGETS] instead. Several
         * endpoints are listed so one filtered address cannot make every tunnel
         * look dead (review finding #2).
         */
        val DEFAULT_TARGETS: List<Pair<String, Int>> = listOf(
            "1.1.1.1" to 443,
            "8.8.8.8" to 443,
            "9.9.9.9" to 443,
            "1.0.0.1" to 443,
        )

        /** Independent DNS resolvers used only by UDP-based VPN protocols. */
        val DEFAULT_UDP_TARGETS: List<Pair<String, Int>> = listOf(
            "1.1.1.1" to 53,
            "8.8.8.8" to 53,
            "9.9.9.9" to 53,
            "1.0.0.1" to 53,
        )

        /**
         * Must satisfy `intervalMs + probeTimeoutMs < silenceTimeoutMs`, so a
         * healthy tunnel always has time to deliver the next proof before the
         * watchdog's silence window expires. The watchdog's own hysteresis then
         * adds a further `threshold` samples of margin.
         *
         * BLOCK v1.0.81: the failure path is covered too — with
         * [PROBE_RETRY_MS] the worst case caused by one timed-out probe is
         * `probeTimeoutMs + PROBE_RETRY_MS` = 5 s, comfortably inside the
         * watchdog's 30 s window.
         */
        const val DEFAULT_INTERVAL_MS = 8_000L
    }
}
