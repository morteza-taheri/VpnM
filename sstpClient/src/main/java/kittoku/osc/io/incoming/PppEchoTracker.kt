package kittoku.osc.io.incoming

/**
 * Correlates LCP Echo Replies with the single outstanding local Echo Request.
 * An unrelated or duplicate reply must never satisfy the liveness probe.
 */
internal class PppEchoTracker {
    private var outstandingIdentifier: Byte? = null

    internal fun markSent(identifier: Byte) {
        outstandingIdentifier = identifier
    }

    internal fun acceptReply(identifier: Byte): Boolean {
        if (outstandingIdentifier != identifier) return false
        outstandingIdentifier = null
        return true
    }

    internal fun clear() {
        outstandingIdentifier = null
    }
}
