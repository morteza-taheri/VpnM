package vn.unlimit.softether

/**
 * Process-wide ownership ledger for SoftEther native operations.
 *
 * A reservation remains held until the owning controller proves that every native
 * flow has exited and native cleanup has completed. Deadlines are diagnostic only:
 * elapsed time, cancellation, and a missing Kotlin callback are never evidence that
 * blocking JNI returned. Admission therefore fails closed for every unresolved attempt.
 *
 * The monotonic clock is used only to report how long a TEARDOWN reservation has
 * remained held. It has no role in releasing ownership.
 */
class NativeLifetimeRegistry(
    /** Monotonic elapsed-time source, injectable for deterministic age-reporting tests. */
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    enum class Phase { RESERVED, CONNECTING, CONNECTED, TEARDOWN }

    class Lease internal constructor(internal val attemptId: Long) {
        override fun toString(): String = "Lease(attempt=$attemptId)"
    }

    private val lock = Any()
    private var lastAttemptId = NO_ATTEMPT
    private var activeAttemptId = NO_ATTEMPT
    private var activePhase = Phase.RESERVED
    private var deadlineExpired = false
    private var teardownRequestedAtMs = 0L

    /** Claim the single native-operation slot; unresolved ownership is never timed out. */
    fun tryAcquire(): Lease? = synchronized(lock) {
        if (activeAttemptId != NO_ATTEMPT) return@synchronized null
        lastAttemptId += 1
        activeAttemptId = lastAttemptId
        activePhase = Phase.RESERVED
        deadlineExpired = false
        teardownRequestedAtMs = 0L
        Lease(activeAttemptId)
    }

    /** Record entry into the blocking native connect path. */
    fun markNativeEntered(lease: Lease?) = mutate(lease) {
        it.activePhase = Phase.CONNECTING
    }

    /** Record that the connection is established and owns a live native handle. */
    fun markConnected(lease: Lease?) = mutate(lease) {
        it.activePhase = Phase.CONNECTED
    }

    /** Record teardown request; ownership remains held until native cleanup is confirmed. */
    fun markTeardownRequested(lease: Lease?) = mutate(lease) {
        it.activePhase = Phase.TEARDOWN
        if (it.teardownRequestedAtMs == 0L) it.teardownRequestedAtMs = nowMs()
    }

    /** Mark a reporting deadline as expired without changing ownership or admission. */
    fun markDeadlineExpired(lease: Lease?) = mutate(lease) {
        it.deadlineExpired = true
    }

    /** Release only when the owning controller has confirmed native cleanup. */
    fun confirmTeardown(lease: Lease?): Boolean = synchronized(lock) {
        val attemptId = lease?.attemptId ?: return@synchronized false
        if (attemptId != activeAttemptId) return@synchronized false
        clearActiveLocked()
        true
    }

    /** Release only when the caller proves no controller or native work was created. */
    fun confirmTeardownWithoutLease(): Boolean = synchronized(lock) {
        if (activeAttemptId == NO_ATTEMPT) return@synchronized false
        clearActiveLocked()
        true
    }

    private fun clearActiveLocked() {
        activeAttemptId = NO_ATTEMPT
        activePhase = Phase.RESERVED
        deadlineExpired = false
        teardownRequestedAtMs = 0L
    }

    fun isAdmissible(): Boolean = synchronized(lock) { activeAttemptId == NO_ATTEMPT }
    fun activeAttemptId(): Long = synchronized(lock) { activeAttemptId }

    fun activePhase(): Phase? = synchronized(lock) {
        if (activeAttemptId == NO_ATTEMPT) null else activePhase
    }

    fun isBlocked(): Boolean = synchronized(lock) {
        activeAttemptId != NO_ATTEMPT && deadlineExpired
    }

    fun isHeldBy(lease: Lease?): Boolean = synchronized(lock) {
        lease != null && lease.attemptId == activeAttemptId
    }

    fun describe(): String = synchronized(lock) {
        if (activeAttemptId == NO_ATTEMPT) "idle"
        else {
            val suffix = if (deadlineExpired) ", reporting deadline expired (still blocked)" else ""
            "attempt=$activeAttemptId phase=$activePhase$suffix"
        }
    }

    /** Diagnostic age of the current TEARDOWN reservation; never affects admission. */
    fun teardownHeldMs(): Long = synchronized(lock) {
        if (activeAttemptId == NO_ATTEMPT || activePhase != Phase.TEARDOWN ||
            teardownRequestedAtMs == 0L
        ) return@synchronized 0L
        nowMs() - teardownRequestedAtMs
    }

    private inline fun mutate(lease: Lease?, change: (NativeLifetimeRegistry) -> Unit) {
        synchronized(lock) {
            val attemptId = lease?.attemptId ?: return@synchronized
            if (attemptId != activeAttemptId) return@synchronized
            change(this)
        }
    }

    companion object {
        const val NO_ATTEMPT = 0L
        val process: NativeLifetimeRegistry = NativeLifetimeRegistry()
    }
}
