package vn.unlimit.vpngate.automode

/**
 * Adapter-side ownership model. Controller attempt keys and service owner tokens are
 * separate identities. Multiple owners may coexist in one engine slot during replacement:
 * an old session can still be tearing down while its replacement is dispatched.
 *
 * The VPN service remains authoritative for native/TUN resources and must independently
 * compare the exact service owner token on stop.
 */
internal class AttemptOwnershipLedger {
    enum class EngineSlot { SOFTETHER, SSTP, OPENVPN }
    enum class LifecyclePhase { DISPATCHED, ACCEPTED, TEARING_DOWN, RETIRED }

    data class EngineOwnerRecord(
        val controllerAttemptKey: Long,
        val slot: EngineSlot,
        val protocol: String,
        val serviceOwnerToken: String,
        val phase: LifecyclePhase,
        val revision: Long,
    )

    data class Snapshot(
        val activeAttemptKey: Long?,
        val armedAttemptKey: Long?,
        val engineOwners: Map<EngineSlot, List<EngineOwnerRecord>>,
    )

    private var activeAttemptKey: Long? = null
    private var highestAttemptKey = 0L
    private var armedAttemptKey: Long? = null
    private var revision = 0L
    private val engineOwners = mutableMapOf<EngineSlot, MutableList<EngineOwnerRecord>>()

    @Synchronized
    fun beginAttempt(attemptKey: Long): Boolean {
        require(attemptKey > 0L) { "attemptKey must be positive" }
        if (attemptKey <= highestAttemptKey) return false
        highestAttemptKey = attemptKey
        activeAttemptKey = attemptKey
        return true
    }

    @Synchronized fun isActive(attemptKey: Long) = activeAttemptKey == attemptKey

    @Synchronized
    fun armWatcher(attemptKey: Long): Boolean {
        if (activeAttemptKey != attemptKey) return false
        armedAttemptKey = attemptKey
        return true
    }

    @Synchronized
    fun dispatchEngine(slot: EngineSlot, attemptKey: Long, protocol: String, serviceOwnerToken: String): Boolean {
        if (activeAttemptKey != attemptKey || protocol.isBlank() || serviceOwnerToken.isBlank()) return false
        val owners = engineOwners.getOrPut(slot) { mutableListOf() }
        val old = owners.firstOrNull { it.serviceOwnerToken == serviceOwnerToken }
        if (old != null) {
            return old.controllerAttemptKey == attemptKey && old.protocol == protocol &&
                old.phase == LifecyclePhase.DISPATCHED
        }
        owners.removeAll { it.phase == LifecyclePhase.RETIRED }
        owners += EngineOwnerRecord(attemptKey, slot, protocol, serviceOwnerToken, LifecyclePhase.DISPATCHED, ++revision)
        return true
    }

    @Synchronized
    fun acceptEngineReceipt(slot: EngineSlot, attemptKey: Long, protocol: String, serviceOwnerToken: String): Boolean {
        if (activeAttemptKey != attemptKey) return false
        return update(slot, attemptKey, protocol, serviceOwnerToken) { current ->
            when (current.phase) {
                LifecyclePhase.DISPATCHED -> current.copy(phase = LifecyclePhase.ACCEPTED, revision = ++revision)
                LifecyclePhase.ACCEPTED -> current
                LifecyclePhase.TEARING_DOWN, LifecyclePhase.RETIRED -> null
            }
        }
    }

    @Synchronized
    fun markEngineTeardown(slot: EngineSlot, attemptKey: Long, serviceOwnerToken: String): Boolean =
        update(slot, attemptKey, null, serviceOwnerToken) { current ->
            when (current.phase) {
                LifecyclePhase.DISPATCHED, LifecyclePhase.ACCEPTED ->
                    current.copy(phase = LifecyclePhase.TEARING_DOWN, revision = ++revision)
                LifecyclePhase.TEARING_DOWN -> current
                LifecyclePhase.RETIRED -> null
            }
        }

    @Synchronized
    fun completeEngineTeardown(slot: EngineSlot, attemptKey: Long, serviceOwnerToken: String): Boolean =
        update(slot, attemptKey, null, serviceOwnerToken) { current ->
            when (current.phase) {
                LifecyclePhase.DISPATCHED, LifecyclePhase.ACCEPTED, LifecyclePhase.TEARING_DOWN ->
                    current.copy(phase = LifecyclePhase.RETIRED, revision = ++revision)
                LifecyclePhase.RETIRED -> current
            }
        }

    @Synchronized
    fun ownsEngine(slot: EngineSlot, attemptKey: Long, serviceOwnerToken: String): Boolean =
        engineOwners[slot].orEmpty().any {
            it.controllerAttemptKey == attemptKey && it.serviceOwnerToken == serviceOwnerToken &&
                (it.phase == LifecyclePhase.ACCEPTED || it.phase == LifecyclePhase.TEARING_DOWN)
        }

    @Synchronized
    fun disarmWatcher(attemptKey: Long): Boolean {
        if (armedAttemptKey != attemptKey) return false
        armedAttemptKey = null
        return true
    }

    @Synchronized
    fun invalidateAttempt(attemptKey: Long): Boolean {
        if (activeAttemptKey != attemptKey) return false
        activeAttemptKey = null
        return true
    }

    @Synchronized
    fun invalidateAllForGlobalStop(): Snapshot {
        val before = snapshotLocked()
        activeAttemptKey = null
        armedAttemptKey = null
        return before
    }

    @Synchronized fun snapshot(): Snapshot = snapshotLocked()

    private fun update(
        slot: EngineSlot,
        attemptKey: Long,
        protocol: String?,
        serviceOwnerToken: String,
        transform: (EngineOwnerRecord) -> EngineOwnerRecord?,
    ): Boolean {
        val owners = engineOwners[slot] ?: return false
        val index = owners.indexOfFirst {
            it.controllerAttemptKey == attemptKey && it.serviceOwnerToken == serviceOwnerToken &&
                (protocol == null || it.protocol == protocol)
        }
        if (index < 0) return false
        val changed = transform(owners[index]) ?: return false
        owners[index] = changed
        if (changed.phase == LifecyclePhase.RETIRED) {
            owners.removeAll { it !== changed && it.phase == LifecyclePhase.RETIRED }
        }
        return true
    }

    private fun snapshotLocked() = Snapshot(
        activeAttemptKey,
        armedAttemptKey,
        engineOwners.mapValues { (_, owners) -> owners.toList() },
    )
}
