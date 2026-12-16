package vn.unlimit.softether.engine

import java.security.MessageDigest

/**
 * Validation of the sensitive ClientAuth fields of a generated official
 * SoftEther account CFG.
 *
 * A whole-CFG substring check is not a valid secret-leak test: a short
 * password (for example "vpn") legitimately appears inside the username,
 * hostname or account name. The real invariant is that the raw password never
 * appears in the sensitive fields and that the stored credential is a
 * well-formed derived hash:
 *   - ClientAuth/HashedPassword is the official Base64-encoded 20-byte SHA-0
 *     digest of password + uppercased username (never the password itself).
 *   - ClientAuth/EncryptedPassword is "0" for hashed-password authentication.
 */
object OfficialSoftEtherCfgSecretChecks {
    const val ACCOUNT_ROOT = "AccountDatabase/Account0/"
    const val CLIENT_AUTH = ACCOUNT_ROOT + "ClientAuth/"
    const val HASHED_PASSWORD = CLIENT_AUTH + "HashedPassword"
    const val ENCRYPTED_PASSWORD = CLIENT_AUTH + "EncryptedPassword"

    /** Official HashPassword() output is SHA-1 sized (SHA-0 in Cedar). */
    const val OFFICIAL_HASH_SIZE = 20

    /**
     * Returns human-readable violations; an empty list means the sensitive
     * fields do not expose the plaintext password and the stored hash has the
     * expected structure. [values] maps CFG paths to the values returned by
     * the official parser. [decodeBase64] decodes byte-typed CFG values; the
     * caller supplies the platform Base64 implementation.
     */
    fun passwordLeakViolations(
        values: Map<String, String>,
        password: String,
        decodeBase64: (String) -> ByteArray?
    ): List<String> {
        if (password.isEmpty()) return listOf("test password is empty")
        val violations = mutableListOf<String>()
        val hashed = values[HASHED_PASSWORD].orEmpty()
        val encrypted = values[ENCRYPTED_PASSWORD].orEmpty()

        if (hashed.isBlank() || hashed == "0") {
            violations += "HashedPassword is missing for password authentication"
        }
        if (encrypted.isNotBlank() && encrypted != "0") {
            violations += "EncryptedPassword must be 0 for hashed-password authentication"
        }

        // The raw password must never appear in either sensitive field.
        if (hashed.contains(password)) {
            violations += "HashedPassword contains the plaintext password"
        }
        if (encrypted.contains(password)) {
            violations += "EncryptedPassword contains the plaintext password"
        }

        if (hashed.isNotBlank() && hashed != "0") {
            val decoded = decodeBase64(hashed)
            if (decoded == null || decoded.isEmpty()) {
                violations += "HashedPassword is not valid Base64"
            } else {
                if (decoded.size != OFFICIAL_HASH_SIZE) {
                    violations += "HashedPassword decodes to ${decoded.size} bytes; " +
                        "the official password hash is $OFFICIAL_HASH_SIZE bytes"
                }
                val raw = password.toByteArray(Charsets.UTF_8)
                if (decoded.contentEquals(raw)) {
                    violations += "HashedPassword decodes to the plaintext password"
                }
                if (hashed.equals(toHex(raw), ignoreCase = true)) {
                    violations += "HashedPassword is the hex encoding of the plaintext password"
                }
                if (decoded.contentEquals(digest("SHA-1", raw)) ||
                    decoded.contentEquals(digest("SHA-256", raw))
                ) {
                    violations += "HashedPassword is an unsalted digest of the plaintext password"
                }
            }
        }
        return violations
    }

    private fun digest(algorithm: String, input: ByteArray): ByteArray =
        MessageDigest.getInstance(algorithm).digest(input)

    private fun toHex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            out.append("0123456789abcdef"[(byte.toInt() ushr 4) and 0x0f])
            out.append("0123456789abcdef"[byte.toInt() and 0x0f])
        }
        return out.toString()
    }
}
