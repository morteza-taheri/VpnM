package vn.unlimit.routing

/**
 * Per-flow domain decision policy for a future TUN/transport adapter.
 *
 * The caller must supply a hostname already attributed to this specific flow
 * by a trusted mechanism. This class deliberately does not infer a hostname
 * from a destination IP or from the DNS cache: multiple hostnames may share a
 * CDN address, and an IP-to-domain set cannot identify an individual flow.
 *
 * Unknown, absent, or malformed hostname context always stays VPN-bound.
 * This policy is not wired to any production VPN engine.
 */
object DomainRoutePolicy {
    enum class Outbound { DIRECT, VPN }

    fun decide(
        flowHostname: String?,
        iranianDomainRules: Collection<DomainRule>,
    ): Outbound {
        if (flowHostname.isNullOrBlank() || iranianDomainRules.isEmpty()) {
            return Outbound.VPN
        }
        val matching = iranianDomainRules.any { rule ->
            rule.matches(flowHostname)
        }
        return if (matching) Outbound.DIRECT else Outbound.VPN
    }
}
