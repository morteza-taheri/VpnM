package kittoku.osc.io.incoming

internal class EchoTimer(
    private val interval: Long,
    private val echoFunction: suspend () -> Unit,
    private val nowNanos: () -> Long = System::nanoTime,
) {
    private val intervalNanos = interval * NANOS_PER_MILLISECOND
    private var lastTickedNanos = 0L
    private var deadlineNanos = 0L

    private var isEchoWaited = false

    private val isOutOfTime: Boolean
        get() = nowNanos() - lastTickedNanos > intervalNanos

    private val isDead: Boolean
        get() = nowNanos() - deadlineNanos > 0L

    internal suspend fun checkAlive(): Boolean {
        if (isOutOfTime) {
            if (isEchoWaited) {
                if (isDead) {
                    return false
                }
            } else {
                echoFunction.invoke()
                isEchoWaited = true
                deadlineNanos = nowNanos() + intervalNanos
            }
        }

        return true
    }

    internal fun tick() {
        lastTickedNanos = nowNanos()
        isEchoWaited = false
    }

    private companion object {
        const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}
