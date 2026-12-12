package kittoku.osc.io.incoming

/**
 * Monotonic PPP/SSTP liveness timer.
 *
 * [clockMillis] is injectable so timeout boundaries can be tested without
 * sleeping. Production uses System.nanoTime(), never wall-clock time.
 */
internal class EchoTimer(
    private val interval: Long,
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val echoFunction: suspend () -> Unit
) {
    private var lastTicked = 0L
    private var echoSentAt = 0L
    private var isEchoWaited = false

    init {
        require(interval > 0L) { "Echo interval must be positive" }
    }

    internal suspend fun checkAlive(): Boolean {
        val now = clockMillis()
        if (now - lastTicked < interval) return true

        if (!isEchoWaited) {
            echoFunction.invoke()
            echoSentAt = now
            isEchoWaited = true
            return true
        }

        return now - echoSentAt < interval
    }

    internal fun tick() {
        lastTicked = clockMillis()
        isEchoWaited = false
        echoSentAt = 0L
    }
}
