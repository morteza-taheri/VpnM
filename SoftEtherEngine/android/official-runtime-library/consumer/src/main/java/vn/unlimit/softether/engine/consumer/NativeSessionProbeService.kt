package vn.unlimit.softether.engine.consumer

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import java.util.concurrent.atomic.AtomicInteger

/**
 * Test-only socket callback host. It deliberately does not call VpnService.protect()
 * or bind a real network: the native lifecycle probe connects only to loopback and
 * must never create a VPN tunnel or contact an external host.
 */
class NativeSessionProbeService : Service() {
    inner class LocalBinder : Binder() {
        val service: NativeSessionProbeService
            get() = this@NativeSessionProbeService
    }

    private val callbackCount = AtomicInteger(0)

    /** Exact method signature looked up by the isolated JNI socket adapter. */
    fun protectAndBindSocket(fd: Int): Boolean {
        if (fd < 0) return false
        callbackCount.incrementAndGet()
        return true
    }

    fun socketCallbackCount(): Int = callbackCount.get()

    override fun onBind(intent: Intent?): IBinder = LocalBinder()
}
