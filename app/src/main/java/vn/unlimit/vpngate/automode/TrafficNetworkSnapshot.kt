package vn.unlimit.vpngate.automode

import vn.unlimit.vpngate.history.NetworkType

/**
 * Immutable physical-network identity for Auto Mode telemetry and history.
 *
 * A verified tunnel captures one snapshot for its connected-session events and
 * traffic samples. Each protocol attempt captures its own snapshot before the
 * dial begins. A later Wi-Fi/cellular transition therefore cannot relabel an
 * earlier attempt or an already-established tunnel's loss/quality events.
 *
 * An unavailable/permission-denied SSID remains null. We deliberately do not
 * retry the read for an event because that could attach a different SSID.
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
