package vn.unlimit.vpngate.automode

import android.os.SystemClock
import de.blinkt.openvpn.core.VpnStatus
import kittoku.osc.service.SstpTrafficSnapshot
import kittoku.osc.service.SstpVpnService
import vn.unlimit.softether.SoftEtherTrafficSnapshot
import vn.unlimit.softether.SoftEtherVpnService

/**
 * Observes real user traffic crossing an established Auto Mode tunnel.
 *
 * A tunnel is not counted as a successful behavioural session merely because
 * its handshake completed. It must live for at least 60 seconds and produce two
 * consecutive valid bidirectional traffic windows.
 * No synthetic traffic is generated; actual inbound and outbound byte counters
 * from each VPN implementation are used.
 */
internal class AutoModeThroughputMonitor(
    private val onSample: (
        trafficBps: Long,
        durationMs: Long,
        inboundBytes: Long,
        outboundBytes: Long,
        qualifiesSession: Boolean,
    ) -> Unit,
) : SoftEtherVpnService.TrafficListener,
    SstpVpnService.TrafficListener,
    VpnStatus.ByteCountListener {

    @Volatile private var activeProtocol: AutoModeProtocol? = null
    @Volatile private var serverIdentity: String? = null
    private var ignoreInitialSnapshot = true
    private var windowStartedAtMs = 0L
    private var lastCallbackAtMs = 0L
    private var sessionStartedAtMs = 0L
    private var windowInboundBytes = 0L
    private var windowOutboundBytes = 0L
    private var consecutiveValidWindows = 0
    private var qualifiedThisSession = false

    @Synchronized
    fun start(identity: String, protocol: AutoModeProtocol) {
        stop()
        serverIdentity = identity
        activeProtocol = protocol
        ignoreInitialSnapshot = true
        windowStartedAtMs = 0L
        lastCallbackAtMs = 0L
        sessionStartedAtMs = SystemClock.elapsedRealtime()
        windowInboundBytes = 0L
        windowOutboundBytes = 0L
        consecutiveValidWindows = 0
        qualifiedThisSession = false
        when (protocol) {
            AutoModeProtocol.SOFTETHER_TCP,
            AutoModeProtocol.SOFTETHER_UDP -> SoftEtherVpnService.addTrafficListener(this)
            AutoModeProtocol.OPENVPN_TCP,
            AutoModeProtocol.OPENVPN_UDP -> VpnStatus.addByteCountListener(this)
            AutoModeProtocol.MS_SSTP -> SstpVpnService.addTrafficListener(this)
            AutoModeProtocol.L2TP_IPSEC -> {
                activeProtocol = null
                serverIdentity = null
            }
        }
    }

    @Synchronized
    fun stop() {
        when (activeProtocol) {
            AutoModeProtocol.SOFTETHER_TCP,
            AutoModeProtocol.SOFTETHER_UDP -> SoftEtherVpnService.removeTrafficListener(this)
            AutoModeProtocol.OPENVPN_TCP,
            AutoModeProtocol.OPENVPN_UDP -> VpnStatus.removeByteCountListener(this)
            AutoModeProtocol.MS_SSTP -> SstpVpnService.removeTrafficListener(this)
            else -> Unit
        }
        activeProtocol = null
        serverIdentity = null
        ignoreInitialSnapshot = true
        windowStartedAtMs = 0L
        lastCallbackAtMs = 0L
        sessionStartedAtMs = 0L
        windowInboundBytes = 0L
        windowOutboundBytes = 0L
        consecutiveValidWindows = 0
        qualifiedThisSession = false
    }

    @Synchronized
    fun matches(identity: String, protocol: AutoModeProtocol): Boolean =
        serverIdentity == identity && activeProtocol == protocol

    override fun onSoftEtherTrafficUpdated(snapshot: SoftEtherTrafficSnapshot) {
        accept(snapshot.diffInBytes, snapshot.diffOutBytes)
    }

    override fun onSstpTrafficUpdated(snapshot: SstpTrafficSnapshot) {
        accept(snapshot.diffInBytes, snapshot.diffOutBytes)
    }

    override fun updateByteCount(totalIn: Long, totalOut: Long, diffIn: Long, diffOut: Long) {
        accept(diffIn, diffOut)
    }

    @Synchronized
    private fun accept(inboundDeltaBytes: Long, outboundDeltaBytes: Long) {
        if (activeProtocol == null) return
        val now = SystemClock.elapsedRealtime()
        if (ignoreInitialSnapshot) {
            ignoreInitialSnapshot = false
            lastCallbackAtMs = now
            return
        }
        if (lastCallbackAtMs > 0L && now - lastCallbackAtMs > MAX_WINDOW_GAP_MS) {
            resetWindow()
            consecutiveValidWindows = 0
        }
        lastCallbackAtMs = now
        val inbound = inboundDeltaBytes.coerceAtLeast(0L)
        val outbound = outboundDeltaBytes.coerceAtLeast(0L)
        if (inbound == 0L && outbound == 0L) return
        if (windowStartedAtMs == 0L) windowStartedAtMs = now
        windowInboundBytes += inbound
        windowOutboundBytes += outbound
        val elapsedMs = now - windowStartedAtMs
        if (elapsedMs < WINDOW_MS) return

        val bytesIn = windowInboundBytes
        val bytesOut = windowOutboundBytes
        val totalBytes = bytesIn + bytesOut
        val bps = if (elapsedMs > 0L) {
            (totalBytes.toDouble() * 8_000.0 / elapsedMs.toDouble()).toLong()
        } else 0L
        val validForSession = elapsedMs <= MAX_WINDOW_GAP_MS &&
            bytesIn >= MIN_INBOUND_SAMPLE_BYTES &&
            bytesOut >= MIN_OUTBOUND_SAMPLE_BYTES &&
            bps in MIN_REASONABLE_BPS..MAX_REASONABLE_BPS

        if (validForSession) {
            consecutiveValidWindows++
        } else {
            consecutiveValidWindows = 0
        }
        val qualifiesNow = !qualifiedThisSession &&
            consecutiveValidWindows >= REQUIRED_CONSECUTIVE_WINDOWS &&
            sessionStartedAtMs > 0L && now - sessionStartedAtMs >= MIN_SESSION_AGE_MS
        if (qualifiesNow) qualifiedThisSession = true

        // Persist every real non-empty window, including low-rate or one-way
        // traffic. Thresholds gate only the session-success counter, not the
        // cumulative traffic volume or measured rate.
        if (totalBytes > 0L && bps in 1L..MAX_REASONABLE_BPS) {
            onSample(bps, elapsedMs, bytesIn, bytesOut, qualifiesNow)
        }
        resetWindow()
    }

    private fun resetWindow() {
        windowStartedAtMs = 0L
        windowInboundBytes = 0L
        windowOutboundBytes = 0L
    }

    private companion object {
        const val WINDOW_MS = 3_000L
        const val MAX_WINDOW_GAP_MS = 10_000L
        const val MIN_INBOUND_SAMPLE_BYTES = 16L * 1024L
        const val MIN_OUTBOUND_SAMPLE_BYTES = 1L * 1024L
        const val REQUIRED_CONSECUTIVE_WINDOWS = 2
        /** Match the app's rapid-drop boundary: shorter tunnels are not durable successes. */
        const val MIN_SESSION_AGE_MS = 60_000L
        const val MIN_REASONABLE_BPS = 32_000L
        const val MAX_REASONABLE_BPS = 10_000_000_000L
    }
}
