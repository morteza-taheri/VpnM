package vn.unlimit.softether.engine

import java.net.InetAddress

/**
 * Session-scoped DNS override used only by the isolated SoftEther POC.
 *
 * SoftEther upstream has a single ClientOption.Hostname field. That value is
 * used for the TCP destination lookup, TLS SNI and certificate hostname
 * verification. To reach a numeric IP while preserving the certificate
 * identity, the CFG keeps the DNS hostname and this override answers only the
 * forward lookup for that exact name with the configured address.
 */
internal data class ScopedDnsHostOverride(
    val hostname: String,
    val address: ByteArray
) {
    init {
        require(hostname.isNotBlank() && hostname == hostname.trim()) {
            "DNS override hostname is required and must not contain surrounding whitespace"
        }
        require(address.size == 4 || address.size == 16) {
            "DNS override address must be a packed IPv4 or IPv6 address"
        }
    }

    /** Trailing-dot and case differences are not different TLS identities. */
    fun matches(requestedHostname: String): Boolean {
        val expected = hostname.trimEnd('.')
        val requested = requestedHostname.trim().trimEnd('.')
        return requested.equals(expected, ignoreCase = true)
    }

    fun resolve(requestedHostname: String): Array<InetAddress>? =
        if (matches(requestedHostname)) arrayOf(InetAddress.getByAddress(address.copyOf())) else null
}

/**
 * Wraps a network-scoped backend so only the configured TLS hostname is
 * redirected. All other names keep using the selected physical network.
 */
internal fun ScopedDnsBackend.withHostOverride(
    override: ScopedDnsHostOverride?
): ScopedDnsBackend {
    val delegate = this
    if (override == null) return delegate
    return ScopedDnsBackend { requested ->
        override.resolve(requested) ?: delegate.resolve(requested)
    }
}
