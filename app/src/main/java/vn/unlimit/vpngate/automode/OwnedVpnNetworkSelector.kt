package vn.unlimit.vpngate.automode

/**
 * Pure fail-closed selector for the VPN Network whose route table may be used
 * to decide whether probe destinations traverse this application's tunnel.
 *
 * A null transport/owner field means Android did not provide enough evidence
 * to classify that Network. Since an unclassified Network could be another
 * VPN, selection is refused rather than silently ignoring it.
 */
internal object OwnedVpnNetworkSelector {
    data class Candidate(
        val hasVpnTransport: Boolean?,
        val ownerUid: Int?,
    )

    fun selectIndex(candidates: List<Candidate>, myUid: Int): Int? {
        val owned = mutableListOf<Int>()
        candidates.forEachIndexed { index, candidate ->
            val hasVpn = candidate.hasVpnTransport ?: return null
            if (!hasVpn) return@forEachIndexed
            val owner = candidate.ownerUid ?: return null
            if (owner == myUid) owned += index
        }
        return owned.singleOrNull()
    }
}
