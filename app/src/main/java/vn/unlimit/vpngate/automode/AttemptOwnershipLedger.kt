package vn.unlimit.vpngate.automode

/**
 * Small, synchronized ownership model for one Auto Mode adapter.
 *
 * The three identities are deliberately independent:
 * - activeAttemptKey authorizes new preparation/launch work;
 * - armedAttemptKey owns the current state watcher/waiter;
 * - engineAttemptKey identifies the service session that actually owns the VPN.
 *
 * In particular, making B active does not imply that B already owns the engine:
 * a late cleanup for A must still be allowed to release A until B is admitted.
 *
 * This class is the concurrency-safe state primitive. Callers must still perform
 * service-side owner-token compare-and-stop checks when dispatching teardown.
 */
internal class AttemptOwnershipLedger {
    data class Snapshot(
        val activeAttemptKey: Long?,
        val armedAttemptKey: Long?,
        val engineAttemptKey: Long?,
    )

    private var activeAttemptKey: Long? = null
    private var armedAttemptKey: Long? = null
    private var engineAttemptKey: Long? = null

    @Synchronized
    fun beginAttempt(attemptKey: Long): Boolean {
        require(attemptKey > 0L) { "attemptKey must be positive" }
        activeAttemptKey = attemptKey
        return true
    }

    @Synchronized
    fun isActive(attemptKey: Long): Boolean =
        activeAttemptKey == attemptKey

    /** Arms a watcher only while this attempt is still authorized to run. */
    @Synchronized
    fun armWatcher(attemptKey: Long): Boolean {
        if (activeAttemptKey != attemptKey) return false
        armedAttemptKey = attemptKey
        return true
    }

    /** Claims the engine only after the service has accepted this attempt. */
    @Synchronized
    fun claimEngine(attemptKey: Long): Boolean {
        if (activeAttemptKey != attemptKey) return false
        engineAttemptKey = attemptKey
        return true
    }

    /** A stale waiter may never disarm the replacement attempt's watcher. */
    @Synchronized
    fun disarmWatcher(attemptKey: Long): Boolean {
        if (armedAttemptKey != attemptKey) return false
        armedAttemptKey = null
        return true
    }

    /** Engine ownership is independent of which attempt is currently active. */
    @Synchronized
    fun ownsEngine(attemptKey: Long): Boolean =
        engineAttemptKey == attemptKey

    /** Clear ownership only after teardown of this exact engine owner is confirmed. */
    @Synchronized
    fun completeEngineTeardown(attemptKey: Long): Boolean {
        if (engineAttemptKey != attemptKey) return false
        engineAttemptKey = null
        return true
    }

    /** Invalidate preparation/launch rights without disturbing a newer attempt. */
    @Synchronized
    fun invalidateAttempt(attemptKey: Long): Boolean {
        if (activeAttemptKey != attemptKey) return false
        activeAttemptKey = null
        return true
    }

    /**
     * Global user stop invalidates active preparation and the watcher, but keeps
     * the engine owner in the returned snapshot so the caller can stop that exact
     * service session using its existing service-side owner-token guard.
     */
    @Synchronized
    fun invalidateAllForGlobalStop(): Snapshot {
        val before = snapshotLocked()
        activeAttemptKey = null
        armedAttemptKey = null
        return before
    }

    @Synchronized
    fun snapshot(): Snapshot = snapshotLocked()

    private fun snapshotLocked() = Snapshot(
        activeAttemptKey = activeAttemptKey,
        armedAttemptKey = armedAttemptKey,
        engineAttemptKey = engineAttemptKey,
    )
}
