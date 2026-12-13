package de.blinkt.openvpn;

import org.junit.Test;

import java.io.StringReader;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class VpnProfileEncryptedKeyScanTest {

    @Test
    public void detectsLegacyEncryptedPemMarker() throws Exception {
        assertTrue(VpnProfile.containsEncryptedPrivateKeyMarker(
                new StringReader("-----BEGIN RSA PRIVATE KEY-----\\nProc-Type: 4,ENCRYPTED\\n")));
    }

    @Test
    public void detectsPkcs8MarkerSplitAcrossReadBuffers() throws Exception {
        String input = repeat("x", 4090) + "-----BEGIN ENCRYPTED PRIVATE KEY-----";
        assertTrue(VpnProfile.containsEncryptedPrivateKeyMarker(new StringReader(input)));
    }

    @Test
    public void doesNotTreatUnencryptedKeyAsEncrypted() throws Exception {
        assertFalse(VpnProfile.containsEncryptedPrivateKeyMarker(
                new StringReader("-----BEGIN PRIVATE KEY-----\\n")));
    }

    @Test
    public void scansLargeFilesWithoutRequiringWholeFileString() throws Exception {
        String input = repeat("x", 2 * 1024 * 1024) + "Proc-Type: 4,ENCRYPTED";
        assertTrue(VpnProfile.containsEncryptedPrivateKeyMarker(new StringReader(input)));
    }

    private static String repeat(String value, int count) {
        StringBuilder result = new StringBuilder(value.length() * count);
        for (int i = 0; i < count; i++)
            result.append(value);
        return result.toString();
    }
}
