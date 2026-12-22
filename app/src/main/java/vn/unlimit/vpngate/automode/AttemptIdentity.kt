package vn.unlimit.vpngate.automode

/**
 * Exact identity gate shared by Auto Mode's passive watcher and attempt-adoption
 * paths. Protocol equality alone is insufficient: reconnects can replace an
 * attempt while keeping the same protocol.
 */
internal object AttemptIdentity {
    fun matches(
        activeAttemptKey: Long?,
        activeProtocol: AutoModeProtocol?,
        expectedAttemptKey: Long,
        expectedProtocol: AutoModeProtocol,
    ): Boolean =
        activeAttemptKey == expectedAttemptKey && activeProtocol == expectedProtocol
}
