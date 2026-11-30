package vn.unlimit.routing

import java.net.Inet6Address
import java.net.InetAddress

/**
 * Strict numeric IP network. Hostnames are never resolved during parsing.
 */
class IpCidr private constructor(
    address: ByteArray,
    val prefixLength: Int
) {
    private val network: ByteArray = mask(address, prefixLength)
    val isIpv4: Boolean = address.size == 4
    val addressBytes: ByteArray get() = network.clone()

    fun contains(address: InetAddress): Boolean {
        val candidate = address.address
        if (candidate.size != network.size) return false
        return mask(candidate, prefixLength).contentEquals(network)
    }

    fun contains(other: IpCidr): Boolean {
        if (network.size != other.network.size || prefixLength > other.prefixLength) return false
        return mask(other.network, prefixLength).contentEquals(network)
    }

    /** Returns the two canonical child networks, or an empty list for a host route. */
    fun split(): List<IpCidr> {
        val maxPrefix = network.size * 8
        if (prefixLength >= maxPrefix) return emptyList()
        val nextPrefix = prefixLength + 1
        val left = network.clone()
        val right = network.clone()
        val byteIndex = prefixLength / 8
        val bit = 7 - (prefixLength % 8)
        right[byteIndex] = (right[byteIndex].toInt() or (1 shl bit)).toByte()
        return listOf(IpCidr(left, nextPrefix), IpCidr(right, nextPrefix))
    }

    /**
     * Subtracts one network from this network. The result is a minimal set of
     * non-overlapping CIDRs representing this network minus [excluded].
     */
    fun subtract(excluded: IpCidr): List<IpCidr> {
        if (network.size != excluded.network.size || !overlaps(excluded)) return listOf(this)
        if (excluded.contains(this)) return emptyList()
        if (!contains(excluded)) return listOf(this)

        val children = split()
        if (children.isEmpty()) return emptyList()
        val containingChild = children.firstOrNull { it.contains(excluded) }
            ?: return listOf(this)
        val sibling = children.first { it != containingChild }
        return listOf(sibling) + containingChild.subtract(excluded)
    }

    fun overlaps(other: IpCidr): Boolean {
        if (network.size != other.network.size) return false
        val commonPrefix = minOf(prefixLength, other.prefixLength)
        return mask(network, commonPrefix).contentEquals(mask(other.network, commonPrefix))
    }

    override fun equals(other: Any?): Boolean =
        other is IpCidr && prefixLength == other.prefixLength && network.contentEquals(other.network)

    override fun hashCode(): Int = 31 * network.contentHashCode() + prefixLength

    override fun toString(): String =
        "${InetAddress.getByAddress(network).hostAddress}/$prefixLength"

    companion object {
        fun parse(value: String): IpCidr? {
            val text = value.trim()
            if (text.isEmpty() || text.startsWith("#") || text.any { it.isWhitespace() }) return null
            val pieces = text.split('/')
            if (pieces.size !in 1..2 || pieces[0].isEmpty()) return null
            val address = parseNumericAddress(pieces[0]) ?: return null
            val maxPrefix = address.size * 8
            val prefix = if (pieces.size == 1) maxPrefix else
                pieces[1].toIntOrNull()?.takeIf { it in 0..maxPrefix } ?: return null
            return IpCidr(address, prefix)
        }

        private fun parseNumericAddress(text: String): ByteArray? {
            if (text.contains(':')) {
                if (text.contains('%')) return null
                return try {
                    val parsed = InetAddress.getByName(text)
                    parsed.address.takeIf { parsed is Inet6Address && it.size == 16 }
                } catch (_: Exception) {
                    null
                }
            }

            val octets = text.split('.')
            if (octets.size != 4) return null
            val values = IntArray(4)
            for (i in 0..3) {
                val part = octets[i]
                // Leading zeroes are ambiguous across IP parsers (octal vs
                // decimal). Reject them rather than silently changing a rule.
                if (part.isEmpty() || part.length > 3 ||
                    (part.length > 1 && part[0] == '0') ||
                    !part.all { it in '0'..'9' }
                ) return null
                values[i] = part.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
            }
            return ByteArray(4) { values[it].toByte() }
        }

        private fun mask(address: ByteArray, prefix: Int): ByteArray {
            val result = address.clone()
            val fullBytes = prefix / 8
            val remainingBits = prefix % 8
            if (remainingBits > 0 && fullBytes < result.size) {
                val bitMask = (0xff shl (8 - remainingBits)) and 0xff
                result[fullBytes] = (result[fullBytes].toInt() and bitMask).toByte()
            }
            val firstZero = fullBytes + if (remainingBits > 0) 1 else 0
            for (i in firstZero until result.size) result[i] = 0
            return result
        }
    }
}

/** Immutable rule snapshot consumed by protocol adapters. */
data class SplitRoutingRules(
    val enabled: Boolean = false,
    val domainRules: Set<DomainRule> = emptySet(),
    val ipRules: Set<IpCidr> = emptySet()
) {
    fun bypassesDomain(hostname: String): Boolean =
        enabled && domainRules.any { it.matches(hostname) }

    fun bypassesIp(address: InetAddress): Boolean =
        enabled && ipRules.any { it.contains(address) }

    fun bypassesIpLiteral(address: String): Boolean {
        // This API is for a single numeric address, not a CIDR network. A
        // CIDR must be evaluated against an actual destination address.
        if (address.contains('/')) return false
        val cidr = IpCidr.parse(address) ?: return false
        val hostPrefix = if (cidr.isIpv4) 32 else 128
        if (cidr.prefixLength != hostPrefix) return false
        val hostAddress = try {
            InetAddress.getByAddress(cidr.addressBytes)
        } catch (_: Exception) {
            return false
        }
        return bypassesIp(hostAddress)
    }
}
