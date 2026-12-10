package vn.unlimit.softether.engine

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

/** Backend is immutable for the lifetime of an individual lookup. */
internal fun interface ScopedDnsBackend {
    @Throws(Exception::class)
    fun resolve(hostname: String): Array<InetAddress>
}

/** Supplies the currently selected physical-network backend and its generation. */
internal data class ScopedDnsSnapshot(
    val generation: Long,
    val backend: ScopedDnsBackend
)

/**
 * Bounded, fail-closed forward resolver. A result is accepted only if the
 * selected network generation is unchanged both before dispatch and on return.
 *
 * Cancelling a Future cannot guarantee cancellation of an OS resolver call.
 * Such late workers retain only the immutable backend and hostname.
 */
internal class NetworkScopedDnsResolver(
    private val snapshotProvider: () -> ScopedDnsSnapshot?,
    private val isGenerationCurrent: (Long) -> Boolean,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    workerCount: Int = DEFAULT_WORKERS,
    queueCapacity: Int = DEFAULT_QUEUE_CAPACITY
) : AutoCloseable {

    private val closed = AtomicBoolean(false)
    private val threadIds = AtomicInteger()
    private val executor: ThreadPoolExecutor

    /** Construct directly from the atomic selected-network state owner. */
    constructor(
        networkState: ScopedDnsNetworkState,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        workerCount: Int = DEFAULT_WORKERS,
        queueCapacity: Int = DEFAULT_QUEUE_CAPACITY
    ) : this(
        snapshotProvider = networkState::snapshot,
        isGenerationCurrent = networkState::isCurrent,
        timeoutMs = timeoutMs,
        workerCount = workerCount,
        queueCapacity = queueCapacity
    )

    init {
        require(timeoutMs > 0)
        require(workerCount > 0)
        require(queueCapacity > 0)
        executor = ThreadPoolExecutor(
            workerCount, workerCount, 0L, TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(queueCapacity),
            ThreadFactory { task ->
                Thread(task, "VpnM-ScopedDns-${threadIds.incrementAndGet()}").apply {
                    isDaemon = true
                }
            },
            ThreadPoolExecutor.AbortPolicy()
        )
    }

    /** Returns packed IPv4/IPv6 addresses, or null on every failure. */
    fun resolve(hostname: String, requestTimeoutMs: Long = timeoutMs): Array<ByteArray>? {
        if (closed.get() || requestTimeoutMs <= 0 || !isValidHostname(hostname)) return null

        val snapshot = try { snapshotProvider() } catch (_: Exception) { null } ?: return null
        if (closed.get() || !isCurrent(snapshot.generation)) return null

        val future: Future<Array<ByteArray>?> = try {
            executor.submit(Callable {
                snapshot.backend.resolve(hostname).mapNotNull { address ->
                    when (address) {
                        is Inet4Address -> address.address.takeIf { it.size == 4 }
                        is Inet6Address -> address.address.takeIf { it.size == 16 }
                        else -> null
                    }
                }.distinctBy { it.contentToString() }.toTypedArray()
                    .takeIf { it.isNotEmpty() }
            })
        } catch (_: RejectedExecutionException) {
            return null
        }

        return try {
            future.get(requestTimeoutMs, TimeUnit.MILLISECONDS)
                .takeIf { !closed.get() && isCurrent(snapshot.generation) }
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

    /** PTR lookup intentionally fails closed until an explicitly routed design exists. */
    fun resolveReverse(@Suppress("UNUSED_PARAMETER") address: ByteArray): String? = null

    override fun close() {
        if (closed.compareAndSet(false, true)) executor.shutdownNow()
    }

    private fun isCurrent(generation: Long): Boolean =
        try { isGenerationCurrent(generation) } catch (_: Exception) { false }

    private fun isValidHostname(hostname: String): Boolean {
        if (hostname.isBlank() || hostname.length > MAX_HOSTNAME_LENGTH) return false
        return hostname.none { it == '\u0000' || it.isWhitespace() }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 2_500L
        const val DEFAULT_WORKERS = 2
        const val DEFAULT_QUEUE_CAPACITY = 8
        const val MAX_HOSTNAME_LENGTH = 253
    }
}
