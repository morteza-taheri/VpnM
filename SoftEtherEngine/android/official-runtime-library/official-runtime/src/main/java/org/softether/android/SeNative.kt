package org.softether.android

import android.content.Context
import java.io.File

/**
 * Narrow CFG-only facade for the isolated VpnM official SoftEther runtime.
 * Cedar is process-global; this probe initializes it for the offline test only.
 */
object SeNative {
    init {
        System.loadLibrary("vpnm_softether_official")
    }

    external fun nativeSetPaths(hamcorePath: String?, tmpDir: String?)
    external fun nativeInit()
    external fun nativeRelease()
    external fun nativeCfgDefault(accountName: String): String
    external fun nativeCfgParse(cfg: String): Array<String>?
    external fun nativeCfgCompose(triples: Array<String>): String
    external fun nativeHashPassword(user: String, pass: String): String
    external fun nativeEncryptPassword(pass: String): String

    private fun prepareAndInit(context: Context) {
        val hamcore = File(context.filesDir, "hamcore.se2")
        if (!hamcore.exists() || hamcore.length() == 0L) {
            context.assets.open("hamcore.se2").use { input ->
                hamcore.outputStream().use { output -> input.copyTo(output) }
            }
        }
        check(hamcore.isFile && hamcore.length() > 0L) {
            "Official hamcore.se2 asset was not installed"
        }
        nativeSetPaths(hamcore.absolutePath, context.cacheDir.absolutePath)
        nativeInit()
    }

    /**
     * Exercises official CFG JNI only after the same hamcore path setup and
     * Mayaqua/Cedar initialization sequence used by the upstream Android app.
     * No session, socket, VPN permission, or TUN descriptor is created.
     */
    fun runCfgSmokeTest(context: Context, onStage: (String) -> Unit = {}): String {
        var initialized = false
        try {
            onStage("Preparing official hamcore data…")
            val hamcore = File(context.filesDir, "hamcore.se2")
            if (!hamcore.exists() || hamcore.length() == 0L) {
                context.assets.open("hamcore.se2").use { input ->
                    hamcore.outputStream().use { output -> input.copyTo(output) }
                }
            }
            check(hamcore.isFile && hamcore.length() > 0L) {
                "Official hamcore.se2 asset was not installed"
            }

            onStage("Initializing official Mayaqua/Cedar runtime…")
            nativeSetPaths(hamcore.absolutePath, context.cacheDir.absolutePath)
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

            return "PASS: hamcore setup, runtime init/release and CFG round trip completed " +
                "(${parsed.size / 3} triples)."
        } finally {
            if (initialized) {
                onStage("Releasing official Cedar/Mayaqua runtime…")
                nativeRelease()
            }
        }
    }
}
