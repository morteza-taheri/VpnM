package vn.unlimit.softether.engine

import java.net.Inet6Address
import java.net.InetAddress

/**
 * The address portion of the native SoftEther DHCP/RA result needed to create
 * the Android VpnService interface. DNS and route policy deliberately remain
 * owned by VpnM's ConnectionConfig; DHCP DNS/gateway/classless-route metadata
 * must not silently replace the app's configured DNS or split-routing policy.
 */
internal data class OfficialSoftEtherNegotiatedAddresses(
    val ipv4Address: String?,
    val ipv4PrefixLength: Int?,
    val ipv6Address: String?,
    val ipv6PrefixLength: Int?,
    /** Routed RA/static prefix returned by native IPv6 info, if present. */
    val ipv6RoutedPrefix: String?
)

/**
 * Validates the exact array contracts exported by the pinned official JNI:
 *
 * IPv4: {address, dotted mask, gateway, DNS1, DNS2, classless routes}
 * IPv6: {client address, prefix length, router, routed prefix, DNS}
 *
 * Only interface addresses/prefixes are mapped here. Existing VpnM DNS,
 * included routes, bypass routes, and app exclusions remain untouched.
 */
internal object OfficialSoftEtherNegotiatedAddressMapper {
    fun map(
        ipv4Info: Array<String>?,
        ipv6Info: Array<String>?,
        useIpv4: Boolean,
        useIpv6: Boolean
    ): OfficialSoftEtherNegotiatedAddresses {
        require(useIpv4 || useIpv6) { "At least one IP address family must be enabled" }

        val ipv4 = if (useIpv4) {
            require(ipv4Info != null && ipv4Info.size == 6) {
                "Official IPv4 configuration must contain exactly six fields"
            }
            val address = ipv4Info[0]
            val mask = ipv4Info[1]
            require(isIpv4Literal(address)) { "Negotiated IPv4 address is missing or malformed" }
            val prefix = ipv4MaskPrefix(mask)
                ?: throw IllegalArgumentException("Negotiated IPv4 subnet mask is missing or non-contiguous")
            address to prefix
        } else {
            null
        }

        val ipv6 = if (useIpv6) {
            require(ipv6Info != null && ipv6Info.size == 5) {
                "Official IPv6 configuration must contain exactly five fields"
            }
            val address = ipv6Info[0]
            require(address.isEmpty() || isIpv6Literal(address)) {
                "Negotiated IPv6 address is malformed"
            }
            val prefix = ipv6Info[1].toIntOrNull()
            require(prefix != null && prefix in 0..128) {
                "Negotiated IPv6 prefix length is missing or outside 0..128"
            }
            val routedPrefix = ipv6Info[3]
            require(routedPrefix.isEmpty() || isIpv6Literal(routedPrefix)) {
                "Negotiated IPv6 routed prefix is malformed"
            }
            // The Android VpnService interface needs an explicit IPv6 address.
            // A router/prefix-only RA can be useful to the native L3 state machine,
            // but this service cannot safely mirror the native link-local identity
            // because the JNI contract does not export that address. Reject it here
            // instead of accepting a configuration that will fail later at Builder.
            require(address.isNotEmpty()) {
                "IPv6 router/prefix was learned but the hub did not grant an autonomous client address"
            }
            Triple(address, prefix, routedPrefix.ifEmpty { null })
        } else {
            null
        }

        return OfficialSoftEtherNegotiatedAddresses(
            ipv4Address = ipv4?.first,
            ipv4PrefixLength = ipv4?.second,
            ipv6Address = ipv6?.first,
            ipv6PrefixLength = ipv6?.second,
            ipv6RoutedPrefix = ipv6?.third
        )
    }

    private fun ipv4MaskPrefix(mask: String): Int? {
        if (!isIpv4Literal(mask)) return null
        val bits = mask.split('.').fold(0L) { value, octet ->
            (value shl 8) or octet.toLong()
        }
        val inverted = bits.inv() and 0xFFFF_FFFFL
        if ((inverted and (inverted + 1L)) != 0L) return null
        return java.lang.Long.bitCount(bits).toInt()
    }

    private fun isIpv4Literal(value: String): Boolean {
        val octets = value.split('.')
        if (octets.size != 4) return false
        return octets.all { part ->
            part.isNotEmpty() &&
                part.length <= 3 &&
                part.all { it in '0'..'9' } &&
                (part.length == 1 || part[0] != '0') &&
                (part.toIntOrNull() ?: -1) in 0..255
        }
    }

    private fun isIpv6Literal(value: String): Boolean {
        if (value.isEmpty() || ':' !in value || '%' in value ||
            value.any { it !in "0123456789abcdefABCDEF:." }
        ) return false
        return try {
            InetAddress.getByName(value) is Inet6Address
        } catch (_: Exception) {
            false
        }
    }
}
