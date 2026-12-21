package vn.unlimit.softether.engine.consumer

import android.content.Intent
import android.net.VpnService
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import java.io.FileDescriptor

/**
 * Test-only owner of a real Android VpnService TUN descriptor.
 *
 * This fixture does not initialize SoftEther, create sockets, or transfer FD
 * ownership to native code. The ParcelFileDescriptor remains service-owned.
 */
class TunDescriptorProbeService : VpnService() {
    inner class LocalBinder : Binder() {
        val service: TunDescriptorProbeService
            get() = this@TunDescriptorProbeService
    }

    private val localBinder = LocalBinder()
    private var tunInterface: ParcelFileDescriptor? = null

    @Synchronized
    fun establishProbeTun(): Int {
        check(tunInterface == null) { "Probe TUN is already established" }
        val descriptor = Builder()
            .setSession("VpnM TUN descriptor probe")
            .setMtu(PROBE_MTU)
            .addAddress("10.203.0.1", 32)
            .addRoute("10.203.0.2", 32)
            .establish()
            ?: throw IllegalStateException("VpnService.Builder.establish() returned null")
        tunInterface = descriptor
        return descriptor.fd
    }

    @Synchronized
    fun borrowedFileDescriptor(): FileDescriptor =
        tunInterface?.fileDescriptor ?: throw IllegalStateException("Probe TUN is not established")

    @Synchronized
    fun closeProbeTun() {
        tunInterface?.close()
        tunInterface = null
    }

    @Synchronized
    fun isProbeTunOpen(): Boolean = tunInterface?.fileDescriptor?.valid() == true

    override fun onBind(intent: Intent?): IBinder? {
        // Preserve the system VPN binding contract; ordinary in-app binds get
        // the test-only local binder used by instrumentation.
        return if (intent?.action == VpnService.SERVICE_INTERFACE) super.onBind(intent) else localBinder
    }

    override fun onDestroy() {
        closeProbeTun()
        super.onDestroy()
    }

    private companion object {
        const val PROBE_MTU = 1400
    }
}
