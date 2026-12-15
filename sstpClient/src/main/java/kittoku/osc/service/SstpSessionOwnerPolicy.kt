package kittoku.osc.service

/**
 * Pure owner-token policy for externally-issued SSTP disconnect commands.
 *
 * Session generations remain responsible for asynchronous controller cleanup;
 * this token represents the caller's authority to stop one logical SSTP session.
 * Reconnects inside that logical session retain the same token.
 */
class SstpSessionOwnerPolicy(initialOwner: String? = null) {
    private var owner: String? = initialOwner?.takeIf { it.isNotBlank() }

    @Synchronized
    fun currentOwner(): String? = owner

    @Synchronized
    fun admit(newOwner: String, admissionAccepted: Boolean): Boolean {
        if (!admissionAccepted || newOwner.isBlank()) return false
        owner = newOwner
        return true
    }

    @Synchronized
    fun owns(expectedOwner: String?): Boolean =
        !expectedOwner.isNullOrBlank() && expectedOwner == owner

    @Synchronized
    fun clearIfOwner(expectedOwner: String?): Boolean {
        if (!owns(expectedOwner)) return false
        owner = null
        return true
    }
}
