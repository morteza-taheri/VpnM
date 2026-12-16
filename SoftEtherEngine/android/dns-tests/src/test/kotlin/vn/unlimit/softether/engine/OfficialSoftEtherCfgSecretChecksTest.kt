package vn.unlimit.softether.engine

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OfficialSoftEtherCfgSecretChecksTest {
    private fun decode(value: String): ByteArray? =
        runCatching { Base64.getDecoder().decode(value) }.getOrNull()

    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun validHash(): String = encode(ByteArray(20) { (0x30 + it).toByte() })

    private fun values(hashed: String = validHash(), encrypted: String = "0"): Map<String, String> = mapOf(
        "AccountDatabase/Account0/ClientOption/Hostname" to "vpn.example.net",
        "AccountDatabase/Account0/ClientOption/HubName" to "VPN",
        "AccountDatabase/Account0/ClientAuth/Username" to "user-vpn",
        "AccountDatabase/Account0/ClientAuth/AuthType" to "1",
        "AccountDatabase/Account0/ClientAuth/HashedPassword" to hashed,
        "AccountDatabase/Account0/ClientAuth/EncryptedPassword" to encrypted
    )

    @Test fun shortPasswordSharedWithUsernameAndHostnameIsNotReported() {
        // Regression for D3: a whole-CFG substring check flagged "vpn" because
        // it appears in the username and hostname; the sensitive fields are clean.
        val violations = OfficialSoftEtherCfgSecretChecks.passwordLeakViolations(
            values(),
            "vpn",
            ::decode
        )
        assertEquals(emptyList(), violations)
    }

    @Test fun longPasswordIsNotReported() {
        val password = "P@ssw0rd-" + "x".repeat(120)
        val violations = OfficialSoftEtherCfgSecretChecks.passwordLeakViolations(
            values(),
            password,
            ::decode
        )
        assertEquals(emptyList(), violations)
    }

    @Test fun passwordThatIsSubstringOfUsernameAndHubIsNotReported() {
        val password = "abc123"
        val cfg = values() + mapOf(
            "AccountDatabase/Account0/ClientAuth/Username" to "user-abc123-prod",
            "AccountDatabase/Account0/ClientOption/HubName" to "HUB-abc123"
        )
        val violations = OfficialSoftEtherCfgSecretChecks.passwordLeakViolations(cfg, password, ::decode)
        assertEquals(emptyList(), violations)
    }

    @Test fun passwordThatContainsTheUsernameIsNotReported() {
        val password = "user-vpn-and-more"
        val violations = OfficialSoftEtherCfgSecretChecks.passwordLeakViolations(values(), password, ::decode)
        assertEquals(emptyList(), violations)
    }

    @Test fun hashedPasswordEqualToPlaintextBase64IsRejected() {
        val password = "shortpw"
        val violations = OfficialSoftEtherCfgSecretChecks.passwordLeakViolations(
            values(hashed = encode(password.toByteArray(Charsets.UTF_8))),
            password,
            ::decode
        )
        assertTrue(violations.any { it.contains("decodes to the plaintext password") }, violations.toString())
        assertTrue(violations.any { it.contains("bytes") }, violations.toString())
    }

    @Test fun hashedPasswordContainingRawPasswordIsRejected() {
        val password = "abc"
        val violations = OfficialSoftEtherCfgSecretChecks.passwordLeakViolations(
            values(hashed = "xx" + password + "yy"),
            password,
            ::decode
        )
        assertTrue(violations.any { it.contains("contains the plaintext password") }, violations.toString())
    }

    @Test fun hexEncodedPasswordIsRejected() {
        val password = "abc123"
        val hex = password.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
        val violations = OfficialSoftEtherCfgSecretChecks.passwordLeakViolations(
            values(hashed = hex),
            password,
            ::decode
        )
        assertTrue(violations.isNotEmpty(), "hex-encoded password must be rejected")
        assertTrue(violations.any { it.contains("hex encoding") || it.contains("not valid Base64") }, violations.toString())
    }

    @Test fun unsaltedDigestOfPasswordIsRejected() {
        val password = "abc123"
        val sha1 = java.security.MessageDigest.getInstance("SHA-1").digest(password.toByteArray(Charsets.UTF_8))
        val violations = OfficialSoftEtherCfgSecretChecks.passwordLeakViolations(
            values(hashed = encode(sha1)),
            password,
            ::decode
        )
        assertTrue(violations.any { it.contains("unsalted digest") }, violations.toString())
    }

    @Test fun encryptedPasswordFieldMustBeZeroForHashedPasswordAuth() {
        val violations = OfficialSoftEtherCfgSecretChecks.passwordLeakViolations(
            values(encrypted = "U2FsdGVkX1+abc"),
            "abc123",
            ::decode
        )
        assertTrue(violations.any { it.contains("EncryptedPassword must be 0") }, violations.toString())
    }

    @Test fun encryptedPasswordFieldContainingPlaintextIsRejected() {
        val violations = OfficialSoftEtherCfgSecretChecks.passwordLeakViolations(
            values(encrypted = "prefix-abc123-suffix"),
            "abc123",
            ::decode
        )
        assertTrue(violations.any { it.contains("EncryptedPassword contains the plaintext password") }, violations.toString())
    }

    @Test fun missingOrZeroHashedPasswordIsRejected() {
        val password = "abc123"
        val missing = values(hashed = "0")
        assertTrue(
            OfficialSoftEtherCfgSecretChecks.passwordLeakViolations(missing, password, ::decode)
                .any { it.contains("HashedPassword is missing") }
        )
        val absent = values() - OfficialSoftEtherCfgSecretChecks.HASHED_PASSWORD
        assertTrue(
            OfficialSoftEtherCfgSecretChecks.passwordLeakViolations(absent, password, ::decode)
                .any { it.contains("HashedPassword is missing") }
        )
    }

    @Test fun invalidBase64HashIsRejected() {
        val violations = OfficialSoftEtherCfgSecretChecks.passwordLeakViolations(
            values(hashed = "not base64 !!!"),
            "abc123",
            ::decode
        )
        assertTrue(violations.any { it.contains("not valid Base64") }, violations.toString())
    }

    @Test fun wrongHashLengthIsRejected() {
        val violations = OfficialSoftEtherCfgSecretChecks.passwordLeakViolations(
            values(hashed = encode(ByteArray(16) { 7 })),
            "abc123",
            ::decode
        )
        assertTrue(violations.any { it.contains("decodes to 16 bytes") }, violations.toString())
    }

    @Test fun emptyPasswordIsRejected() {
        assertEquals(
            listOf("test password is empty"),
            OfficialSoftEtherCfgSecretChecks.passwordLeakViolations(values(), "", ::decode)
        )
    }
}
