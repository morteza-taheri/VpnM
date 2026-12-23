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
 * Resolve the service that really owns the external tunnel.
 *
 * SoftEther's native session can outlive a stale/missing GlobalVpnTracker publication.
 * In that case the tracker may already show a failed OpenVPN retry while SoftEther is
 * still forwarding packets. Prefer the live SoftEther service state when its persisted
 * owner is present; this is also the safe handoff target before starting another engine.
 */
internal fun externalVpnServiceStackForDisconnect(
    state: GlobalVpnState,
    softEtherServiceState: String?,
    hasSoftEtherOwner: Boolean,
): ExternalVpnServiceStack? {
    val softEtherStillOwnsTunnel = hasSoftEtherOwner && softEtherServiceState in setOf(
        SoftEtherVpnService.STATE_CONNECTED,
        SoftEtherVpnService.STATE_CONNECTING,
        SoftEtherVpnService.STATE_TLS_HANDSHAKE,
        SoftEtherVpnService.STATE_PROTOCOL_HANDSHAKE,
        SoftEtherVpnService.STATE_AUTHENTICATING,
        SoftEtherVpnService.STATE_SESSION_SETUP,
        SoftEtherVpnService.STATE_DISCONNECTING,
    )
    if (softEtherStillOwnsTunnel) return ExternalVpnServiceStack.SOFTETHER

    if (state.status !in setOf(
            VpnConnectionStatus.CONNECTED,
            VpnConnectionStatus.CONNECTING,
            VpnConnectionStatus.DISCONNECTING,
        )
    ) return null

    return externalVpnServiceStackForTrackerProtocol(state.protocol)
}

/**
 * Disconnect a tunnel that is visible in the app-wide tracker or is still owned by
 * a live SoftEther service, but is not owned by the current in-memory AutoMode attempt.
 *
 * Every command carries the service's persisted owner token. Each service rechecks
 * that token on receipt, so a delayed button tap cannot disconnect a replacement owner.
 * This intentionally avoids unscoped stopService() and broadcast disconnects.
 */
internal object ExternalTunnelDisconnect {
    private const val TAG = "ExternalTunnelDisconnect"

    fun request(context: Context, state: GlobalVpnState): Boolean {
        val appContext = context.applicationContext
        val softEtherOwner = SoftEtherVpnService.getPersistedSessionOwnerToken(appContext)
        val stack = externalVpnServiceStackForDisconnect(
            state = state,
            softEtherServiceState = SoftEtherVpnService.currentState,
            hasSoftEtherOwner = !softEtherOwner.isNullOrBlank(),
        )
        if (stack == null) {
            Log.w(
                TAG,
                "Refusing external disconnect: tracker=${state.status}/${state.protocol}, " +
                    "softether=${SoftEtherVpnService.currentState}, ownerPresent=${!softEtherOwner.isNullOrBlank()}",
            )
            return false
        }
        Log.i(
            TAG,
            "Resolved external disconnect owner: stack=$stack tracker=${state.status}/${state.protocol}, " +
                "softether=${SoftEtherVpnService.currentState}",
        )
        val intent = when (stack) {
            ExternalVpnServiceStack.SOFTETHER -> {
                val owner = softEtherOwner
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
