package vn.unlimit.softether

/**
 * Pure ownership gate for externally-issued disconnect commands.
 *
 * This is deliberately separate from [SoftEtherSessionPolicy.sessionGeneration]
 * and teardown-attempt IDs: those identify callbacks and cleanup operations,
 * not the logical session that a caller is authorized to stop.
 *
 * The service must call [admit] only after all start/resource/native-slot
 * admission gates have succeeded. A rejected start must never replace the
 * current owner. Callers must supply a fresh opaque token (normally a UUID)
 * for a genuinely new logical session and retain it across reconnects.
 *
 * This class is a policy seam only; persistence, Intent/Binder/notification
 * plumbing and service wiring remain the responsibility of SoftEtherVpnService.
 */
class SoftEtherSessionOwnerPolicy(initialOwner: String? = null) {
    private var owner: String? = initialOwner?.takeIf { it.isNotBlank() }

    @Synchronized
    fun currentOwner(): String? = owner

    /**
     * Installs [newOwner] only when the connection request was actually
     * admitted. Returns false for blank tokens or rejected starts.
     */
    @Synchronized
    fun admit(newOwner: String, admissionAccepted: Boolean): Boolean {
        if (!admissionAccepted || newOwner.isBlank()) return false
        owner = newOwner
        return true
    }

    /** A destructive command is accepted only for the exact current owner. */
    @Synchronized
    fun owns(expectedOwner: String?): Boolean =
        !expectedOwner.isNullOrBlank() && expectedOwner == owner

    /**
     * Clears ownership only if [expectedOwner] still owns the session.
     * A late teardown for N therefore cannot clear N+1.
     */
    @Synchronized
    fun clearIfOwner(expectedOwner: String?): Boolean {
        if (!owns(expectedOwner)) return false
        owner = null
        return true
    }
}
