package vn.unlimit.routing

import java.math.BigInteger
import java.net.Inet4Address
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
                if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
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
        val cidr = IpCidr.parse(address) ?: return false
        val hostAddress = try {
            InetAddress.getByAddress(cidr.addressBytes)
        } catch (_: Exception) {
            return false
        }
        return bypassesIp(hostAddress)
    }
}
