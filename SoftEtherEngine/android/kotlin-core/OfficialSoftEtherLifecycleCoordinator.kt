package vn.unlimit.softether.engine

import vn.unlimit.softether.contract.OfficialSoftEtherProcessLease

/**
 * Platform-neutral lifecycle owner for the isolated official SoftEther adapter.
 *
 * Implementations must make stopAndJoinNativeWorkers() idempotent and return
 * true only after every Cedar/Mayaqua worker capable of socket or DNS callbacks
 * has exited. Callback clear methods are lifetime barriers, not stop methods.
 *
 * This coordinator is deliberately not wired into the production service.
 */
internal interface OfficialSoftEtherLifecycleOperations {
    /**
     * Load the JNI library and verify the official hamcore asset before the
     * first native method call (callback install or runtime initialization).
     * Must be idempotent; false aborts the start before any callback is installed.
     */
    fun prepareNativeRuntime(): Boolean

    /** Install the socket callback before any native worker can be started. */
    fun installSocketProtection(): Boolean

    /** Install the network-scoped DNS callback before native session startup. */
    fun installDnsResolver(): Boolean

    /** May partially start native workers even when it returns false. */
    fun startNativeSession(): Boolean

    /** Stop the session and join ALL callback-capable native workers. */
    fun stopAndJoinNativeWorkers(): Boolean

    /** Release the service-owned TUN only after native workers have joined. */
    fun releaseTunDescriptor(): Boolean = true

    /** Clear DNS callback and release its JNI/Kotlin resolver ownership. */
    fun clearDnsResolver(): Boolean

    /** Clear socket callback and release its JNI/service ownership. */
    fun clearSocketProtection(): Boolean

    /** Release process-global Cedar/Mayaqua only after workers and callback gates are gone. */
    fun releaseNativeRuntime(): Boolean
}

internal enum class OfficialSoftEtherLifecycleState {
    NEW,
    STARTING,
    RUNNING,
    STOPPING,
    STOPPED,
    FAILED,
    FAILED_RETAINED
}

/**
 * Serializes start/stop and enforces callback lifetime ordering.
 *
 * If native workers cannot be proven stopped, or either callback gate cannot
 * be cleared, the coordinator retains the remaining callback registrations
 * and their backing objects. It never trades a leak for a possible use-after-free.
 */
internal class OfficialSoftEtherLifecycleCoordinator(
    private val operations: OfficialSoftEtherLifecycleOperations,
    private val processLease: OfficialSoftEtherProcessLease
) {
    private val lock = Any()

    @Volatile
    var state: OfficialSoftEtherLifecycleState = OfficialSoftEtherLifecycleState.NEW
        private set

    private var socketInstalled = false
    private var dnsInstalled = false
    private var nativeStartAttempted = false
    private var nativeRuntimeReleasePending = false
    private var tunReleasePending = false
    private var processLeaseHeld = false
    private var teardownMarked = false

    fun start(): Boolean = synchronized(lock) {
        // FAILED means the previous attempt completed cleanup successfully.
        // FAILED_RETAINED is deliberately excluded: unresolved native workers or
        // callback ownership must never be overlapped by a new session.
        if (state != OfficialSoftEtherLifecycleState.NEW &&
            state != OfficialSoftEtherLifecycleState.FAILED
        ) return@synchronized false
        if (socketInstalled || dnsInstalled || nativeStartAttempted) {
            state = OfficialSoftEtherLifecycleState.FAILED_RETAINED
            return@synchronized false
        }
        state = OfficialSoftEtherLifecycleState.STARTING

        // Reserve process-wide Cedar/Mayaqua ownership before installing callbacks
        // or entering JNI. A legacy owner or another official owner blocks admission.
        if (!safe { processLease.acquire() }) {
            state = OfficialSoftEtherLifecycleState.FAILED
            return@synchronized false
        }
        processLeaseHeld = true

        // The JNI library must be loaded and the hamcore asset verified before
        // installSocketProtection()/installDnsResolver() make their first JNI
        // calls. A preparation failure is clean: no callback was installed.
        if (!safe { operations.prepareNativeRuntime() }) {
            state = if (releaseLeaseAfterCleanFailure()) {
                OfficialSoftEtherLifecycleState.FAILED
            } else {
                OfficialSoftEtherLifecycleState.FAILED_RETAINED
            }
            return@synchronized false
        }

        if (!safe { operations.installSocketProtection() }) {
            state = if (releaseLeaseAfterCleanFailure()) {
                OfficialSoftEtherLifecycleState.FAILED
            } else {
                OfficialSoftEtherLifecycleState.FAILED_RETAINED
            }
            return@synchronized false
        }
        socketInstalled = true

        if (!safe { operations.installDnsResolver() }) {
            state = if (clearCallbacksAfterWorkersStopped() && releaseProcessLease()) {
                OfficialSoftEtherLifecycleState.FAILED
            } else {
                OfficialSoftEtherLifecycleState.FAILED_RETAINED
            }
            return@synchronized false
        }
        dnsInstalled = true

        if (!safe { processLease.markNativeEntered(); true }) {
            state = if (releaseLeaseAfterCleanFailure()) {
                OfficialSoftEtherLifecycleState.FAILED
            } else {
                OfficialSoftEtherLifecycleState.FAILED_RETAINED
            }
            return@synchronized false
        }
        // Initialization may partially enter Cedar/Mayaqua even if start returns false
        // or throws. Require an explicit runtime-release barrier during cleanup.
        nativeRuntimeReleasePending = true
        nativeStartAttempted = true
        tunReleasePending = true
        if (!safe { operations.startNativeSession() }) {
            safe { processLease.markTeardownRequested(); teardownMarked = true; true }
            state = OfficialSoftEtherLifecycleState.STOPPING
            state = if (stopJoinAndClear() && releaseProcessLease()) {
                OfficialSoftEtherLifecycleState.FAILED
            } else {
                OfficialSoftEtherLifecycleState.FAILED_RETAINED
            }
            return@synchronized false
        }

        if (!safe { processLease.markConnected(); true }) {
            safe { processLease.markTeardownRequested(); teardownMarked = true; true }
            state = OfficialSoftEtherLifecycleState.STOPPING
            state = if (stopJoinAndClear() && releaseProcessLease()) {
                OfficialSoftEtherLifecycleState.FAILED
            } else {
                OfficialSoftEtherLifecycleState.FAILED_RETAINED
            }
            return@synchronized false
        }
        state = OfficialSoftEtherLifecycleState.RUNNING
        true
    }

    /**
     * Safe to retry after FAILED_RETAINED. The operations' stop/join and clear
     * methods must therefore be idempotent.
     */
    fun stop(): Boolean = synchronized(lock) {
        when (state) {
            OfficialSoftEtherLifecycleState.NEW -> {
                state = OfficialSoftEtherLifecycleState.STOPPED
                return@synchronized true
            }
            OfficialSoftEtherLifecycleState.STOPPED,
            OfficialSoftEtherLifecycleState.FAILED -> return@synchronized true
            OfficialSoftEtherLifecycleState.RUNNING,
            OfficialSoftEtherLifecycleState.FAILED_RETAINED -> Unit
            OfficialSoftEtherLifecycleState.STARTING,
            OfficialSoftEtherLifecycleState.STOPPING -> return@synchronized false
        }

        state = OfficialSoftEtherLifecycleState.STOPPING
        if (processLeaseHeld && !teardownMarked) {
            if (!safe { processLease.markTeardownRequested(); true }) {
                state = OfficialSoftEtherLifecycleState.FAILED_RETAINED
                return@synchronized false
            }
            teardownMarked = true
        }
        if (nativeStartAttempted) {
            if (!safe { operations.stopAndJoinNativeWorkers() }) {
                state = OfficialSoftEtherLifecycleState.FAILED_RETAINED
                return@synchronized false
            }
            nativeStartAttempted = false
        }

        if (!releaseTunAfterWorkersStopped() ||
            !clearCallbacksAfterWorkersStopped() || !releaseNativeRuntime()
        ) {
            state = OfficialSoftEtherLifecycleState.FAILED_RETAINED
            return@synchronized false
        }

        if (!releaseProcessLease()) {
            state = OfficialSoftEtherLifecycleState.FAILED_RETAINED
            return@synchronized false
        }
        state = OfficialSoftEtherLifecycleState.STOPPED
        true
    }

    private fun releaseLeaseAfterCleanFailure(): Boolean =
        clearCallbacksAfterWorkersStopped() && releaseNativeRuntime() && releaseProcessLease()

    /** Release the borrowed native TUN only after confirmed worker join. */
    private fun releaseTunAfterWorkersStopped(): Boolean {
        if (!tunReleasePending) return true
        if (!safe { operations.releaseTunDescriptor() }) return false
        tunReleasePending = false
        return true
    }

    /** Must run after all callback gates have cleared; false retains the strict lease. */
    private fun releaseNativeRuntime(): Boolean {
        if (!nativeRuntimeReleasePending) return true
        if (!safe { operations.releaseNativeRuntime() }) return false
        nativeRuntimeReleasePending = false
        return true
    }

    private fun releaseProcessLease(): Boolean {
        if (!processLeaseHeld) return true
        if (!safe { processLease.confirmTeardown() }) return false
        processLeaseHeld = false
        teardownMarked = false
        return true
    }

    private fun stopJoinAndClear(): Boolean {
        if (nativeStartAttempted) {
            if (!safe { operations.stopAndJoinNativeWorkers() }) return false
            nativeStartAttempted = false
        }
        return releaseTunAfterWorkersStopped() &&
            clearCallbacksAfterWorkersStopped() &&
            releaseNativeRuntime()
    }

    /** Caller must have stopped/joined native workers before reaching here. */
    private fun clearCallbacksAfterWorkersStopped(): Boolean {
        if (dnsInstalled) {
            if (!safe { operations.clearDnsResolver() }) return false
            dnsInstalled = false
        }
        if (socketInstalled) {
            if (!safe { operations.clearSocketProtection() }) return false
            socketInstalled = false
        }
        return true
    }

    private inline fun safe(action: () -> Boolean): Boolean =
        try { action() } catch (_: Throwable) { false }
}
