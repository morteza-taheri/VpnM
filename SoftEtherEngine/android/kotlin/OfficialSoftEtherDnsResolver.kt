package vn.unlimit.softether.engine

import androidx.annotation.Keep

/** Injectable Android DNS callback contract shared by the network-scoped owner and tests. */
@Keep
fun interface OfficialSoftEtherDnsBackend {
    fun resolveHostAddresses(hostname: String): Array<ByteArray>?
}

/**
 * Isolated JNI bridge for Mayaqua forward DNS.
 *
 * Production composition supplies a NetworkScopedDnsResolver-backed delegate;
 * the standalone instrumentation probe supplies a loopback-only fake backend.
 * This bridge is not wired into the production app/session lifecycle yet.
 */
@Keep
class OfficialSoftEtherDnsResolver private constructor(
    private val backend: OfficialSoftEtherDnsBackend,
    private val closeBackend: () -> Unit
) {
    internal constructor(delegate: NetworkScopedDnsResolver) : this(
        OfficialSoftEtherDnsBackend { hostname -> delegate.resolve(hostname) },
        { delegate.close() }
    )

    /** Explicit injectable backend for isolated callback tests. */
    constructor(backend: OfficialSoftEtherDnsBackend) : this(backend, {})

    /** Called synchronously by a native Mayaqua DNS worker. */
    @Keep
    fun resolveHostAddresses(hostname: String): Array<ByteArray>? =
        backend.resolveHostAddresses(hostname)

    external fun nativeInstall(): Boolean

    /** Lifetime barrier; call only after native DNS workers have been joined. */
    external fun nativeClear(): Boolean

    fun install(): Boolean = nativeInstall()

    /**
     * Clears the native callback first. The Kotlin backend is closed only
     * after JNI confirms that every in-flight callback has returned.
     */
    fun clearAfterNativeWorkersStopped(): Boolean {
        val cleared = nativeClear()
        if (cleared) closeBackend()
        return cleared
    }
}
