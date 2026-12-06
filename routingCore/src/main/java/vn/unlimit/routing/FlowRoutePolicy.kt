package vn.unlimit.routing

/**
 * Identity of one outbound TCP/UDP flow observed at the TUN boundary.
 *
 * This key intentionally includes both addresses and ports. A destination IP
 * alone is not a domain identity and is unsafe for shared-CDN routing.
 */
data class IpFlowKey(
    val ipVersion: Int,
    val transport: IpPacketMetadataParser.Transport,
    val sourceAddress: String,
    val sourcePort: Int,
    val destinationAddress: String,
    val destinationPort: Int,
) {
    companion object {
        fun from(packet: IpPacketMetadataParser.Metadata): IpFlowKey? {
            if (packet.transport !in setOf(
                    IpPacketMetadataParser.Transport.TCP,
                    IpPacketMetadataParser.Transport.UDP,
                ) || packet.isFragmented
            ) return null
            val sourcePort = packet.sourcePort ?: return null
            val destinationPort = packet.destinationPort ?: return null
            return IpFlowKey(
                ipVersion = packet.ipVersion,
                transport = packet.transport,
                sourceAddress = packet.sourceAddress,
                sourcePort = sourcePort,
                destinationAddress = packet.destinationAddress,
                destinationPort = destinationPort,
            )
        }
    }
}

/**
 * Domain evidence that a future flow tracker has explicitly bound to one
 * five-tuple. Creating this object is a responsibility of the packet/stream
 * attribution layer; a DNS IP cache must never be promoted to this evidence.
 */
data class FlowDomainEvidence(
    val flow: IpFlowKey,
    val hostname: String,
    val observedAtMillis: Long,
    val expiresAtMillis: Long,
)

/**
 * Strict per-flow routing gate. Any missing, stale, future-dated, malformed,
 * or mismatched evidence remains VPN-bound. No DNS/IP-only inference occurs.
 */
object FlowRoutePolicy {
    fun decide(
        packet: IpPacketMetadataParser.Metadata,
        evidence: FlowDomainEvidence?,
        iranianRules: Collection<DomainRule>,
        nowMillis: Long = System.currentTimeMillis(),
    ): DomainRoutePolicy.Outbound {
        if (iranianRules.isEmpty() || evidence == null) return DomainRoutePolicy.Outbound.VPN
        val flow = IpFlowKey.from(packet) ?: return DomainRoutePolicy.Outbound.VPN
        if (flow != evidence.flow) return DomainRoutePolicy.Outbound.VPN
        if (evidence.observedAtMillis < 0L ||
            evidence.expiresAtMillis <= evidence.observedAtMillis ||
            nowMillis < evidence.observedAtMillis ||
            nowMillis >= evidence.expiresAtMillis
        ) return DomainRoutePolicy.Outbound.VPN

        val hostname = DomainRule.exact(evidence.hostname)?.value
            ?: return DomainRoutePolicy.Outbound.VPN
        return if (iranianRules.any { it.matches(hostname) }) {
            DomainRoutePolicy.Outbound.DIRECT
        } else {
            DomainRoutePolicy.Outbound.VPN
        }
    }
}
