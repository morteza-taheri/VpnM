package kittoku.osc.control

/** True only for the active physical network after the tunnel has been established. */
internal fun shouldRecoverSstpAfterNetworkChange(
    matchesSelectedNetwork: Boolean,
    wasConnected: Boolean,
    recoveryAlreadyPending: Boolean,
): Boolean = matchesSelectedNetwork && wasConnected && !recoveryAlreadyPending
