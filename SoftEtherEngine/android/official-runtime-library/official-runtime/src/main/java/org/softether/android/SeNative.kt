package org.softether.android

/**
 * Narrow CFG-only facade for the isolated VpnM official SoftEther runtime.
 *
 * Cedar is process-global. This probe initializes it only for the duration of
 * the offline test and always releases it before returning. No session/TUN API
 * is exposed here.
 */
object SeNative {
    init {
        System.loadLibrary("vpnm_softether_official")
    }

    external fun nativeInit()
    external fun nativeRelease()
    external fun nativeCfgDefault(accountName: String): String
    external fun nativeCfgParse(cfg: String): Array<String>?
    external fun nativeCfgCompose(triples: Array<String>): String
    external fun nativeHashPassword(user: String, pass: String): String
    external fun nativeEncryptPassword(pass: String): String

    /**
     * Runs the official offline CFG bridge after the Mayaqua/Cedar runtime
     * initialization required by the upstream JNI implementation.
     * Does not create a VPN session, open sockets, attach a TUN, or connect.
     */
    fun runCfgSmokeTest(onStage: (String) -> Unit = {}): String {
        var initialized = false
        try {
            onStage("Initializing official Mayaqua/Cedar runtime…")
            nativeInit()
            initialized = true

            onStage("Generating default CFG…")
            val generated = nativeCfgDefault("VpnM JNI smoke test")
            check(generated.isNotBlank()) { "nativeCfgDefault returned an empty profile" }

            onStage("Parsing CFG…")
            val parsed = nativeCfgParse(generated)
                ?: error("nativeCfgParse rejected the generated profile")
            check(parsed.isNotEmpty() && parsed.size % 3 == 0) {
                "nativeCfgParse returned malformed path/type/value triples"
            }

            onStage("Composing CFG…")
            val composed = nativeCfgCompose(parsed)
            check(composed.isNotBlank()) { "nativeCfgCompose returned an empty profile" }

            onStage("Checking CFG round trip…")
            val reparsed = nativeCfgParse(composed)
                ?: error("nativeCfgParse rejected the composed profile")
            check(reparsed.isNotEmpty() && reparsed.size % 3 == 0) {
                "Round-trip CFG parse returned malformed triples"
            }

            return "PASS: runtime init/release and CFG default/parse/compose/parse completed " +
                "(${parsed.size / 3} triples)."
        } finally {
            if (initialized) {
                onStage("Releasing official Cedar/Mayaqua runtime…")
                nativeRelease()
            }
        }
    }
}
