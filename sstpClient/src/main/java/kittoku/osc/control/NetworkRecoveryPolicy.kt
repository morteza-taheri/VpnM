package kittoku.osc.control

/** True only for the active physical network after the tunnel has been established. */
internal fun shouldRecoverSstpAfterNetworkChange(
    matchesSelectedNetwork: Boolean,
    wasConnected: Boolean,
    recoveryAlreadyPending: Boolean,
): Boolean = matchesSelectedNetwork && wasConnected && !recoveryAlreadyPending

/** Rejects a delayed Android network callback after the owning SSTP session changed. */
internal fun isCurrentSstpNetworkEvent(callbackGeneration: Int, currentGeneration: Int): Boolean =
    callbackGeneration == currentGeneration
