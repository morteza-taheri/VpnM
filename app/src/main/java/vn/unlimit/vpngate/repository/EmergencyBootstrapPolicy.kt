package vn.unlimit.vpngate.repository

/**
 * Pure policy for the emergency server-list bootstrap.
 *
 * Emergency URLs are eligible only when the persisted VPN Gate list, enabled
 * legacy manual-server rows, and imported manual-server rows are all empty.
 */
internal object EmergencyBootstrapPolicy {
    fun shouldFetch(
        storedServerCount: Int,
        enabledManualServerCount: Int,
        importedManualServerCount: Int = 0,
    ): Boolean = storedServerCount == 0 &&
        enabledManualServerCount == 0 &&
        importedManualServerCount == 0
}
