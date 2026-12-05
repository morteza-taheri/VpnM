package vn.unlimit.softether.network

import java.io.IOException
import java.net.Socket

/**
 * Opens an unconnected socket that is explicitly excluded from the VPN and
 * attached to a caller-selected network before any connect/send operation.
 *
 * The caller must supply a network that has independently been verified as a
 * physical, internet-capable, non-VPN network. This class intentionally does
 * not select a network and never connects the socket.
 *
 * The ordering is security-sensitive:
 *   1. create an unconnected socket;
 *   2. require VPN protection to succeed;
 *   3. bind the protected socket to the selected physical network;
 *   4. return it still unconnected for the caller to connect.
 *
 * Any failure closes the socket. There is no fallback to an unprotected or
 * differently-routed socket.
 */
class ProtectedNetworkSocketOpener<N>(
    private val protectFromVpn: (Socket) -> Boolean,
    private val bindToNetwork: (N, Socket) -> Unit,
    private val createSocket: () -> Socket = { Socket() },
) {
    @Throws(IOException::class)
    fun open(network: N): Socket {
        val socket = createSocket()
        try {
            if (socket.isClosed || socket.isConnected) {
                throw IOException("A fresh, unconnected socket is required")
            }

            if (!protectFromVpn(socket)) {
                throw IOException("VpnService.protect() rejected the direct socket")
            }

            if (socket.isClosed || socket.isConnected) {
                throw IOException("Socket became unusable during VPN protection")
            }

            bindToNetwork(network, socket)

            if (socket.isClosed || socket.isConnected) {
                throw IOException("Network binding must leave the socket open and unconnected")
            }

            return socket
        } catch (failure: Exception) {
            runCatching { socket.close() }
            if (failure is IOException) throw failure
            throw IOException("Could not create a protected physical-network socket", failure)
        }
    }
}
