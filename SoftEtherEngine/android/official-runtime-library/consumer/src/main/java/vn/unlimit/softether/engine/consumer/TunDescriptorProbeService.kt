package vn.unlimit.softether.engine.consumer

import android.content.Intent
import android.net.VpnService
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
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
    private var borrowedWorker: Thread? = null

    @Synchronized
    fun establishProbeTun() {
        check(tunInterface == null) { "Probe TUN is already established" }
        val descriptor = Builder()
            .setSession("VpnM TUN descriptor probe")
            .setMtu(PROBE_MTU)
            .addAddress("10.203.0.1", 32)
            .addRoute("10.203.0.2", 32)
            .establish()
            ?: throw IllegalStateException("VpnService.Builder.establish() returned null")
        tunInterface = descriptor
    }

    @Synchronized
    fun borrowedFileDescriptor(): FileDescriptor =
        tunInterface?.fileDescriptor ?: throw IllegalStateException("Probe TUN is not established")

    @Synchronized
    fun registerProbeWorker(worker: Thread) {
        check(tunInterface != null) { "Probe TUN is not established" }
        check(borrowedWorker == null) { "A borrowed-FD worker is already registered" }
        check(!worker.isAlive) { "Register the worker before starting it" }
        borrowedWorker = worker
    }

    @Synchronized
    fun closeProbeTun() {
        check(borrowedWorker?.isAlive != true) {
            "Refusing to close probe TUN while its registered borrowed-FD worker is alive"
        }
        tunInterface?.close()
        tunInterface = null
        borrowedWorker = null
    }

    /**
     * Lifecycle-probe-only guard: the owner may close its PFD only after the
     * borrowed-FD worker has terminated. A rejected close leaves ownership and
     * descriptor state untouched.
     */
    @Synchronized
    fun closeProbeTunAfterWorkerStopped(worker: Thread) {
        check(borrowedWorker === worker) { "Worker does not own the registered probe lifecycle slot" }
        check(!worker.isAlive) {
            "Refusing to close probe TUN while borrowed-FD worker is alive"
        }
        closeProbeTun()
    }

    @Synchronized
    fun isProbeTunOpen(): Boolean = tunInterface?.fileDescriptor?.valid() == true

    override fun onBind(intent: Intent?): IBinder? {
        // Preserve the system VPN binding contract; ordinary in-app binds get
        // the test-only local binder used by instrumentation.
        return if (intent?.action == VpnService.SERVICE_INTERFACE) super.onBind(intent) else localBinder
    }

    override fun onDestroy() {
        try {
            closeProbeTun()
        } catch (failure: IllegalStateException) {
            // Fail safe: never close a descriptor that a borrowed worker may
            // still access. The lifecycle probe logs this exceptional cleanup.
            Log.e(TAG, "Preserving probe TUN because borrowed worker is still alive", failure)
        }
        super.onDestroy()
    }

    private companion object {
        const val PROBE_MTU = 1400
        const val TAG = "VpnMTunLifecycleProbe"
    }
}
