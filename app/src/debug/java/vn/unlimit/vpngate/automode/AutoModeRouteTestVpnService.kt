package vn.unlimit.vpngate.automode

import android.net.VpnService
import android.os.ParcelFileDescriptor

/**
 * Debug-only VPN fixture used by Auto Mode instrumentation.
 *
 * It installs two narrow routes and intentionally does not provide a default
 * route or forward packets. Tests use it only to inspect Android's live VPN
 * owner UID and LinkProperties route snapshot, then stop it immediately.
 */
class AutoModeRouteTestVpnService : VpnService() {

    private var tunnel: ParcelFileDescriptor? = null

    override fun onStartCommand(intent: android.content.Intent?, flags: Int, startId: Int): Int {
        val establishedTunnel = Builder()
            .setSession("VpnM Auto Mode route test")
            .addAddress("10.254.0.2", 32)
            .addRoute("1.1.1.0", 24)
            .addRoute("8.8.8.0", 24)
            .establish()

        tunnel = establishedTunnel
        isEstablished = establishedTunnel != null
        if (establishedTunnel == null) stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isEstablished = false
        runCatching { tunnel?.close() }
        tunnel = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        var isEstablished: Boolean = false
            private set
    }
}
