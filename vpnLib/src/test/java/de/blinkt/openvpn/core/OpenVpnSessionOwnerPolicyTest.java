package de.blinkt.openvpn.core;

import org.junit.Test;
import static org.junit.Assert.*;

public class OpenVpnSessionOwnerPolicyTest {
    @Test public void rejectedAdmissionDoesNotReplaceCurrentOwner() {
        OpenVpnSessionOwnerPolicy policy = new OpenVpnSessionOwnerPolicy("A");
        assertFalse(policy.admit("B", false));
        assertEquals("A", policy.currentOwner());
    }

    @Test public void missingAndMismatchedTokensAreRejected() {
        OpenVpnSessionOwnerPolicy policy = new OpenVpnSessionOwnerPolicy("A");
        assertFalse(policy.owns(null));
        assertFalse(policy.owns(""));
        assertFalse(policy.owns("B"));
        assertTrue(policy.owns("A"));
    }

    @Test public void staleCleanupCannotClearReplacement() {
        OpenVpnSessionOwnerPolicy policy = new OpenVpnSessionOwnerPolicy("A");
        assertTrue(policy.admit("B", true));
        assertFalse(policy.clearIfOwner("A"));
        assertEquals("B", policy.currentOwner());
    }

    @Test public void matchingCleanupClearsOwner() {
        OpenVpnSessionOwnerPolicy policy = new OpenVpnSessionOwnerPolicy("A");
        assertTrue(policy.clearIfOwner("A"));
        assertNull(policy.currentOwner());
        assertFalse(policy.clearIfOwner("A"));
    }

    @Test public void restoredOwnerRemainsAuthoritative() {
        OpenVpnSessionOwnerPolicy policy = new OpenVpnSessionOwnerPolicy("persisted");
        assertTrue(policy.owns("persisted"));
        assertFalse(policy.owns("older"));
    }
}
