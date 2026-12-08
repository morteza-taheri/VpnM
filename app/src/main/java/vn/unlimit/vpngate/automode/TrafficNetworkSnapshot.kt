package vn.unlimit.vpngate.automode

import vn.unlimit.vpngate.history.NetworkType

/**
 * Physical-network identity captured when a verified Auto Mode tunnel becomes
 * Connected. All traffic samples for that tunnel use this immutable snapshot;
 * a later device network transition cannot relabel the session's history.
 *
 * An unavailable/permission-denied SSID remains null. We deliberately do not
 * retry the read for each sample because that could attach a different SSID.
 */
internal data class TrafficNetworkSnapshot(
    val networkType: NetworkType,
    val wifiSsid: String?,
) {
    companion object {
        fun capture(
            networkType: () -> NetworkType,
            wifiSsid: () -> String?,
        ): TrafficNetworkSnapshot {
            val capturedNetwork = runCatching(networkType).getOrDefault(NetworkType.UNKNOWN)
            val capturedSsid = if (capturedNetwork == NetworkType.WIFI) {
                runCatching(wifiSsid).getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
            return TrafficNetworkSnapshot(capturedNetwork, capturedSsid)
        }
    }
}
