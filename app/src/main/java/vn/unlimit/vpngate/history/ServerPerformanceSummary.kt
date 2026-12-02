package vn.unlimit.vpngate.history

import androidx.room.Entity

/**
 * Durable behavioural score inputs for one server / concrete protocol / physical network.
 *
 * Unlike VPN Gate's advertised CSV/HTML metrics, every value here is observed by
 * this app while real user traffic crosses an established tunnel.
 */
@Entity(
    tableName = "server_performance_summary",
    primaryKeys = ["hostName", "protocol", "networkType"],
)
data class ServerPerformanceSummary(
    val hostName: String,
    val protocol: String,
    val networkType: String,
    /** Counted once only after two consecutive real-traffic windows. */
    val trafficSessionCount: Int = 0,
    val totalInboundBytes: Long = 0L,
    val totalOutboundBytes: Long = 0L,
    val totalTrafficBytes: Long = 0L,
    val measuredDurationMs: Long = 0L,
    val averageTrafficBps: Long = 0L,
    val peakDownloadBps: Long = 0L,
    val lastTrafficAt: Long? = null,
) {
    fun addSample(
        inboundBytes: Long,
        outboundBytes: Long,
        durationMs: Long,
        downloadBps: Long,
        qualifiesSession: Boolean,
        at: Long,
    ): ServerPerformanceSummary {
        val safeIn = inboundBytes.coerceAtLeast(0L)
        val safeOut = outboundBytes.coerceAtLeast(0L)
        val safeDuration = durationMs.coerceAtLeast(0L)
        val nextIn = totalInboundBytes + safeIn
        val nextOut = totalOutboundBytes + safeOut
        val nextDuration = measuredDurationMs + safeDuration
        val average = if (nextDuration > 0L) {
            (((nextIn + nextOut).toDouble() * 8_000.0) / nextDuration.toDouble())
                .coerceAtMost(Long.MAX_VALUE.toDouble()).toLong()
        } else 0L
        return copy(
            trafficSessionCount = trafficSessionCount + if (qualifiesSession) 1 else 0,
            totalInboundBytes = nextIn,
            totalOutboundBytes = nextOut,
            totalTrafficBytes = totalTrafficBytes + safeIn + safeOut,
            measuredDurationMs = nextDuration,
            averageDownloadBps = average,
            peakDownloadBps = maxOf(peakDownloadBps, downloadBps.coerceAtLeast(0L)),
            lastTrafficAt = at,
        )
    }
}

/** Read-only projection consumed by Auto Mode; one row per server/protocol/network. */
data class ServerPerformanceView(
    val hostName: String,
    val protocol: String,
    val networkType: String,
    val trafficSessionCount: Int,
    val totalTrafficBytes: Long,
    val averageDownloadBps: Long,
    val peakDownloadBps: Long,
    val lastTrafficAt: Long?,
)
