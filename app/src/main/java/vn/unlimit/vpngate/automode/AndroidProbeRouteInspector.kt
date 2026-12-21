package vn.unlimit.vpngate.automode

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.Process

/**
 * Reads route eligibility from the one VPN Network positively attributed to
 * this application. Null means ownership cannot be established; an empty
 * ProbeTargets means ownership is known but none of the configured endpoints
 * is routed through that VPN.
 *
 * This is deliberately a snapshot reader. Call it for every probe attempt so
 * a network handover or changed VPN route table cannot leave stale eligibility
 * attached to the connected watcher.
 */
internal class AndroidProbeRouteInspector(context: Context) {

    private val connectivity =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)

    fun eligibleTargets(): ProbeTargets? {
        if (Build.VERSION.SDK_INT < OwnedVpnDecision.MIN_SDK_FOR_OWNER_UID) return null
        val manager = connectivity ?: return null
        val ownedNetworks = manager.allNetworks.filter { network ->
            val capabilities = runCatching { manager.getNetworkCapabilities(network) }.getOrNull()
                ?: return@filter false
            if (!capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                return@filter false
            }
            val ownerUid = VpnOwnerUidReader.read(capabilities, Build.VERSION.SDK_INT)
                ?: return@filter false
            ownerUid == Process.myUid()
        }
        // Multiple matches are not a safe basis for choosing a route table.
        if (ownedNetworks.size != 1) return null
        val linkProperties = runCatching { manager.getLinkProperties(ownedNetworks.single()) }
            .getOrNull() ?: return null
        val routes = linkProperties.routes.mapNotNull { route ->
            val address = route.destination.address?.hostAddress ?: return@mapNotNull null
            ProbeRouteEligibility.Route(
                destinationAddress = address,
                prefixLength = route.destination.prefixLength,
                routeType = route.type,
            )
        }
        val tcp = ProbeRouteEligibility.eligibleTargets(
            TunnelLivenessProbe.DEFAULT_TARGETS.map { it.first },
            routes,
        ).map { host -> host to TunnelLivenessProbe.DEFAULT_PROBE_PORT }
        val udp = ProbeRouteEligibility.eligibleTargets(
            TunnelLivenessProbe.DEFAULT_UDP_TARGETS.map { it.first },
            routes,
        ).map { host -> host to 53 }
        return ProbeTargets(tcp = tcp, udp = udp)
    }
}
