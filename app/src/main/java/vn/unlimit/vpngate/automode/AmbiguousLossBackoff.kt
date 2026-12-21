package vn.unlimit.vpngate.automode

/**
 * Session-wide pacing for repeated ambiguous tunnel losses.
 *
 * It is deliberately not keyed to a server and never excludes a protocol:
 * when the cause is OS/network/probe ambiguity, Auto Mode must not punish a
 * particular endpoint. But a one-server catalogue must not spin in a rapid
 * connect/drop loop either. Short-lived ambiguous losses therefore increase a
 * bounded delay for the whole recovery session. A tunnel that survives
 * [stableUptimeMs] rehabilitates the session backoff.
 */
class AmbiguousLossBackoff(
    private val baseDelayMs: Long = DEFAULT_BASE_DELAY_MS,
    private val maxDelayMs: Long = DEFAULT_MAX_DELAY_MS,
    private val stableUptimeMs: Long = DEFAULT_STABLE_UPTIME_MS,
) {
    private val lock = Any()
    private var consecutiveShortLosses = 0

    /** Record one ambiguous loss and return the minimum recovery delay. */
    fun recordLoss(uptimeMs: Long): Long = synchronized(lock) {
        if (uptimeMs >= stableUptimeMs) {
            consecutiveShortLosses = 0
            return@synchronized 0L
        }
        consecutiveShortLosses = (consecutiveShortLosses + 1).coerceAtMost(MAX_STEPS)
        var delay = baseDelayMs.coerceAtLeast(0L)
        repeat((consecutiveShortLosses - 1).coerceAtLeast(0)) {
            delay = if (delay >= maxDelayMs / 2L) maxDelayMs else delay * 2L
        }
        delay.coerceAtMost(maxDelayMs)
    }

    fun clear() = synchronized(lock) { consecutiveShortLosses = 0 }

    fun consecutiveLosses(): Int = synchronized(lock) { consecutiveShortLosses }

    companion object {
        const val DEFAULT_BASE_DELAY_MS = 1_000L
        const val DEFAULT_MAX_DELAY_MS = 60_000L
        const val DEFAULT_STABLE_UPTIME_MS = 120_000L
        private const val MAX_STEPS = 16
    }
}
