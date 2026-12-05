package vn.unlimit.softether.network

import android.net.Network
import android.net.VpnService
import java.io.IOException
import java.net.Socket

/**
 * Opens a TCP socket whose route is selected by the supplied Android Network.
 *
 * Android exposes a Network-specific SocketFactory for TCP sockets; unlike
 * Network.bindSocket(), it does not require access to a Socket's hidden file
 * descriptor. The factory creates an unconnected socket already associated
 * with [network]. We immediately call VpnService.protect() before returning
 * it, and the caller must not connect it before this method completes.
 *
 * This is infrastructure only: it is not wired into a production packet
 * relay. Callers must independently verify that [network] is a physical,
 * internet-capable, non-VPN network.
 */
class VpnProtectedNetworkSocketFactory(
    private val vpnService: VpnService,
) {
    @Throws(IOException::class)
    fun open(network: Network): Socket =
        ProtectedNetworkSocketOpener<Network>(
            createSocket = { network.socketFactory.createSocket() },
            protectFromVpn = { socket -> vpnService.protect(socket) },
            // Network.socketFactory has already selected the requested
            // network. Keep the shared opener's final validation step while
            // avoiding unsupported Socket-level Network.bindSocket APIs.
            bindToNetwork = { _, socket ->
                if (socket.isClosed || socket.isConnected) {
                    throw IOException("Network socket must remain open and unconnected")
                }
            },
        ).open(network)
}
