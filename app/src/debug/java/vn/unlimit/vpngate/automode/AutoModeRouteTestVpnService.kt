package vn.unlimit.vpngate.automode

import android.net.IpPrefix
import java.net.InetAddress
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor

/**
 * Debug-only VPN fixture used by Auto Mode instrumentation.
 *
 * On API 33+, it installs a default VPN route with a more-specific excluded
 * prefix. Older supported test APIs retain the narrow-route fixture. It does
 * not forward packets; tests inspect live owner UID and LinkProperties only.
 */
class AutoModeRouteTestVpnService : VpnService() {

    private var tunnel: ParcelFileDescriptor? = null

    override fun onStartCommand(intent: android.content.Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            closeTunnel()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val builder = Builder()
            .setSession("VpnM Auto Mode route test")
            .addAddress("10.254.0.2", 32)

        if (Build.VERSION.SDK_INT >= 33) {
            // A default VPN route plus a more-specific THROW route exercises
            // the same include/exclude semantics used by production split routing.
            builder.addRoute("0.0.0.0", 0)
                .excludeRoute(IpPrefix(InetAddress.getByName("1.1.1.0"), 24))
        } else {
            builder.addRoute("1.1.1.0", 24)
                .addRoute("8.8.8.0", 24)
        }

        val establishedTunnel = builder.establish()

        tunnel = establishedTunnel
        isEstablished = establishedTunnel != null
        if (establishedTunnel == null) stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun closeTunnel() {
        isEstablished = false
        runCatching { tunnel?.close() }
        tunnel = null
    }

    override fun onDestroy() {
        closeTunnel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "vn.unlimit.vpngate.automode.action.STOP_ROUTE_TEST_VPN"

        @Volatile
        var isEstablished: Boolean = false
            private set
    }
}
