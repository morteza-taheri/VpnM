package vn.unlimit.softether

import org.junit.Assert.*
import org.junit.Test

class SoftEtherSessionOwnerPolicyTest {
    @Test fun rejectedAdmissionDoesNotReplaceExistingOwner() {
        val policy = SoftEtherSessionOwnerPolicy("session-A")
        assertFalse(policy.admit("session-B", admissionAccepted = false))
        assertEquals("session-A", policy.currentOwner())
        assertTrue(policy.owns("session-A"))
    }

    @Test fun blankOwnerCannotBeAdmittedOrUsedToDisconnect() {
        val policy = SoftEtherSessionOwnerPolicy("session-A")
        assertFalse(policy.admit("  ", admissionAccepted = true))
        assertFalse(policy.owns(null))
        assertFalse(policy.owns(""))
        assertFalse(policy.owns("  "))
        assertEquals("session-A", policy.currentOwner())
    }

    @Test fun matchingOwnerIsAcceptedAndMismatchIsNoOp() {
        val policy = SoftEtherSessionOwnerPolicy("session-A")
        assertTrue(policy.owns("session-A"))
        assertFalse(policy.owns("stale-session"))
        assertEquals("session-A", policy.currentOwner())
    }

    @Test fun lateCleanupCannotClearReplacementOwner() {
        val policy = SoftEtherSessionOwnerPolicy("session-A")
        assertTrue(policy.admit("session-B", admissionAccepted = true))
        assertFalse(policy.clearIfOwner("session-A"))
        assertEquals("session-B", policy.currentOwner())
        assertTrue(policy.owns("session-B"))
    }

    @Test fun matchingCleanupClearsExactlyOnce() {
        val policy = SoftEtherSessionOwnerPolicy("session-A")
        assertTrue(policy.clearIfOwner("session-A"))
        assertNull(policy.currentOwner())
        assertFalse(policy.clearIfOwner("session-A"))
        assertFalse(policy.owns("session-A"))
    }

    @Test fun restoredOwnerSurvivesPolicyRecreation() {
        val restored = SoftEtherSessionOwnerPolicy("persisted-session")
        assertTrue(restored.owns("persisted-session"))
        assertFalse(restored.owns("older-session"))
    }
}
