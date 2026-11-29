package vn.unlimit.vpngate.utils

import de.blinkt.openvpn.core.OpenVPNService
import kittoku.osc.service.SstpVpnService
import vn.unlimit.routing.IpCidr
import vn.unlimit.softether.model.Route
import java.net.InetAddress

/**
 * Validated split-routing snapshot shared by manual and automatic protocol
 * adapters. Domain rules are not approximated with one-time DNS lookups.
 */
object SplitRoutingSettings {
    fun enabled(dataUtil: DataUtil): Boolean =
        dataUtil.getBooleanSetting(DataUtil.SETTING_SPLIT_ROUTING_ENABLED, false)

    fun bypassCidrs(dataUtil: DataUtil): List<String> =
        if (enabled(dataUtil)) dataUtil.getSplitRoutingBypassCidrs() else emptyList()

    fun applyOpenVpn(dataUtil: DataUtil) {
        OpenVPNService.setSplitRoutingBypassCidrs(bypassCidrs(dataUtil))
    }

    fun applySstp(dataUtil: DataUtil) {
        SstpVpnService.setSplitRoutingBypassCidrs(bypassCidrs(dataUtil))
    }

    fun softEtherBypassRoutes(dataUtil: DataUtil): List<Route> =
        bypassCidrs(dataUtil).mapNotNull { value ->
            val cidr = IpCidr.parse(value) ?: return@mapNotNull null
            try {
                Route(InetAddress.getByAddress(cidr.addressBytes).hostAddress, cidr.prefixLength)
            } catch (_: Exception) {
                null
            }
        }
}
