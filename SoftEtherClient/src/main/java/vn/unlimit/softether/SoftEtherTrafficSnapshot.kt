package vn.unlimit.softether

data class SoftEtherTrafficSnapshot(
    val inBytes: Long,
    val outBytes: Long,
    val diffInBytes: Long,
    val diffOutBytes: Long,
    val packetsIn: Long,
    val packetsOut: Long,
    val intervalMs: Long,
    val timestampMs: Long
) {
    fun inBytesPerSecond(): Long = safeRate(diffInBytes, intervalMs)

    fun outBytesPerSecond(): Long = safeRate(diffOutBytes, intervalMs)

    private fun safeRate(deltaBytes: Long, elapsedMs: Long): Long {
        if (deltaBytes <= 0L || elapsedMs <= 0L) return 0L
        if (deltaBytes > Long.MAX_VALUE / 1000L) return Long.MAX_VALUE
        return deltaBytes * 1000L / elapsedMs
    }

    companion object {
        val EMPTY = SoftEtherTrafficSnapshot(
            inBytes = 0L,
            outBytes = 0L,
            diffInBytes = 0L,
            diffOutBytes = 0L,
            packetsIn = 0L,
            packetsOut = 0L,
            intervalMs = 1000L,
            timestampMs = 0L
        )
    }
}
