package vn.unlimit.softether.engine

import android.content.Context
import android.util.Log
import org.softether.android.SeNative
import java.util.concurrent.atomic.AtomicBoolean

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
    private val reuseInterface: Boolean = false,
    private val useIpv4: Boolean = true,
    private val useIpv6: Boolean = false,
    private val seedPlatformTrustAnchors: Boolean = true,
    private val connectTimeoutMillis: Long = 45_000L,
    private val pollIntervalMillis: Long = 250L
) : OfficialSoftEtherNativeSessionLifecycle {
    private val lock = Any()
    // Set by stop() without acquiring lock: startup currently polls while holding it.
    private val cancellationRequested = AtomicBoolean(false)
    private val appContext = context.applicationContext
    private var runtimeReleasePending = false
    private var runtimePrepared = false
    private var nativeHandle: Long? = null
    private var connected = false
    private var tunAttachAttempted = false
    private var negotiatedAddresses: OfficialSoftEtherNegotiatedAddresses? = null

    /** Reset cancellation only when the owner has admitted a fresh lifecycle start. */
    override fun prepareForStart() {
        cancellationRequested.set(false)
    }

    /** Non-blocking: safe to call while start() owns [lock]. */
    override fun requestCancellation() {
        cancellationRequested.set(true)
        // JNI forwarding is lock-free and best-effort; the AtomicBoolean remains
        // authoritative if cancellation arrives before the library is loaded.
        SeNative.requestConnectCancellationIfLoaded()
    }

    /**
     * Loads the JNI library, verifies the packaged hamcore asset and configures
     * the native paths before any other JNI entry point can run (including the
     * socket/DNS callback installation performed by the lifecycle coordinator).
     * Idempotent: a repeated call reuses the loaded library and hamcore file.
     */
    override fun prepareNativeRuntime(): Boolean = synchronized(lock) {
        if (cancellationRequested.get()) return@synchronized false
        if (runtimePrepared) return@synchronized true
        try {
            SeNative.prepareNativeRuntime(appContext)
            runtimePrepared = true
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Initializes Mayaqua/Cedar and starts the official Session.
     *
     * runtimeReleasePending is armed before the first JNI initializer because
     * either initializer may fail after partially allocating global state.
     * A false return is intentionally followed by the coordinator's
     * stopAndJoinWorkers -> callback barriers -> releaseRuntime sequence.
     */
    override fun start(): Boolean = synchronized(lock) {
        if (runtimeReleasePending || nativeHandle != null || cancellationRequested.get()) return@synchronized false

        try {
            Log.i(TAG, "NATIVE_START_BEGIN ipv4=$useIpv4 ipv6=$useIpv6 timeoutMs=$connectTimeoutMillis")
            // The coordinator calls prepareNativeRuntime() before installing the
            // socket/DNS callbacks. Keep the guard for direct callers; it is
            // idempotent and never reloads an already loaded library.
            if (!prepareNativeRuntime()) return@synchronized false

            runtimeReleasePending = true
            Log.i(TAG, "NATIVE_RUNTIME_INIT_MAYAQUA_BEGIN")
            SeNative.nativeInitMayaqua()
            Log.i(TAG, "NATIVE_RUNTIME_INIT_MAYAQUA_DONE")
            SeNative.nativeInitCedar()
            Log.i(TAG, "NATIVE_RUNTIME_INIT_CEDAR_DONE")
            SeNative.nativeCreateCedar()
            Log.i(TAG, "NATIVE_RUNTIME_CREATE_CEDAR_DONE")
            if (seedPlatformTrustAnchors) {
                val caSeed = SeNative.seedPlatformCaAnchors()
                check(caSeed.accepted > 0 && caSeed.accepted == caSeed.total) {
                    "Android platform CA seeding was incomplete: accepted=${caSeed.accepted} total=${caSeed.total}"
                }
                Log.i(TAG, "NATIVE_PLATFORM_CA_SEEDED accepted=${caSeed.accepted} total=${caSeed.total}")
            }

            val cfg = accountCfgProvider()
            if (cfg.isBlank() || cancellationRequested.get()) return@synchronized false

            require(useIpv4 || useIpv6) { "At least one IP family must be enabled" }
            require(connectTimeoutMillis > 0L && pollIntervalMillis > 0L) {
                "Connection timeout and polling interval must be positive"
            }

            if (cancellationRequested.get()) return@synchronized false
            SeNative.nativeBeginConnectCancellationWindow()
            Log.i(TAG, "NATIVE_CONNECT_CALL_BEGIN")
            val nativeConnectStartedAt = System.nanoTime()
            // If cancellation raced with opening the native window, restore the
            // native signal and abort before entering nativeConnect.
            if (cancellationRequested.get()) {
                SeNative.nativeRequestConnectCancellation()
                return@synchronized false
            }
            val handle = SeNative.nativeConnect(cfg, reuseInterface)
            // JNI returns (jlong)VLAN_ANDROID*: pointers are opaque bit patterns,
            // not positive integers. On 64-bit Android a valid pointer may have
            // its sign bit set, so zero is the only invalid-handle sentinel.
            val handleValid = handle != 0L
            Log.i(
                TAG,
                "NATIVE_CONNECT_CALL_RETURN valid=$handleValid handle=$handle handleHex=${java.lang.Long.toHexString(handle)} " +
                    "elapsedMs=${(System.nanoTime() - nativeConnectStartedAt) / 1_000_000L}"
            )
            if (!handleValid) return@synchronized false

            // Publish ownership before polling: timeout, cancellation or a
            // native status error must still flow through disconnect/join.
            nativeHandle = handle
            // The handle is now owned even if cancellation raced with nativeConnect.
            if (cancellationRequested.get()) return@synchronized false
            val deadline = System.nanoTime() + connectTimeoutMillis * 1_000_000L
            var lastLoggedStatus: Int? = null
            while (System.nanoTime() < deadline) {
                if (cancellationRequested.get()) {
                    Log.w(TAG, "NATIVE_CONNECT_CANCELLED_AFTER_HANDLE")
                    return@synchronized false
                }
                val status = SeNative.nativeGetStatus(handle)
                if (status != lastLoggedStatus) {
                    val statusText = runCatching { SeNative.nativeGetStatusText(handle) }.getOrDefault("<unavailable>")
                    Log.i(TAG, "NATIVE_SESSION_STATUS code=$status text=$statusText")
                    lastLoggedStatus = status
                }
                when (status) {
                    1 -> {
                        val mapped = OfficialSoftEtherNegotiatedAddressMapper.map(
                            ipv4Info = if (useIpv4) SeNative.nativeGetIPv4Info(handle) else null,
                            ipv6Info = if (useIpv6) SeNative.nativeGetIPv6Config(handle) else null,
                            useIpv4 = useIpv4,
                            useIpv6 = useIpv6
                        )
                        negotiatedAddresses = mapped
                        connected = true
                        Log.i(TAG, "NATIVE_NEGOTIATED_ADDRESSES_PASS ipv4=${mapped.ipv4Address != null} ipv6=${mapped.ipv6Address != null}")
                        return@synchronized true
                    }
                    2, 3 -> {
                        Log.w(TAG, "NATIVE_SESSION_TERMINAL_STATUS code=$status")
                        return@synchronized false
                    }
                    0 -> Thread.sleep(pollIntervalMillis)
                    else -> return@synchronized false
                }
            }
            Log.e(TAG, "NATIVE_SESSION_CONNECT_TIMEOUT timeoutMs=$connectTimeoutMillis")
            false
        } catch (failure: Throwable) {
            Log.e(TAG, "NATIVE_SESSION_START_EXCEPTION", failure)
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
        if (stopped) {
            nativeHandle = null
            connected = false
            tunAttachAttempted = false
            negotiatedAddresses = null
        }
        stopped
    }

    /** Called only after native Session workers and both callback gates are gone. */
    override fun releaseRuntime(): Boolean = synchronized(lock) {
        if (nativeHandle != null) return@synchronized false
        if (!runtimeReleasePending) return@synchronized true

        return@synchronized try {
            SeNative.nativeRelease()
            runtimeReleasePending = false
            // Paths may be cleared by nativeRelease; a later start re-runs
            // prepareNativeRuntime() (library load is a no-op, paths are reset).
            runtimePrepared = false
            true
        } catch (_: Throwable) {
            // Keep the release obligation armed so a later stop() can retry.
            false
        }
    }

    /** The mapped hub-assigned addresses are available only after status=1. */
    override fun negotiatedAddresses(): OfficialSoftEtherNegotiatedAddresses? =
        synchronized(lock) { negotiatedAddresses }

    /**
     * Attach the VpnService-owned descriptor. The descriptor is borrowed by
     * VLanAndroid and must remain open until stopAndJoinWorkers() succeeds.
     * A false/throwing JNI result leaves the Session handle retained for stop().
     */
    override fun attachTunFd(fd: Int): Boolean = synchronized(lock) {
        val handle = nativeHandle ?: return@synchronized false
        if (!connected || fd < 0 || tunAttachAttempted) return@synchronized false
        // Mark before JNI: a thrown/false attach may still have published the FD.
        tunAttachAttempted = true
        try {
            SeNative.nativeSetTunFd(handle, fd)
        } catch (_: Throwable) {
            false
        }
    }

    internal fun currentNativeHandle(): Long? = synchronized(lock) { nativeHandle }

    private companion object {
        const val TAG = "VpnMSoftEtherNative"
    }
}
