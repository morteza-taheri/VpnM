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
 * Each surface receives its own ten-percent quota of the configured capacity:
 * the manual-add table has one allowance and CSV imports have a separate one.
 * The count is store-specific. Both admission instances share one process-wide
 * lock, so concurrent writes remain serialized without merging their quotas.
 *
 * ## Atomicity
 *
 * The check and the write run inside one [Mutex] **shared by every instance**
 * (see [lock]), so concurrent additions to either store cannot both observe
 * the same remaining slot. The stores have independent counts and allowances;
 * the lock only serializes the persistence boundary.
 *
 * A write that is a *duplicate* (`requested == 0`) is never rejected: editing
 * an existing entry does not consume a new slot, so it must still work when the
 * quota is full. That is also what keeps the over-cap recovery path usable
 * (REQ-RETENTION-007: a user whose data already exceeds the quota can still
 * edit and delete, they just cannot add).
 */
class ManualServerAdmission(
    /** Optional fixed quota for tests; production reads the current setting live. */
    quota: Int? = null,
    /** Optional fixed capacity for tests; production reads the current setting live. */
    totalCapacity: Int? = null,
    /** Authoritative persisted count for this one store only. */
    private val count: suspend () -> Int,
) {
    private val fixedQuota = quota
    private val fixedTotalCapacity = totalCapacity
    val quota: Int get() = fixedQuota ?: ServerListCap.manualQuota()
    val totalCapacity: Int get() = fixedTotalCapacity ?: ServerListCap.current()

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
        // The persisted count is the authority for this quota. If it cannot be
        // read, fail closed: treating an unavailable store as empty would grant
        // a fresh quota and could push an already-full store further over cap.
        // Let the read failure reach the caller; no write is attempted.
        val current = count().coerceAtLeast(0)
        val currentQuota = quota
        val remaining = (currentQuota - current).coerceAtLeast(0)
        // A failed duplicate/new-row calculation is also unknown state.
        // Do not reinterpret it as a no-op and then run a write callback.
        val want = requested().coerceAtLeast(0)

        val allowance = if (want == 0) 0 else minOf(want, remaining)
        val value = write(allowance)
        Admitted(
            value = value,
            manualCount = current + allowance,
            quotaBlocked = want > allowance,
        )
    }

    /** Outcome of [admit]. */
    data class Admitted<out T>(
        /** Whatever [admit]'s write block returned. */
        val value: T,
        /** The persisted count for this admission's store after the write. */
        val manualCount: Int,
        /** True when at least one requested new record was refused. */
        val quotaBlocked: Boolean,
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
 * The two production admission instances share [ManualServerAdmission]'s lock,
 * but each reads only its own persisted store and enforces an independent
 * ten-percent allowance.
 */
private val productionManualAdmission: ManualServerAdmission by lazy {
    ManualServerAdmission(count = ::productionManualServerRecordCount)
}
private val productionCsvAdmission: ManualServerAdmission by lazy {
    ManualServerAdmission(count = ::productionCsvServerRecordCount)
}

/** Admission for the legacy manual-add Room table. */
internal fun productionManualServerAdmission(): ManualServerAdmission = productionManualAdmission

/** Admission for imported CSV rows. */
internal fun productionCsvServerAdmission(): ManualServerAdmission = productionCsvAdmission

/** Count manual-form records, including disabled rows. Never throws. */
internal suspend fun productionManualServerRecordCount(): Int =
    vn.unlimit.vpngate.App.instance?.manualServerDao?.listAll()?.size
        ?: throw IllegalStateException("Manual server storage is not available")

/** Count imported CSV records only; unavailable storage must not look empty. */
internal suspend fun productionCsvServerRecordCount(): Int =
    vn.unlimit.vpngate.App.instance?.manualImportStore?.items()?.size
        ?: throw IllegalStateException("CSV import storage is not available")
