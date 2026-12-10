package org.softether.android

/**
 * Narrow CFG-only facade for the isolated VpnM official SoftEther runtime.
 *
 * This deliberately does not expose native session/TUN/lifecycle methods yet.
 * Cedar process ownership and session cancellation must be completed first.
 */
object SeNative {
    init {
        System.loadLibrary("vpnm_softether_official")
    }

    external fun nativeCfgDefault(accountName: String): String
    external fun nativeCfgParse(cfg: String): Array<String>?
    external fun nativeCfgCompose(triples: Array<String>): String
    external fun nativeHashPassword(user: String, pass: String): String
    external fun nativeEncryptPassword(pass: String): String

    /**
     * Executes a bounded, offline JNI smoke test for the isolated consumer APK.
     * It exercises the official CFG bridge without initializing Cedar, creating
     * a VPN session, opening sockets, or touching the production app runtime.
     */
    fun runCfgSmokeTest(): String {
        val generated = nativeCfgDefault("VpnM JNI smoke test")
        check(generated.isNotBlank()) { "nativeCfgDefault returned an empty profile" }

        val parsed = nativeCfgParse(generated)
            ?: error("nativeCfgParse rejected the generated profile")
        check(parsed.isNotEmpty() && parsed.size % 3 == 0) {
            "nativeCfgParse returned malformed path/type/value triples"
        }

        val composed = nativeCfgCompose(parsed)
        check(composed.isNotBlank()) { "nativeCfgCompose returned an empty profile" }

        val reparsed = nativeCfgParse(composed)
            ?: error("nativeCfgParse rejected the composed profile")
        check(reparsed.isNotEmpty() && reparsed.size % 3 == 0) {
            "Round-trip CFG parse returned malformed triples"
        }

        return "PASS: native library loaded; CFG default/parse/compose/parse completed " +
            "(${parsed.size / 3} triples)."
    }
}
