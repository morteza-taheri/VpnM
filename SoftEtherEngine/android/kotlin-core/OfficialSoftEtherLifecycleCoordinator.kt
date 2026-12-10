package vn.unlimit.softether.engine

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
    /** Install the socket callback before any native worker can be started. */
    fun installSocketProtection(): Boolean

    /** Install the network-scoped DNS callback before native session startup. */
    fun installDnsResolver(): Boolean

    /** May partially start native workers even when it returns false. */
    fun startNativeSession(): Boolean

    /** Stop the session and join ALL callback-capable native workers. */
    fun stopAndJoinNativeWorkers(): Boolean

    /** Clear DNS callback and release its JNI/Kotlin resolver ownership. */
    fun clearDnsResolver(): Boolean

    /** Clear socket callback and release its JNI/service ownership. */
    fun clearSocketProtection(): Boolean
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
    private val operations: OfficialSoftEtherLifecycleOperations
) {
    private val lock = Any()

    @Volatile
    var state: OfficialSoftEtherLifecycleState = OfficialSoftEtherLifecycleState.NEW
        private set

    private var socketInstalled = false
    private var dnsInstalled = false
    private var nativeStartAttempted = false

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

        if (!safe { operations.installSocketProtection() }) {
            state = OfficialSoftEtherLifecycleState.FAILED
            return@synchronized false
        }
        socketInstalled = true

        if (!safe { operations.installDnsResolver() }) {
            state = if (clearCallbacksAfterWorkersStopped()) {
                OfficialSoftEtherLifecycleState.FAILED
            } else {
                OfficialSoftEtherLifecycleState.FAILED_RETAINED
            }
            return@synchronized false
        }
        dnsInstalled = true

        nativeStartAttempted = true
        if (!safe { operations.startNativeSession() }) {
            state = OfficialSoftEtherLifecycleState.STOPPING
            state = if (stopJoinAndClear()) {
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
        if (nativeStartAttempted) {
            if (!safe { operations.stopAndJoinNativeWorkers() }) {
                state = OfficialSoftEtherLifecycleState.FAILED_RETAINED
                return@synchronized false
            }
            nativeStartAttempted = false
        }

        if (!clearCallbacksAfterWorkersStopped()) {
            state = OfficialSoftEtherLifecycleState.FAILED_RETAINED
            return@synchronized false
        }

        state = OfficialSoftEtherLifecycleState.STOPPED
        true
    }

    private fun stopJoinAndClear(): Boolean {
        if (nativeStartAttempted) {
            if (!safe { operations.stopAndJoinNativeWorkers() }) return false
            nativeStartAttempted = false
        }
        return clearCallbacksAfterWorkersStopped()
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
