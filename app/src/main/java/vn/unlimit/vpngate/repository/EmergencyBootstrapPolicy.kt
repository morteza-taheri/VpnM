package vn.unlimit.vpngate.repository

/**
 * Pure policy for the emergency server-list bootstrap.
 *
 * Emergency URLs are eligible only when neither the persisted VPN Gate list
 * nor the enabled manual-server list contains a usable local entry.
 */
internal object EmergencyBootstrapPolicy {
    fun shouldFetch(
        storedServerCount: Int,
        enabledManualServerCount: Int,
    ): Boolean = storedServerCount == 0 && enabledManualServerCount == 0
}
