package vn.unlimit.softether.engine

import java.util.concurrent.atomic.AtomicReference

/**
 * Atomic owner for the selected physical-network DNS backend and its generation.
 *
 * Replace the backend whenever the selected physical Network changes. A snapshot
 * keeps the backend immutable for an in-flight lookup, while isCurrent() rejects
 * results from a superseded network. clear() invalidates outstanding snapshots.
 *
 * This is platform-neutral; the Android service/adapter decides which validated,
 * non-VPN Network is eligible and supplies its ScopedDnsBackend.
 */
internal class ScopedDnsNetworkState {
    private data class State(
        val generation: Long,
        val backend: ScopedDnsBackend?
    )

    private val state = AtomicReference(State(generation = 0L, backend = null))

    /** Atomically replace or clear the selected backend and advance generation. */
    fun replace(backend: ScopedDnsBackend?): Long =
        state.updateAndGet { previous ->
            State(generation = previous.generation + 1L, backend = backend)
        }.generation

    /** Immutable snapshot for one lookup, or null when no physical network is selected. */
    fun snapshot(): ScopedDnsSnapshot? {
        val current = state.get()
        val backend = current.backend ?: return null
        return ScopedDnsSnapshot(current.generation, backend)
    }

    /** True only while this generation still represents a selected backend. */
    fun isCurrent(generation: Long): Boolean {
        val current = state.get()
        return current.backend != null && current.generation == generation
    }

    /** Invalidates the current backend and every snapshot created before this call. */
    fun clear(): Long = replace(null)
}
