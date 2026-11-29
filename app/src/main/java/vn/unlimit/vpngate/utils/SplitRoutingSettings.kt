package vn.unlimit.vpngate.utils

import android.os.Build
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
    private const val MAX_EFFECTIVE_CIDRS = 4096
    fun enabled(dataUtil: DataUtil): Boolean =
        dataUtil.getBooleanSetting(DataUtil.SETTING_SPLIT_ROUTING_ENABLED, false)

    fun bypassCidrs(dataUtil: DataUtil, context: android.content.Context): List<String> {
        if (!enabled(dataUtil)) return emptyList()
        val manual = dataUtil.getSplitRoutingBypassCidrs()
        val iran = if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            dataUtil.getBooleanSetting(DataUtil.SETTING_SPLIT_ROUTING_USE_IRAN_IPS, false)
        ) {
            IranIpRulesRepository(context).loadCachedSnapshot()?.allCidrs.orEmpty()
        } else {
            emptyList()
        }
        val combined = (manual + iran).distinct()
        // Never truncate a country feed into a silently incomplete ruleset.
        // Oversized snapshots are rejected as a whole; the tunnel keeps its
        // ordinary full-VPN route policy.
        return combined.takeIf { it.size <= MAX_EFFECTIVE_CIDRS } ?: emptyList()
    }

    fun applyOpenVpn(dataUtil: DataUtil, context: android.content.Context) {
        OpenVPNService.setSplitRoutingBypassCidrs(bypassCidrs(dataUtil, context))
    }

    fun applySstp(dataUtil: DataUtil, context: android.content.Context) {
        SstpVpnService.setSplitRoutingBypassCidrs(bypassCidrs(dataUtil, context))
    }

    fun softEtherBypassRoutes(dataUtil: DataUtil, context: android.content.Context): List<Route> =
        bypassCidrs(dataUtil, context).mapNotNull { value ->
            val cidr = IpCidr.parse(value) ?: return@mapNotNull null
            try {
                Route(InetAddress.getByAddress(cidr.addressBytes).hostAddress, cidr.prefixLength)
            } catch (_: Exception) {
                null
            }
        }
}
