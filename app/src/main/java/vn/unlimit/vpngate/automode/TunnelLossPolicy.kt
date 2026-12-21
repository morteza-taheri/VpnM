package vn.unlimit.vpngate.automode

import vn.unlimit.vpngate.history.HistoryFailureReason

/**
 * Separates evidence that a tunnel disappeared from evidence that its remote
 * server/protocol caused the disappearance.
 *
 * The currently armed loss sources are all ambiguous:
 * - LOST_EXTERNAL: Android/system revoked the VPN;
 * - LOST_PASSIVE: the global VPN tracker observed no active VPN;
 * - LOST_SILENT: a generic TCP reachability probe stopped receiving proof.
 *
 * None identifies a remote server fault. A reconnect dial that produced a
 * successfully established tunnel is therefore refunded for these causes,
 * the dropped candidate is rotated behind alternatives, and quarantine is not
 * updated. A future server-attributable detector must introduce an explicit
 * non-ambiguous reason and test it before it can penalize a server.
 */
internal object TunnelLossPolicy {
    fun isAmbiguous(lossReason: String): Boolean =
        lossReason == HistoryFailureReason.LOST_EXTERNAL ||
            lossReason == HistoryFailureReason.LOST_PASSIVE ||
            lossReason == HistoryFailureReason.LOST_SILENT

    fun shouldQuarantine(lossReason: String): Boolean = !isAmbiguous(lossReason)

    fun shouldRotateAwayFromDroppedServer(lossReason: String): Boolean =
        isAmbiguous(lossReason)

    fun reconnectDialCountAfterLoss(
        currentCount: Int,
        origin: ConnectionOrigin,
        lossReason: String,
    ): Int {
        if (origin != ConnectionOrigin.AUTO_RECONNECT || !isAmbiguous(lossReason)) {
            return currentCount.coerceAtLeast(0)
        }
        return (currentCount - 1).coerceAtLeast(0)
    }
}
