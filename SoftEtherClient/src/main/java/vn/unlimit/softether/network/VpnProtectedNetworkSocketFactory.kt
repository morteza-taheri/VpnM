package vn.unlimit.softether.network

import android.net.Network
import android.net.VpnService
import java.net.Socket

/**
 * Android adapter for opening a socket on a verified physical Network.
 *
 * This is infrastructure only: it is not wired into a production packet
 * relay. Callers must obtain and validate the physical Network separately.
 */
class VpnProtectedNetworkSocketFactory(
    private val vpnService: VpnService,
) {
    fun open(network: Network): Socket =
        ProtectedNetworkSocketOpener(
            protectFromVpn = { socket -> vpnService.protect(socket) },
            bindToNetwork = { physicalNetwork, socket ->
                physicalNetwork.bindSocket(socket)
            },
        ).open(network)
}
