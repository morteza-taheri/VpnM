package vn.unlimit.vpngate.history

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import android.content.pm.PackageManager

/**
 * Opt-in access to the currently connected physical Wi-Fi SSID.
 *
 * This value is local diagnostic metadata only. It is never used for routing,
 * connection decisions, or network classification. If permission is absent,
 * revoked, the physical Wi-Fi is ambiguous, or Android redacts the SSID, this
 * helper returns null and disables the persisted opt-in when permission was
 * revoked.
 */
object WifiSsidAccess {
    private val persistenceMutex = Mutex()

    /**
     * Serialize a history write with SSID opt-out cleanup. Once opt-out has
     * been stored, any earlier write finishes before cleanup and every later
     * write observes the disabled preference while holding the same lock.
     */
    suspend fun <T> withPersistenceLock(block: () -> T): T =
        persistenceMutex.withLock { block() }

    const val SETTING_KEY = "record_wifi_ssid"

    fun isEnabled(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(SETTING_KEY, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putBoolean(SETTING_KEY, enabled)
            .apply()
    }

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED

    /**
     * Returns a normalized SSID only when the user explicitly enabled this
     * feature and Android currently grants the required runtime permission.
     * Permission revocation fails closed and clears the opt-in automatically.
     */
    @Suppress("DEPRECATION")
    fun currentSsid(context: Context?): String? {
        val ctx = context?.applicationContext ?: return null
        if (!isEnabled(ctx)) return null
        if (!hasPermission(ctx)) {
            val app = vn.unlimit.vpngate.App.instance
            if (app != null) app.disableWifiSsidRecording() else setEnabled(ctx, false)
            return null
        }

        return try {
            val manager = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
            val wifiInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // The active network is often the VPN itself. Inspect only
                // physical Wi-Fi transports and refuse ambiguous multi-Wi-Fi state.
                val wifiNetworks = manager.allNetworks.filter { network ->
                    val caps = manager.getNetworkCapabilities(network) ?: return@filter false
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                }
                if (wifiNetworks.size != 1) return null
                manager.getNetworkCapabilities(wifiNetworks.single())
                    ?.transportInfo as? WifiInfo
            } else {
                val wifi = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                wifi?.connectionInfo
            } ?: return null

            val raw = wifiInfo.ssid ?: return null
            if (raw == WifiManager.UNKNOWN_SSID || raw.equals("<unknown ssid>", true)) return null
            val normalized = raw.removeSurrounding("\"", "\"").trim()
            normalized.takeIf { it.isNotEmpty() && it != WifiManager.UNKNOWN_SSID }
                ?.take(128)
        } catch (_: SecurityException) {
            // OEM implementations can still redact/deny this field despite a
            // granted permission. Never let this affect the VPN connection.
            null
        } catch (_: RuntimeException) {
            null
        }
    }
}
