package vn.unlimit.softether

/**
 * Runtime diagnostics reported for the active SoftEther session.
 *
 * Nullable native fields remain `null` whenever the underlying engine does not
 * expose that metric — the UI never fabricates placeholder values for them.
 */
data class SoftEtherRuntimeTelemetry(
    val udpAccelActive: Boolean? = null,
    val activeConnections: Int? = null,
    val requestedConnections: Int = 0,
    val fullDuplexApplied: Boolean? = null,
    val effectiveMtu: Int = 0,
    val udpAccelPolicyName: String = "",
    val engineName: String = "",
)
