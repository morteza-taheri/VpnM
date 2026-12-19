package vn.unlimit.softether.engine

import android.util.Log
import androidx.annotation.Keep
import java.util.concurrent.atomic.AtomicInteger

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
    private val callbackCount = AtomicInteger(0)

    internal constructor(delegate: NetworkScopedDnsResolver) : this(
        OfficialSoftEtherDnsBackend { hostname -> delegate.resolve(hostname) },
        { delegate.close() }
    )

    /** Explicit injectable backend for isolated callback tests. */
    constructor(backend: OfficialSoftEtherDnsBackend) : this(backend, {})

    /** Called synchronously by a native Mayaqua DNS worker. */
    @Keep
    fun resolveHostAddresses(hostname: String): Array<ByteArray>? {
        val call = callbackCount.incrementAndGet()
        val result = backend.resolveHostAddresses(hostname)
        Log.i(TAG, "DNS_CALLBACK call=$call host=$hostname addresses=${result?.size ?: 0}")
        return result
    }

    external fun nativeInstall(): Boolean

    /** Lifetime barrier; call only after native DNS workers have been joined. */
    external fun nativeClear(): Boolean

    fun install(): Boolean = nativeInstall()

    /**
     * Clears the native callback first. The Kotlin backend is closed only
     * after JNI confirms that every in-flight callback has returned.
     */
    private companion object {
        const val TAG = "VpnMSoftEtherDNS"
    }

    fun clearAfterNativeWorkersStopped(): Boolean {
        val cleared = nativeClear()
        if (cleared) closeBackend()
        return cleared
    }
}
