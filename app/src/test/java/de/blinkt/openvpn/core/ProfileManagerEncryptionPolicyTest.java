package de.blinkt.openvpn.core;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ProfileManagerEncryptionPolicyTest {

    @Test
    public void explicitlyDisabledEncryptionAllowsPlaintextStorage() {
        assertFalse(ProfileManager.requireEncryptionAvailability(false, false));
    }

    @Test
    public void enabledEncryptionUsesEncryptedStorageWhenKeystoreIsAvailable() {
        assertTrue(ProfileManager.requireEncryptionAvailability(true, true));
    }

    @Test
    public void enabledEncryptionFailsClosedWhenKeystoreIsUnavailable() {
        try {
            ProfileManager.requireEncryptionAvailability(true, false);
            fail("Must not silently downgrade an encrypted profile to plaintext");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("Keystore is unavailable"));
        }
    }
}
