package de.blinkt.openvpn.core;

import de.blinkt.openvpn.VpnProfile;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileWriter;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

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

    @Test
    public void corruptPrimaryEncryptedProfileFallsBackToCommittedBackup() throws Exception {
        File primary = temporaryFolder.newFile("profile.cp");
        File backup = temporaryFolder.newFile("profile.cpold");
        File legacy = new File(temporaryFolder.getRoot(), "profile.vp");
        List<String> attempted = new ArrayList<>();

        VpnProfile loaded = ProfileManager.readProfileWithBackup(primary, backup, legacy, true,
                (file, encrypted) -> {
                    attempted.add(file.getName());
                    if (file.equals(primary))
                        throw new java.io.IOException("simulated truncated ciphertext");
                    assertTrue(encrypted);
                    return new VpnProfile("recovered backup");
                });

        assertEquals("recovered backup", loaded.getName());
        assertEquals(2, attempted.size());
        assertEquals("profile.cp", attempted.get(0));
        assertEquals("profile.cpold", attempted.get(1));
    }

    @Test
    public void corruptEncryptedFilesNeverDowngradeToLegacyPlaintext() throws Exception {
        File primary = temporaryFolder.newFile("profile.cp");
        File backup = temporaryFolder.newFile("profile.cpold");
        File legacy = temporaryFolder.newFile("profile.vp");
        List<String> attempted = new ArrayList<>();

        try {
            ProfileManager.readProfileWithBackup(primary, backup, legacy, true, (file, encrypted) -> {
                attempted.add(file.getName());
                throw new java.io.IOException("simulated unreadable profile");
            });
            fail("Expected both encrypted candidates to fail");
        } catch (java.io.IOException expected) {
            assertEquals(2, attempted.size());
            assertFalse(attempted.contains("profile.vp"));
        }
    }

    @Test
    public void legacyPlaintextIsReadOnlyWhenNoEncryptedFileExists() throws Exception {
        File primary = new File(temporaryFolder.getRoot(), "missing.cp");
        File backup = new File(temporaryFolder.getRoot(), "missing.cpold");
        File legacy = temporaryFolder.newFile("profile.vp");

        VpnProfile loaded = ProfileManager.readProfileWithBackup(primary, backup, legacy, true,
                (file, encrypted) -> {
                    assertEquals(legacy, file);
                    assertFalse(encrypted);
                    return new VpnProfile("legacy profile");
                });

        assertEquals("legacy profile", loaded.getName());
    }

    @Test
    public void recoveryKeepsValidCurrentAndDeletesStaleBackup() throws Exception {
        File current = temporaryFolder.newFile("profile.cp");
        File backup = temporaryFolder.newFile("profile.cpold");

        ProfileManager.recoverEncryptedProfileFiles(current, backup,
                (file, encrypted) -> new VpnProfile("valid " + file.getName()));

        assertTrue(current.exists());
        assertFalse(backup.exists());
    }

    @Test
    public void recoveryRestoresValidBackupWhenCurrentCiphertextIsCorrupt() throws Exception {
        File current = temporaryFolder.newFile("profile.cp");
        File backup = temporaryFolder.newFile("profile.cpold");
        try (FileWriter writer = new FileWriter(backup)) {
            writer.write("known-good-backup");
        }

        ProfileManager.recoverEncryptedProfileFiles(current, backup, (file, encrypted) -> {
            if (file.equals(current))
                throw new java.io.IOException("truncated current ciphertext");
            return new VpnProfile("valid backup");
        });

        assertTrue(current.exists());
        assertFalse(backup.exists());
        assertEquals("known-good-backup", new String(Files.readAllBytes(current.toPath())));
    }

    @Test
    public void recoveryPreservesBothFilesWhenNeitherCandidateCanBeValidated() throws Exception {
        File current = temporaryFolder.newFile("profile.cp");
        File backup = temporaryFolder.newFile("profile.cpold");

        try {
            ProfileManager.recoverEncryptedProfileFiles(current, backup,
                    (file, encrypted) -> { throw new java.io.IOException("unreadable"); });
            fail("Expected recovery to fail closed");
        } catch (IllegalStateException expected) {
            assertTrue(current.exists());
            assertTrue(backup.exists());
        }
    }

    @Test
    public void explicitPlaintextPreferenceWinsOverEncryptedBackupAfterCrash() throws Exception {
        File primary = temporaryFolder.newFile("profile.cp");
        File backup = temporaryFolder.newFile("profile.cpold");
        File legacy = temporaryFolder.newFile("profile.vp");

        VpnProfile loaded = ProfileManager.readProfileWithBackup(primary, backup, legacy, false,
                (file, encrypted) -> {
                    assertEquals(legacy, file);
                    assertFalse(encrypted);
                    return new VpnProfile("new plaintext profile");
                });

        assertEquals("new plaintext profile", loaded.getName());
    }
}
