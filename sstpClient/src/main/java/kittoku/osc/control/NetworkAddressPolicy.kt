package kittoku.osc.control

import java.net.Inet6Address
import java.net.InetAddress

/**
 * True only for globally routable IPv6 unicast addresses.
 *
 * Android's InetAddress.isSiteLocalAddress() does not classify fc00::/7
 * Unique Local Addresses as site-local, so explicitly reject ULA in addition
 * to loopback, link-local and unspecified addresses.
 */
internal fun isGlobalIpv6Address(address: InetAddress): Boolean {
    if (address !is Inet6Address ||
        address.isAnyLocalAddress ||
        address.isLinkLocalAddress ||
        address.isLoopbackAddress ||
        address.isMulticastAddress ||
        address.isSiteLocalAddress
    ) return false

    val first = address.address[0].toInt() and 0xff
    return first !in 0xfc..0xfd
}
