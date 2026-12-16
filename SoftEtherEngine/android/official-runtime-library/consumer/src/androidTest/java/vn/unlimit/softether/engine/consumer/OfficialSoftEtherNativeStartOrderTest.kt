package vn.unlimit.softether.engine.consumer

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.IBinder
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.softether.android.SeNative
import vn.unlimit.softether.engine.OfficialSoftEtherSocketProtector
import vn.unlimit.softether.engine.OfficialSoftEtherTestVpnService
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * D1 regression: the JNI library and hamcore asset must be prepared before the
 * first native method call (socket/DNS callback install), and the real service
 * composition must run that preparation on the production start path.
 *
 * Run this class in a fresh instrumentation process to observe the
 * not-yet-loaded state:
 *   am instrument -w -e class \
 *     vn.unlimit.softether.engine.consumer.OfficialSoftEtherNativeStartOrderTest \
 *     vn.unlimit.softether.engine.consumer.test/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4::class)
class OfficialSoftEtherNativeStartOrderTest {
    private fun bindProbeService(context: Context): Pair<NativeSessionProbeService, ServiceConnection> {
        val connected = CountDownLatch(1)
        var probeService: NativeSessionProbeService? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                probeService = (binder as NativeSessionProbeService.LocalBinder).service
                connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        assertTrue(
            "Could not bind the native-session callback Service",
            context.bindService(
                Intent(context, NativeSessionProbeService::class.java),
                connection,
                Context.BIND_AUTO_CREATE
            )
        )
        assertTrue("Native-session callback Service did not bind", connected.await(10, TimeUnit.SECONDS))
        val service = probeService ?: throw AssertionError("Probe service returned no binder")
        return service to connection
    }

    private fun eligibleUnderlay(context: Context): Network {
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        fun isEligible(network: Network): Boolean {
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return false
            return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        return connectivity.activeNetwork?.takeIf(::isEligible)
            ?: connectivity.allNetworks.firstOrNull(::isEligible)
            ?: throw AssertionError("No validated non-VPN physical Network is available")
    }

    @Test(timeout = 60_000)
    fun prepareNativeRuntimeLoadsLibraryAndHamcoreBeforeCallbackInstall() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        Log.i(TAG, "FRESH_PROCESS_NATIVE_LIBRARY_LOADED_BEFORE_TEST=${SeNative.isNativeLibraryLoaded()}")
        assertTrue(
            "Native runtime preparation did not load the JNI library",
            SeNative.prepareNativeRuntime(context)
        )
        assertTrue("JNI library was not loaded by prepareNativeRuntime", SeNative.isNativeLibraryLoaded())
        val hamcore = File(context.filesDir, "hamcore.se2")
        assertTrue("hamcore.se2 is missing after preparation", hamcore.isFile)
        assertTrue("hamcore.se2 is not readable after preparation", hamcore.canRead())
        assertTrue("hamcore.se2 is empty after preparation", hamcore.length() > 0L)
        // Idempotent: a second preparation must not fail or reload inconsistently.
        assertTrue("Second prepareNativeRuntime call failed", SeNative.prepareNativeRuntime(context))

        val (service, connection) = bindProbeService(context)
        val protector = OfficialSoftEtherSocketProtector()
        try {
            // The first native callback call now succeeds because preparation
            // loaded the library before this JNI lookup.
            assertTrue(
                "Socket callback installation failed after prepareNativeRuntime",
                protector.install(service)
            )
            assertTrue("Socket callback clear failed", protector.clearAfterNativeWorkersStopped())
            Log.i(TAG, "PREPARE_BEFORE_CALLBACK_INSTALL_PASS")
        } finally {
            runCatching { context.unbindService(connection) }
        }
    }

    @Test(timeout = 90_000)
    fun serviceStartCompositionPreparesRuntimeBeforeCallbacksAndTearsDownCleanly() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val underlay = eligibleUnderlay(context)
        val (service, connection) = bindProbeService(context)
        try {
            // Mirrors OfficialSoftEtherTestVpnService.startTunnel(): the same
            // owner/lifecycle composition connects to an unreachable loopback
            // endpoint. The connect fails, but only after the runtime was
            // prepared and both callback gates were installed, and the failure
            // must clean up to FAILED rather than FAILED_RETAINED.
            val result = OfficialSoftEtherTestVpnService.runUnreachableStartPathForInstrumentation(
                service = service,
                network = underlay,
                host = "127.0.0.1",
                port = 1,
                hub = "VPNM-PROBE",
                username = "probe-user",
                password = "probe-password"
            )
            Log.i(TAG, "SERVICE_START_PATH_RESULT $result")
            assertTrue("Native library was not loaded: $result", result.contains("nativeLoaded=true"))
            assertTrue("Unreachable endpoint unexpectedly started: $result", result.contains("started=false"))
            assertTrue(
                "Service start composition did not complete fail-closed teardown: $result",
                result.contains("state=FAILED") && !result.contains("FAILED_RETAINED")
            )
            assertTrue("Teardown was not confirmed: $result", result.contains("stopped=true"))
            Log.i(TAG, "SERVICE_START_PATH_PREPARE_ORDER_PASS")
        } finally {
            runCatching { context.unbindService(connection) }
        }
    }

    private companion object {
        const val TAG = "VpnMSoftEtherStartOrder"
    }
}
