package vn.unlimit.softether.engine

import android.content.Context
import org.softether.android.SeNative

/**
 * Concrete owner for the pinned official Cedar/Mayaqua JNI runtime and one
 * native Session. Compose this only inside the isolated development variant.
 *
 * The caller must install socket and DNS callback gates before start(), and
 * must call start/stop/release from a worker thread (never the main thread).
 * This class owns the native Session handle and process-global runtime state;
 * it does not own a VpnService TUN descriptor.
 */
internal class OfficialSoftEtherNativeSessionLifecycleImpl(
    context: Context,
    private val accountCfgProvider: () -> String,
    private val reuseInterface: Boolean = false
) : OfficialSoftEtherNativeSessionLifecycle {
    private val lock = Any()
    private val appContext = context.applicationContext
    private var runtimeReleasePending = false
    private var nativeHandle: Long? = null

    /**
     * Initializes Mayaqua/Cedar and starts the official Session.
     *
     * runtimeReleasePending is armed before the first JNI initializer because
     * either initializer may fail after partially allocating global state.
     * A false return is intentionally followed by the coordinator's
     * stopAndJoinWorkers -> callback barriers -> releaseRuntime sequence.
     */
    override fun start(): Boolean = synchronized(lock) {
        if (runtimeReleasePending || nativeHandle != null) return@synchronized false

        try {
            SeNative.loadNativeLibrary()
            val hamcore = SeNative.ensureHamcoreInstalled(appContext)
            SeNative.nativeSetPaths(hamcore.absolutePath, appContext.cacheDir.absolutePath)

            runtimeReleasePending = true
            SeNative.nativeInitMayaqua()
            SeNative.nativeInitCedar()
            SeNative.nativeCreateCedar()

            val cfg = accountCfgProvider()
            if (cfg.isBlank()) return@synchronized false

            val handle = SeNative.nativeConnect(cfg, reuseInterface)
            if (handle <= 0L) return@synchronized false

            nativeHandle = handle
            true
        } catch (_: Throwable) {
            // Do not release here: the lifecycle coordinator must first run
            // the native-worker join and both callback lifetime barriers.
            false
        }
    }

    /** Synchronous JNI disconnect includes the patched VLan/IPv6 worker joins. */
    override fun stopAndJoinWorkers(): Boolean = synchronized(lock) {
        val handle = nativeHandle ?: return@synchronized true
        val stopped = try {
            SeNative.nativeDisconnect(handle)
        } catch (_: Throwable) {
            false
        }
        if (stopped) nativeHandle = null
        stopped
    }

    /** Called only after native Session workers and both callback gates are gone. */
    override fun releaseRuntime(): Boolean = synchronized(lock) {
        if (nativeHandle != null) return@synchronized false
        if (!runtimeReleasePending) return@synchronized true

        return@synchronized try {
            SeNative.nativeRelease()
            runtimeReleasePending = false
            true
        } catch (_: Throwable) {
            // Keep the release obligation armed so a later stop() can retry.
            false
        }
    }

    internal fun currentNativeHandle(): Long? = synchronized(lock) { nativeHandle }
}
