package vn.unlimit.vpngate.repository

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * REQ-RETENTION-003 (v1.0.71) — the manual-server quota boundary.
 *
 * ## Why this is a separate collaborator
 *
 * The app has **two** user-supplied server surfaces:
 *
 *  1. the `manual_server` Room table (`ManualServerStore`), written by the
 *     manual-add form;
 *  2. the imported-CSV JSON file (`ManualImportStore`), written by the
 *     paste/file import.
 *
 * Both are "manually added servers" and both occupy slots in the server list,
 * so one quota has to cover both. Neither store can see the other's rows, so
 * the count is injected rather than owned: production passes a supplier that
 * reads both surfaces ([productionManualServerRecordCount]); a test passes a
 * fake.
 *
 * ## Atomicity
 *
 * The check and the write run inside one [Mutex] **shared by every instance**
 * (see [lock]), so two concurrent additions — from the same store or from the
 * two different stores — cannot both observe "one slot free" and both take it.
 * The quota is therefore enforced at the persistence boundary, not by
 * disabling a button.
 *
 * A write that is a *duplicate* (`requested == 0`) is never rejected: editing
 * an existing entry does not consume a new slot, so it must still work when the
 * quota is full. That is also what keeps the over-cap recovery path usable
 * (REQ-RETENTION-007: a user whose data already exceeds the quota can still
 * edit and delete, they just cannot add).
 */
class ManualServerAdmission(
    /** Optional fixed quota for isolated tests; production resolves it dynamically. */
    quota: Int? = null,
    /** Optional fixed capacity for isolated tests; production resolves it dynamically. */
    totalCapacity: Int? = null,
    /** Authoritative persisted count of user-supplied records (both surfaces). */
    private val count: suspend () -> Int,
) {
    private val quotaOverride = quota
    private val totalCapacityOverride = totalCapacity

    /** Re-read the setting so a runtime capacity change is effective immediately. */
    val quota: Int get() = quotaOverride ?: ServerListCap.manualQuota()

    /** Capacity snapshot corresponding to [quota]. */
    val totalCapacity: Int get() = totalCapacityOverride ?: ServerListCap.current()

    /**
     * Runs [write] with the number of **new** records it may add.
     *
     * [requested] is evaluated **inside** the critical section because it
     * depends on the persisted state (a re-submitted host is a duplicate, not a
     * new record) — computing it outside would reintroduce the race this class
     * exists to close.
     *
     * [write] always runs, even when the allowance is 0: a full quota must not
     * stop an operation that takes no slot (editing an existing record, or the
     * update half of an import). It is the write's job to skip the new records
     * it was not granted — see [allowance] — and to report what it did.
     *
     * @param requested how many *new* records this operation would add; 0 for a
     *   pure update of existing records.
     * @param write the persistence call, receiving how many new records it is
     *   allowed to add ([allowance]).
     */
    suspend fun <T> admit(
        requested: suspend () -> Int,
        write: suspend (allowance: Int) -> T,
    ): Admitted<T> = lock.withLock {
        // Snapshot both settings once so a concurrent Settings change cannot
        // make this one admission use two different quota values.
        val capacityAtStart = totalCapacity
        val quotaAtStart = quotaOverride ?: manualServerQuota(capacityAtStart)
        // If the combined persisted count cannot be read, fail closed: treat
        // the quota as full. Updates (requested == 0) still run, but no new
        // record is admitted on an unknown count.
        val current = runCatching { count() }.getOrElse { quotaAtStart }.coerceAtLeast(0)
        val remaining = (quotaAtStart - current).coerceAtLeast(0)
        val want = runCatching { requested() }.getOrDefault(0).coerceAtLeast(0)

        val allowance = if (want == 0) 0 else minOf(want, remaining)
        val value = write(allowance)
        Admitted(
            value = value,
            manualCount = current + allowance,
            quotaBlocked = want > allowance,
            quota = quotaAtStart,
            totalCapacity = capacityAtStart,
        )
    }

    /** Outcome of [admit]. */
    data class Admitted<out T>(
        /** Whatever [admit]'s write block returned. */
        val value: T,
        /** The persisted count of user-supplied records after the write. */
        val manualCount: Int,
        /** True when at least one requested new record was refused. */
        val quotaBlocked: Boolean,
        /** Quota snapshot used for this admission. */
        val quota: Int,
        /** Total-capacity snapshot used for this admission. */
        val totalCapacity: Int,
    )

    companion object {
        /**
         * Process-wide critical section.
         *
         * Deliberately shared by every instance: the two stores construct their
         * own `ManualServerStore` / `ManualImportStore` per call, so an
         * instance-level lock would serialize nothing and two surfaces could
         * still both pass the check. The critical section is a single indexed
         * count plus one insert, so serializing all manual writes costs
         * nothing the user can observe.
         */
        private val lock = Mutex()
    }
}

/**
 * REQ-RETENTION-003 — the outcome of one manual-server write.
 *
 * [Stored.updated] distinguishes "a new record took a slot" from "an existing
 * record was edited", which is what lets a caller explain the result without
 * guessing. [QuotaReached] carries the numbers the user needs to act on
 * (REQ-RETENTION-004) so the message is built from real state rather than a
 * second, drifting query.
 */
sealed interface AddOutcome {
    /** Persisted. [updated] is true when an existing record was edited in place. */
    data class Stored(val updated: Boolean) : AddOutcome

    /** The input is not a dialable server; nothing was written. */
    object InvalidInput : AddOutcome

    /** The manual quota is full; nothing was written. */
    data class QuotaReached(
        val manualCount: Int,
        val quota: Int,
        val totalCapacity: Int,
    ) : AddOutcome
}

/**
 * The single production admission instance.
 *
 * Shared so every caller serializes on the same lock. Production reads the
 * current capacity setting for each admission, so changing the setting takes
 * effect without rebuilding this process-wide instance. Tests construct their
 * own instance with a fake count and (when useful) a fixed smaller quota.
 */
private val productionAdmission: ManualServerAdmission by lazy {
    ManualServerAdmission(count = ::productionManualServerRecordCount)
}

/** The production admission, wired to the real persisted count. */
internal fun productionManualServerAdmission(): ManualServerAdmission = productionAdmission

/**
 * Authoritative persisted count of user-supplied records across **both**
 * surfaces: `manual_server` rows (enabled or not — a disabled row is still a
 * record the user created) plus imported CSV rows.
 *
 * Storage read failures are allowed to propagate to [ManualServerAdmission.admit],
 * which treats an unknown combined count as a full quota. That fails closed for
 * new records while preserving duplicate edits and updates.
 */
internal suspend fun productionManualServerRecordCount(): Int {
    val app = vn.unlimit.vpngate.App.instance
        ?: error("Application is not initialized; manual quota count is unavailable")
    val room = app.manualServerDao?.listAll()?.size
        ?: error("Manual-server database is unavailable; refusing quota admission")
    val imported = app.manualImportStore?.countForAdmission()
        ?: error("Manual-import store is unavailable; refusing quota admission")
    return room + imported
}
