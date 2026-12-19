package vn.unlimit.softether.engine

import android.net.Network

/** Android adapter. Network.getAllByName is API 21+, compatible with min API 24. */
internal class AndroidNetworkDnsBackend(private val network: Network) : ScopedDnsBackend {
    override fun resolve(hostname: String) = network.getAllByName(hostname)
}

/** Captures a selected Network and generation without retaining the Service. */
internal fun androidDnsSnapshot(network: Network?, generation: Long): ScopedDnsSnapshot? =
    network?.let { ScopedDnsSnapshot(generation, AndroidNetworkDnsBackend(it)) }

/**
 * Updates the platform-neutral DNS network state from the service's already
 * validated, non-VPN physical-network selection. Passing null invalidates all
 * snapshots belonging to the previous selected network.
 */
internal fun updateAndroidDnsNetwork(
    state: ScopedDnsNetworkState,
    network: Network?,
    hostOverride: ScopedDnsHostOverride? = null
): Long = state.replace(
    network?.let { AndroidNetworkDnsBackend(it).withHostOverride(hostOverride) }
)
