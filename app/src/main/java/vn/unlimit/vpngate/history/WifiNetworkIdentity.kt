package vn.unlimit.vpngate.history

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Best-effort identity for the currently connected physical Wi-Fi network.
 *
 * SSID access is intentionally optional: Android may redact it when location
 * permission/location services are unavailable. In that case callers receive
 * null and must keep using the generic Wi-Fi profile. No permission is
 * requested here, no BSSID is read, and no SSID is written to logs.
 */
object WifiNetworkIdentity {

    fun currentSsid(context: Context?): String? {
        val ctx = context?.applicationContext ?: return null
        if (ContextCompat.checkSelfPermission(
                ctx,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) != PackageManager.PERMISSION_GRANTED
        ) return null

        return runCatching {
            val manager = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null

            val active = manager.activeNetwork
            val activeCaps = active?.let(manager::getNetworkCapabilities)
            val activeWifi = activeCaps
                ?.takeIf { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }
                ?.let { it.transportInfo as? WifiInfo }
                ?.ssid
                ?.normalizeSsid()
            if (activeWifi != null) return activeWifi

            // When our VPN is the active network, inspect physical Wi-Fi
            // transports. Only accept a single candidate; never guess between
            // multiple simultaneous Wi-Fi networks.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                @Suppress("DEPRECATION")
                val wifiInfos = manager.allNetworks.mapNotNull { network ->
                    val caps = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
                    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    ) return@mapNotNull null
                    (caps.transportInfo as? WifiInfo)?.ssid?.normalizeSsid()
                }.distinct()
                if (wifiInfos.size == 1) return wifiInfos.single()
                if (wifiInfos.size > 1) return null
            }

            // Older Android versions do not expose WifiInfo through
            // NetworkCapabilities.transportInfo.
            @Suppress("DEPRECATION")
            val wifiManager = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            wifiManager?.connectionInfo?.ssid?.normalizeSsid()
        }.getOrNull()
    }

    private fun String?.normalizeSsid(): String? = this
        ?.trim()
        ?.removeSurrounding("\"")
        ?.takeIf {
            it.isNotEmpty() &&
                !it.equals("<unknown ssid>", ignoreCase = true) &&
                !it.equals("unknown ssid", ignoreCase = true) &&
                it != "0x"
        }
}
