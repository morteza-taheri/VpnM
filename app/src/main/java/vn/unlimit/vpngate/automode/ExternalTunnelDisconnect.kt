package vn.unlimit.vpngate.automode

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import de.blinkt.openvpn.core.OpenVPNService
import kittoku.osc.service.ACTION_VPN_DISCONNECT
import kittoku.osc.service.SstpVpnService
import vn.unlimit.softether.SoftEtherVpnService
import vn.unlimit.vpngate.state.GlobalVpnState
import vn.unlimit.vpngate.state.VpnConnectionStatus

/** Service family named by GlobalVpnTracker, without inventing a transport subtype. */
internal enum class ExternalVpnServiceStack { SOFTETHER, OPENVPN, SSTP }

/**
 * Resolve only protocol labels actually published by the three supported VPN services.
 * Unknown labels fail closed; in particular, L2TP is not mapped to an unrelated service.
 */
internal fun externalVpnServiceStackForTrackerProtocol(protocol: String?): ExternalVpnServiceStack? =
    when (protocol?.trim()?.uppercase()) {
        "SOFTETHER", "SOFTETHER_TCP", "SOFTETHER_UDP" -> ExternalVpnServiceStack.SOFTETHER
        "OPENVPN", "OPENVPN_TCP", "OPENVPN_UDP" -> ExternalVpnServiceStack.OPENVPN
        "SSTP", "MS_SSTP" -> ExternalVpnServiceStack.SSTP
        else -> null
    }

/**
 * Disconnect a tunnel that is visible in the app-wide tracker but is not owned by
 * the current in-memory AutoMode adapter attempt (manual or process-restored session).
 *
 * Every command carries the service's persisted owner token. Each service rechecks
 * that token on receipt, so a delayed button tap cannot disconnect a replacement owner.
 * This intentionally mirrors the notification action's authority instead of using
 * an unscoped stopService() or broadcasting to all VPN engines.
 */
internal object ExternalTunnelDisconnect {
    private const val TAG = "ExternalTunnelDisconnect"

    fun request(context: Context, state: GlobalVpnState): Boolean {
        if (state.status !in setOf(
                VpnConnectionStatus.CONNECTED,
                VpnConnectionStatus.CONNECTING,
                VpnConnectionStatus.DISCONNECTING,
            )
        ) {
            Log.w(TAG, "Refusing external disconnect without an active tracker state")
            return false
        }
        val stack = externalVpnServiceStackForTrackerProtocol(state.protocol)
        if (stack == null) {
            Log.w(TAG, "Refusing external disconnect for unknown protocol label: ${state.protocol}")
            return false
        }
        val appContext = context.applicationContext
        val intent = when (stack) {
            ExternalVpnServiceStack.SOFTETHER -> {
                val owner = SoftEtherVpnService.getPersistedSessionOwnerToken(appContext)
                if (owner.isNullOrBlank()) {
                    Log.w(TAG, "SoftEther tracker state has no persisted service owner")
                    return false
                }
                Intent(appContext, SoftEtherVpnService::class.java)
                    .setAction(SoftEtherVpnService.ACTION_DISCONNECT)
                    .putExtra(SoftEtherVpnService.EXTRA_EXPECTED_SESSION_OWNER_TOKEN, owner)
                    .setData(Uri.parse("vpnm://softether/disconnect/$owner"))
            }
            ExternalVpnServiceStack.OPENVPN -> {
                val owner = OpenVPNService.getPersistedSessionOwnerToken(appContext)
                    ?.takeIf { it.isNotBlank() }
                if (owner == null) {
                    Log.w(TAG, "OpenVPN tracker state has no persisted service owner")
                    return false
                }
                Intent(appContext, OpenVPNService::class.java)
                    .setAction(OpenVPNService.DISCONNECT_VPN)
                    .putExtra(OpenVPNService.EXTRA_EXPECTED_SESSION_OWNER_TOKEN, owner)
                    .setData(Uri.parse("vpnm://openvpn/disconnect/$owner"))
            }
            ExternalVpnServiceStack.SSTP -> {
                val owner = SstpVpnService.getPersistedSessionOwnerToken(appContext)
                if (owner.isNullOrBlank()) {
                    Log.w(TAG, "SSTP tracker state has no persisted service owner")
                    return false
                }
                Intent(appContext, SstpVpnService::class.java)
                    .setAction(ACTION_VPN_DISCONNECT)
                    .putExtra(SstpVpnService.EXTRA_EXPECTED_SESSION_OWNER_TOKEN, owner)
                    .setData(Uri.parse("vpnm://sstp/disconnect/$owner"))
            }
        }
        return try {
            val started = appContext.startService(intent)
            if (started == null) {
                Log.e(TAG, "Android did not accept owner-scoped external disconnect for $stack")
                false
            } else {
                Log.i(TAG, "Dispatched owner-scoped external disconnect for $stack")
                true
            }
        } catch (failure: Throwable) {
            Log.e(TAG, "Could not dispatch owner-scoped external disconnect for $stack", failure)
            false
        }
    }
}
