package de.blinkt.openvpn.core;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileWriter;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ProfileManagerEncryptionPolicyTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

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

    @Test
    public void rollbackRestoresPreviousEncryptedProfileOverPartialReplacement() throws Exception {
        File current = temporaryFolder.newFile("profile.cp");
        File backup = new File(current.getParentFile(), "profile.cpold");
        try (FileWriter writer = new FileWriter(current)) {
            writer.write("partial-new-ciphertext");
        }
        assertTrue(current.renameTo(backup));
        try (FileWriter writer = new FileWriter(current)) {
            writer.write("incomplete");
        }

        ProfileManager.restoreEncryptedProfileBackup(current, backup);

        assertTrue(current.isFile());
        assertFalse(backup.exists());
        assertEquals("partial-new-ciphertext", new String(Files.readAllBytes(current.toPath())));
    }

    @Test
    public void rollbackDeletesIncompleteCiphertextWhenNoPreviousProfileExists() throws Exception {
        File current = temporaryFolder.newFile("new-profile.cp");

        ProfileManager.restoreEncryptedProfileBackup(current, new File(
                temporaryFolder.getRoot(), "missing.cpold"));

        assertFalse(current.exists());
    }

    @Test
    public void rollbackWithNoEncryptedTargetIsANoop() {
        ProfileManager.restoreEncryptedProfileBackup(null,
                new File(temporaryFolder.getRoot(), "missing.cpold"));
    }
}
