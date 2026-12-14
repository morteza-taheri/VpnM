package vn.unlimit.softether

import vn.unlimit.softether.contract.OfficialSoftEtherProcessLease

/**
 * Bridges the isolated official lifecycle coordinator to the same process-wide
 * registry used by the legacy SoftEther engine. It deliberately uses
 * tryAcquireStrict(): legacy timeout recovery must never reclaim an official owner.
 */
internal class NativeLifetimeRegistryOfficialProcessLease(
    private val registry: NativeLifetimeRegistry = NativeLifetimeRegistry.process
) : OfficialSoftEtherProcessLease {
    private val lock = Any()
    private var lease: NativeLifetimeRegistry.Lease? = null

    override fun acquire(): Boolean = synchronized(lock) {
        if (lease != null) return@synchronized false
        val acquired = registry.tryAcquireStrict() ?: return@synchronized false
        lease = acquired
        true
    }

    override fun markNativeEntered() = withLease { registry.markNativeEntered(it) }

    override fun markConnected() = withLease { registry.markConnected(it) }

    override fun markTeardownRequested() = withLease { registry.markTeardownRequested(it) }

    override fun confirmTeardown(): Boolean = synchronized(lock) {
        val current = lease ?: return@synchronized false
        if (!registry.confirmTeardown(current)) return@synchronized false
        lease = null
        true
    }

    private inline fun withLease(action: (NativeLifetimeRegistry.Lease) -> Unit) {
        synchronized(lock) {
            val current = checkNotNull(lease) {
                "Official SoftEther process lease has not been acquired or was already released"
            }
            action(current)
        }
    }
}
