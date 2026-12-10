package vn.unlimit.softether.engine

import androidx.annotation.Keep

/**
 * Isolated JNI bridge for Mayaqua forward DNS.
 *
 * The delegate must be backed by the currently selected physical Android
 * Network and a generation check. It is intentionally not wired into the
 * production app/session lifecycle yet.
 */
@Keep
internal class OfficialSoftEtherDnsResolver(
    private val delegate: NetworkScopedDnsResolver
) {
    /** Called synchronously by a native Mayaqua DNS worker. */
    @Keep
    fun resolveHostAddresses(hostname: String): Array<ByteArray>? =
        delegate.resolve(hostname)

    external fun nativeInstall(): Boolean

    /** Lifetime barrier; call only after native DNS workers have been joined. */
    external fun nativeClear(): Boolean

    fun install(): Boolean = nativeInstall()

    /**
     * Clears the native callback first. The Kotlin resolver is closed only
     * after JNI confirms that every in-flight callback has returned.
     */
    fun clearAfterNativeWorkersStopped(): Boolean {
        val cleared = nativeClear()
        if (cleared) delegate.close()
        return cleared
    }
}
