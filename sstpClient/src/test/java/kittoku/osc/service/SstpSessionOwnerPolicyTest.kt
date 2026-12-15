package kittoku.osc.service

import org.junit.Assert.*
import org.junit.Test

class SstpSessionOwnerPolicyTest {
    @Test fun rejectedAdmissionKeepsExistingOwner() {
        val policy = SstpSessionOwnerPolicy("session-A")
        assertFalse(policy.admit("session-B", false))
        assertEquals("session-A", policy.currentOwner())
    }

    @Test fun missingAndMismatchedOwnersAreRejected() {
        val policy = SstpSessionOwnerPolicy("session-A")
        assertFalse(policy.owns(null))
        assertFalse(policy.owns(""))
        assertFalse(policy.owns("session-B"))
        assertTrue(policy.owns("session-A"))
    }

    @Test fun staleCleanupCannotClearReplacement() {
        val policy = SstpSessionOwnerPolicy("session-A")
        assertTrue(policy.admit("session-B", true))
        assertFalse(policy.clearIfOwner("session-A"))
        assertEquals("session-B", policy.currentOwner())
    }

    @Test fun matchingCleanupClearsOwner() {
        val policy = SstpSessionOwnerPolicy("session-A")
        assertTrue(policy.clearIfOwner("session-A"))
        assertNull(policy.currentOwner())
        assertFalse(policy.clearIfOwner("session-A"))
    }

    @Test fun restoredOwnerRemainsAuthoritative() {
        val policy = SstpSessionOwnerPolicy("persisted")
        assertTrue(policy.owns("persisted"))
        assertFalse(policy.owns("previous"))
    }
}
