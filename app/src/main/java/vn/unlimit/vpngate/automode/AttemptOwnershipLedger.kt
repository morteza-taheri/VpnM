package vn.unlimit.vpngate.automode

/**
 * Synchronized ownership model for one Auto Mode adapter.
 *
 * The three identities are deliberately independent:
 * - activeAttemptKey authorizes new preparation/launch work;
 * - armedAttemptKey owns the single shared state watcher/waiter;
 * - engine owners identify accepted service sessions independently per engine.
 *
 * Engine ownership is a map, not one scalar: a stale SoftEther service and a
 * replacement OpenVPN service can coexist during a teardown race. A single
 * engineAttemptKey would erase that distinction and make cross-engine cleanup
 * impossible to model safely.
 *
 * Service-side owner-token compare-before-stop checks remain authoritative.
 */
internal class AttemptOwnershipLedger {
    enum class EngineSlot {
        SOFTETHER,
        SSTP,
        OPENVPN,
    }

    data class Snapshot(
        val activeAttemptKey: Long?,
        val armedAttemptKey: Long?,
        val engineOwners: Map<EngineSlot, Long>,
    )

    private var activeAttemptKey: Long? = null
    private var armedAttemptKey: Long? = null
    private val engineOwners = mutableMapOf<EngineSlot, Long>()

    @Synchronized
    fun beginAttempt(attemptKey: Long): Boolean {
        require(attemptKey > 0L) { "attemptKey must be positive" }
        activeAttemptKey = attemptKey
        return true
    }

    @Synchronized
    fun isActive(attemptKey: Long): Boolean = activeAttemptKey == attemptKey

    @Synchronized
    fun armWatcher(attemptKey: Long): Boolean {
        if (activeAttemptKey != attemptKey) return false
        armedAttemptKey = attemptKey
        return true
    }

    /** Claim only after the matching service has accepted the session owner token. */
    @Synchronized
    fun claimEngine(slot: EngineSlot, attemptKey: Long): Boolean {
        if (activeAttemptKey != attemptKey) return false
        engineOwners[slot] = attemptKey
        return true
    }

    @Synchronized
    fun disarmWatcher(attemptKey: Long): Boolean {
        if (armedAttemptKey != attemptKey) return false
        armedAttemptKey = null
        return true
    }

    @Synchronized
    fun ownsEngine(slot: EngineSlot, attemptKey: Long): Boolean =
        engineOwners[slot] == attemptKey

    /** Clear only after teardown of this exact engine owner has been confirmed. */
    @Synchronized
    fun completeEngineTeardown(slot: EngineSlot, attemptKey: Long): Boolean {
        if (engineOwners[slot] != attemptKey) return false
        engineOwners.remove(slot)
        return true
    }

    @Synchronized
    fun invalidateAttempt(attemptKey: Long): Boolean {
        if (activeAttemptKey != attemptKey) return false
        activeAttemptKey = null
        return true
    }

    /**
     * Global user stop invalidates active preparation and the watcher, but keeps
     * all engine owners in the returned snapshot for owner-checked teardown.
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
        engineOwners = engineOwners.toMap(),
    )
}
