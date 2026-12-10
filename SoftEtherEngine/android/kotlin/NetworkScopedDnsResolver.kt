package vn.unlimit.softether.engine

import android.net.Network

/** Android adapter. Network.getAllByName is API 21+, compatible with min API 24. */
internal class AndroidNetworkDnsBackend(private val network: Network) : ScopedDnsBackend {
    override fun resolve(hostname: String) = network.getAllByName(hostname)
}

/** Captures a selected Network and generation without retaining the Service. */
internal fun androidDnsSnapshot(network: Network?, generation: Long): ScopedDnsSnapshot? =
    network?.let { ScopedDnsSnapshot(generation, AndroidNetworkDnsBackend(it)) }
