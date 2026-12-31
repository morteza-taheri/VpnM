package org.softether.android

import android.content.Context
import android.util.Log
import java.io.File
import java.security.KeyStore
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * JNI bridge for the official SoftEtherVPN 5.2.5192 Android engine
 * (`libmayaqua.so`, `libcedar.so`, `libsoftether.so`).
 */
object SeNative {
    private const val TAG = "SeNative"

    const val STATUS_CONNECTING = 0
    const val STATUS_CONFIG_OK = 1
    const val STATUS_CONFIG_ERROR = 2
    const val STATUS_DISCONNECTED = 3

    @Volatile
    var handle: Long = 0L

    @Volatile
    var lastError: String = ""

    @Volatile
    var negotiating: String = ""

    @Volatile
    var negotiatedIp: String = ""

    @Volatile
    var retryDeadlineMs: Long = 0L

    @Volatile
    var activeProfileId: String = ""

    @Volatile
    var coreVersion: String = ""

    @Volatile
    private var libraryLoaded = false

    private var initialized = false

    init {
        ensureLoaded()
    }

    /**
     * Loads `mayaqua`, `cedar`, and `softether` in dependency order and verifies
     * that the loaded `libsoftether.so` exports `org.softether.android.SeNative`
     * JNI entry points. Safe to call on JVM unit tests (returns `false`).
     */
    fun ensureLoaded(): Boolean {
        if (libraryLoaded) return true
        return synchronized(this) {
            if (libraryLoaded) return true
            try {
                System.loadLibrary("mayaqua")
                System.loadLibrary("cedar")
                System.loadLibrary("softether")
                // Verify the 5.2.5192 JNI table is present; nativeDisconnect(0L)
                // only locks g_lock and returns immediately when handle == 0.
                nativeDisconnect(0L)
                libraryLoaded = true
                true
            } catch (e: UnsatisfiedLinkError) {
                runCatching { Log.w(TAG, "Official SoftEther 5.2.5192 native libraries unavailable: ${e.message}") }
                libraryLoaded = false
                false
            } catch (t: Throwable) {
                runCatching { Log.w(TAG, "Failed to verify SoftEther 5.2.5192 JNI bridge: ${t.message}") }
                libraryLoaded = false
                false
            }
        }
    }

    fun isAvailable(): Boolean = ensureLoaded()

    fun initOnce() = synchronized(this) {
        if (!ensureLoaded()) {
            throw UnsatisfiedLinkError("SoftEther 5.2.5192 native library is not loaded")
        }
        if (!initialized) {
            nativeInit()
            seedCaAnchors()
            coreVersion = runCatching { nativeGetCoreVersion() }.getOrDefault("")
            initialized = true
        }
    }

    // Root of trust for server-certificate verification: the Android system
    // store including user-imported CA certificates, handed to Cedar as DER
    // anchors (the OpenSSL default paths are empty under Bionic).
    private fun seedCaAnchors() {
        runCatching {
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as KeyStore?)
            val anchors = tmf.trustManagers
                .filterIsInstance<X509TrustManager>()
                .firstOrNull()?.acceptedIssuers ?: emptyArray()
            var n = 0
            for (a in anchors) n += nativeAddCaCert(a.encoded)
            Log.i(TAG, "CA anchors seeded: $n of ${anchors.size}")
        }
    }

    /**
     * Extract `hamcore.se2` if missing or updated in size, set native paths,
     * and initialize Mayaqua + Cedar once per process.
     */
    fun prepareAndInit(context: Context) {
        if (!ensureLoaded()) {
            throw UnsatisfiedLinkError("SoftEther 5.2.5192 native library is not loaded")
        }
        val appCtx = context.applicationContext
        val hamcore = File(appCtx.filesDir, "hamcore.se2")
        val assetLen = runCatching {
            appCtx.assets.openFd("hamcore.se2").use { it.length }
        }.getOrDefault(-1L)
        val needsExtract = !hamcore.exists() ||
            hamcore.length() == 0L ||
            (assetLen > 0L && hamcore.length() != assetLen)
        if (needsExtract) {
            appCtx.assets.open("hamcore.se2").use { input ->
                hamcore.outputStream().use { out -> input.copyTo(out) }
            }
        }
        nativeSetPaths(hamcore.absolutePath, appCtx.cacheDir.absolutePath)
        initOnce()
    }

    fun disconnectOnce(handle: Long) {
        if (handle == 0L || !ensureLoaded()) return
        synchronized(this) {
            if (this.handle == handle) {
                this.handle = 0L
            }
            nativeDisconnect(handle)
        }
    }

    external fun nativeSetPaths(hamcorePath: String?, tmpDir: String?)
    external fun nativeInit()
    external fun nativeRelease()
    external fun nativeGetCoreVersion(): String
    external fun nativeAddCaCert(der: ByteArray): Int
    external fun nativeConnect(cfg: String, reuseIface: Boolean): Long
    external fun nativeResetAddressCache()
    external fun nativeGetStatus(handle: Long): Int
    external fun nativeGetStatusText(handle: Long): String
    external fun nativeGetIPv4Info(handle: Long): Array<String>?
    external fun nativeGetIPv6Config(handle: Long): Array<String>?
    external fun nativeGetConnInfo(handle: Long): Array<String>?
    external fun nativeSetTunFd(handle: Long, fd: Int)
    external fun nativeDisconnect(handle: Long)

    // CFG text bridge (requires nativeInit via prepareAndInit)
    external fun nativeCfgDefault(accountName: String): String
    external fun nativeCfgParse(cfg: String): Array<String>?
    external fun nativeCfgCompose(triples: Array<String>): String
    external fun nativeHashPassword(user: String, pass: String): String
    external fun nativeEncryptPassword(pass: String): String
    external fun nativeDecryptPassword(b64: String): String
}
