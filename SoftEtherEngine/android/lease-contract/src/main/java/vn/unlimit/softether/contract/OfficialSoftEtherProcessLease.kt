package vn.unlimit.softether.contract

/**
 * Shared process-wide ownership contract for the isolated official SoftEther runtime.
 *
 * Implementations must reserve the same process-wide native slot used by the
 * legacy engine before callback installation or native entry. Ownership may be
 * released only after native workers have joined and callback gates are cleared.
 */
interface OfficialSoftEtherProcessLease {
    fun acquire(): Boolean
    fun markNativeEntered()
    fun markConnected()
    fun markTeardownRequested()
    fun confirmTeardown(): Boolean
}
