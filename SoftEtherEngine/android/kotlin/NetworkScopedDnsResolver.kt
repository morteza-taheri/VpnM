package vn.unlimit.softether.engine

import android.net.Network
import androidx.annotation.Keep
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Network-scoped forward DNS prototype for the isolated official SoftEther engine.
 *
 * The backend is captured before dispatch. The blocking Android resolver task
 * never captures the Service, resolver owner, or JNI callback context.
 */
internal fun interface ScopedDnsBackend {
    @Throws(Exception::class)
    fun resolve(hostname: String): Array<InetAddress>
}

/** API 21+, therefore compatible with VpnM's API 24 minimum. */
internal class AndroidNetworkDnsBackend(private val network: Network) : ScopedDnsBackend {
    override fun resolve(hostname: String): Array<InetAddress> =
        network.getAllByName(hostname)
}

/**
 * Bounded, fail-closed forward resolver.
 *
 * Timeout/cancellation stops waiting and cancels the Future, but Android's
 * underlying name-service call is not guaranteed to honor interruption.
 * Such a late task can only retain its immutable Network backend and hostname;
 * it cannot call back into the Service or JNI. The bounded executor prevents
 * an unbounded accumulation of stuck resolver workers.
 *
 * Reverse DNS is deliberately not implemented here. Callers must not fall
 * back to libc getnameinfo() on Android; until a separately routed PTR design
 * exists, reverse lookup is reported as unavailable.
 */
@Keep
internal class NetworkScopedDnsResolver(
    private val backendProvider: () -> ScopedDnsBackend?,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    workerCount: Int = DEFAULT_WORKERS,
    queueCapacity: Int = DEFAULT_QUEUE_CAPACITY
) : AutoCloseable {

    private val closed = AtomicBoolean(false)
    private val threadIds = AtomicInteger()
    private val executor = ThreadPoolExecutor(
        workerCount,
        workerCount,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(queueCapacity),
        ThreadFactory { task ->
            Thread(task, "VpnM-ScopedDns-${threadIds.incrementAndGet()}").apply {
                // A resolver blocked in Android's system name service must not
                // keep process shutdown alive after its session has ended.
                isDaemon = true
            }
        },
        ThreadPoolExecutor.AbortPolicy()
    )

    init {
        require(timeoutMs > 0)
        require(workerCount > 0)
        require(queueCapacity > 0)
    }

    /**
     * Returns packed 4-byte IPv4 and 16-byte IPv6 addresses, or null on every
     * failure. No process-default resolver fallback is attempted.
     */
    fun resolve(hostname: String, requestTimeoutMs: Long = timeoutMs): Array<ByteArray>? {
        if (closed.get() || requestTimeoutMs <= 0 || !isValidHostname(hostname)) return null

        // Resolve the current physical Network on the calling thread. The
        // asynchronous task captures only this backend, never the Service.
        val backend = try {
            backendProvider()
        } catch (_: Exception) {
            null
        } ?: return null

        if (closed.get()) return null

        val task = Callable {
            backend.resolve(hostname).mapNotNull { address ->
                when (address) {
                    is Inet4Address -> address.address.takeIf { it.size == 4 }
                    is Inet6Address -> address.address.takeIf { it.size == 16 }
                    else -> null
                }
            }.distinctBy { it.contentToString() }
                .toTypedArray()
                .takeIf { it.isNotEmpty() }
        }

        val future: Future<Array<ByteArray>?> = try {
            executor.submit(task)
        } catch (_: RejectedExecutionException) {
            return null
        }

        return try {
            future.get(requestTimeoutMs, TimeUnit.MILLISECONDS)
                .takeIf { !closed.get() }
        } catch (_: TimeoutException) {
            future.cancel(true)
            null
        } catch (_: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            null
        } catch (_: ExecutionException) {
            null
        } catch (_: RuntimeException) {
            future.cancel(true)
            null
        }
    }

    /** PTR lookup intentionally fails closed until an explicit routed design exists. */
    fun resolveReverse(@Suppress("UNUSED_PARAMETER") address: ByteArray): String? = null

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            executor.shutdownNow()
        }
    }

    private fun isValidHostname(hostname: String): Boolean {
        if (hostname.isBlank() || hostname.length > MAX_HOSTNAME_LENGTH) return false
        if (hostname.any { it == '\u0000' || it.isWhitespace() }) return false
        return true
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 2_500L
        const val DEFAULT_WORKERS = 2
        const val DEFAULT_QUEUE_CAPACITY = 8
        const val MAX_HOSTNAME_LENGTH = 253
    }
}
