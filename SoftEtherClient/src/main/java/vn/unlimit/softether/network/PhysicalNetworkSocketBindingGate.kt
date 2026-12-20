package vn.unlimit.softether.network

/**
 * Tracks the selected physical underlay and rejects native sockets whose
 * protect+bind operation overlaps an underlay change.
 *
 * The supplied lock also guards the owner's candidate-network map. Android
 * Binder calls (VpnService.protect / Network.bindSocket) are deliberately made
 * outside that lock; a generation check validates the snapshot afterwards.
 */
internal class PhysicalNetworkSocketBindingGate<N : Any>(
    private val lock: Any,
) {
    private var selectedNetwork: N? = null
    private var generation: Long = 0

    data class Change<N : Any>(
        val previous: N?,
        val current: N?,
    )

    private data class Snapshot<N : Any>(
        val network: N,
        val generation: Long,
    )

    fun currentNetwork(): N? = synchronized(lock) { selectedNetwork }

    fun updateSelectedNetwork(next: N?): Change<N>? = synchronized(lock) {
        val previous = selectedNetwork
        if (previous == next) {
            null
        } else {
            selectedNetwork = next
            generation++
            Change(previous, next)
        }
    }

    /**
     * Captures a coherent underlay snapshot, performs Binder operations without
     * holding the selection lock, then rejects the socket if selection changed.
     * The native callback must close the fd when false is returned.
     */
    fun protectAndBind(
        fd: Int,
        protect: (Int) -> Boolean,
        bind: (N, Int) -> Unit,
    ): Boolean {
        if (fd < 0) return false
        val snapshot = synchronized(lock) {
            val network = selectedNetwork ?: return false
            Snapshot(network, generation)
        }

        try {
            if (!protect(fd)) return false
            bind(snapshot.network, fd)
        } catch (_: Exception) {
            return false
        }

        return synchronized(lock) {
            generation == snapshot.generation && selectedNetwork == snapshot.network
        }
    }
}
