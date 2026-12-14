package vn.unlimit.softether.engine

/**
 * Process-wide native ownership contract for the isolated official runtime.
 * Implementations must acquire before callback installation/native entry and
 * release only after native workers have joined and callback gates are cleared.
 */
internal interface OfficialSoftEtherProcessLease {
    fun acquire(): Boolean
    fun markNativeEntered()
    fun markConnected()
    fun markTeardownRequested()
    fun confirmTeardown(): Boolean
}
