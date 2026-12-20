package vn.unlimit.softether.network

/**
 * Serializes underlay selection changes with the protect+bind sequence for
 * native-created sockets. The supplied lock must also guard the owner's
 * candidate-network map so selection and binding observe one coherent state.
 *
 * The lock is deliberately released before callers perform reconnect/teardown.
 */
internal class PhysicalNetworkSocketBindingGate<N : Any>(
    private val lock: Any,
) {
    private var selectedNetwork: N? = null

    data class Change<N : Any>(
        val previous: N?,
        val current: N?,
    )

    fun currentNetwork(): N? = synchronized(lock) { selectedNetwork }

    fun updateSelectedNetwork(next: N?): Change<N>? = synchronized(lock) {
        val previous = selectedNetwork
        if (previous == next) {
            null
        } else {
            selectedNetwork = next
            Change(previous, next)
        }
    }

    /**
     * Holds the selection lock until both VpnService protection and binding to
     * the selected physical Network complete. Any failure is fail-closed.
     */
    fun protectAndBind(
        fd: Int,
        protect: (Int) -> Boolean,
        bind: (N, Int) -> Unit,
    ): Boolean = synchronized(lock) {
        if (fd < 0) return@synchronized false
        val network = selectedNetwork ?: return@synchronized false

        try {
            if (!protect(fd)) return@synchronized false
            bind(network, fd)
            true
        } catch (_: Exception) {
            false
        }
    }
}
