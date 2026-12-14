package vn.unlimit.softether.engine.consumer

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.softether.android.SeNative
import vn.unlimit.softether.engine.OfficialAccountAuthMethod
import vn.unlimit.softether.engine.OfficialAccountCfgInput
import vn.unlimit.softether.engine.OfficialSoftEtherAccountCfgFactory
import vn.unlimit.softether.engine.OfficialSoftEtherCfgNativeApi
import vn.unlimit.softether.engine.OfficialSoftEtherDnsBackend
import vn.unlimit.softether.engine.OfficialSoftEtherDnsResolver
import vn.unlimit.softether.engine.OfficialSoftEtherSocketProtector
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end protocol probe against a real SoftEther VPN Server.
 *
 * The test deliberately does not establish Android's TUN/VpnService. It proves
 * native TCP/TLS/SoftEther authentication and the hub's IPv4 DHCP configuration
 * over the official Cedar Session path. Pass endpoint/account values through
 * instrumentation arguments; never put a real account password in source or logs.
 *
 * Required arguments:
 *   host       DNS name configured in the SoftEther account
 *   dns_ipv4   IPv4 address returned by the injected DNS callback for that name
 *   port       server listener port
 *   hub        virtual hub name
 *   username   test account username
 *   password   disposable test account password
 */
@RunWith(AndroidJUnit4::class)
class SoftEtherRealServerIntegrationTest {
    @Test(timeout = 90_000)
    fun authenticatesAndObtainsIpv4ConfigurationFromRealServer() {
        val args = InstrumentationRegistry.getArguments()
        fun required(name: String): String =
            args.getString(name)?.takeIf { it.isNotBlank() }
                ?: throw AssertionError("Missing instrumentation argument: $name")

        val hostname = required("host")
        val dnsIpv4 = required("dns_ipv4")
        val port = required("port").toIntOrNull()
            ?: throw AssertionError("Instrumentation argument 'port' must be an integer")
        val hubName = required("hub")
        val username = required("username")
        val password = required("password")
        assertTrue("Server port is outside 1..65535", port in 1..65535)
        val resolvedAddress = InetAddress.getByName(dnsIpv4).address
        assertTrue("dns_ipv4 must be an IPv4 literal", resolvedAddress.size == 4)

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertTrue(
            "Real-server probe APK must declare android.permission.INTERNET",
            context.checkSelfPermission(Manifest.permission.INTERNET) == PackageManager.PERMISSION_GRANTED
        )

        SeNative.loadNativeLibrary()
        val hamcore = SeNative.ensureHamcoreInstalled(context)
        assertTrue("Official hamcore asset is missing", hamcore.isFile && hamcore.length() > 0L)

        val serviceConnected = CountDownLatch(1)
        var probeService: NativeSessionProbeService? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                probeService = (binder as NativeSessionProbeService.LocalBinder).service
                serviceConnected.countDown()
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

        val protector = OfficialSoftEtherSocketProtector()
        val dnsCalls = AtomicInteger(0)
        val dnsResolver = OfficialSoftEtherDnsResolver(OfficialSoftEtherDnsBackend { requested ->
            if (requested.trimEnd('.').equals(hostname.trimEnd('.'), ignoreCase = true)) {
                dnsCalls.incrementAndGet()
                arrayOf(resolvedAddress)
            } else {
                null
            }
        })

        var socketInstalled = false
        var dnsInstalled = false
        var initAttempted = false
        var handle = 0L
        var callbacksClosed = false
        try {
            assertTrue(
                "Native-session callback Service did not bind",
                serviceConnected.await(10, TimeUnit.SECONDS)
            )
            val service = probeService
                ?: throw AssertionError("Native-session callback Service returned no binder")

            // Callback gates must exist before Mayaqua/Cedar or any worker starts.
            assertTrue("Native socket-protection callback installation failed", protector.install(service))
            socketInstalled = true
            assertTrue("Native DNS callback installation failed", dnsResolver.install())
            dnsInstalled = true
            Log.i(TAG, "REAL_SERVER_CALLBACKS_INSTALLED_BEFORE_INIT")

            SeNative.nativeSetPaths(hamcore.absolutePath, context.cacheDir.absolutePath)
            initAttempted = true
            SeNative.nativeInitMayaqua()
            SeNative.nativeInitCedar()
            SeNative.nativeCreateCedar()
            Log.i(TAG, "REAL_SERVER_NATIVE_RUNTIME_READY endpoint=$hostname:$port hub=$hubName")

            val nativeApi = object : OfficialSoftEtherCfgNativeApi {
                override fun nativeCfgDefault(accountName: String): String =
                    SeNative.nativeCfgDefault(accountName)

                override fun nativeCfgParse(cfg: String): Array<String>? =
                    SeNative.nativeCfgParse(cfg)

                override fun nativeCfgCompose(triples: Array<String>): String =
                    SeNative.nativeCfgCompose(triples)

                override fun nativeHashPassword(username: String, password: String): String =
                    SeNative.nativeHashPassword(username, password)

                override fun nativeEncryptPassword(password: String): String =
                    SeNative.nativeEncryptPassword(password)
            }
            val cfg = OfficialSoftEtherAccountCfgFactory(nativeApi).create(
                accountName = "VpnM real-server integration",
                input = OfficialAccountCfgInput(
                    hostname = hostname,
                    port = port,
                    hubName = hubName,
                    username = username,
                    password = password,
                    authMethod = OfficialAccountAuthMethod.PASSWORD,
                    // Test server uses a disposable self-signed certificate.
                    // Production profiles must use the app's explicit trust policy.
                    checkServerCert = false,
                    useEncrypt = true,
                    useCompress = false,
                    useIpv4 = true,
                    useIpv6 = false
                )
            )
            assertTrue("Generated integration CFG contains the plaintext password", !cfg.contains(password))

            Log.i(TAG, "REAL_SERVER_NATIVE_CONNECT_BEGIN")
            handle = SeNative.nativeConnect(cfg, false)
            assertTrue("Official nativeConnect rejected the real-server account CFG", handle != 0L)

            val deadline = SystemClock.elapsedRealtime() + 60_000L
            var status = 0
            var statusText = "Connecting."
            while (SystemClock.elapsedRealtime() < deadline) {
                status = SeNative.nativeGetStatus(handle)
                statusText = SeNative.nativeGetStatusText(handle)
                Log.i(TAG, "REAL_SERVER_SESSION_STATUS code=$status text=$statusText")
                if (status == 1 || status == 2 || status == 3) break
                SystemClock.sleep(250L)
            }

            assertTrue(
                "Real SoftEther Session did not reach fully configured state; status=$status text=$statusText",
                status == 1
            )
            assertTrue("Real-server DNS callback was not used", dnsCalls.get() > 0)
            assertTrue(
                "Real-server connection did not reach the native socket-protection callback",
                service.socketCallbackCount() > 0
            )
            Log.i(
                TAG,
                "REAL_SERVER_AUTH_DHCP_PASS dnsCallbacks=${dnsCalls.get()} socketCallbacks=${service.socketCallbackCount()}"
            )
        } finally {
            if (handle != 0L) {
                SeNative.nativeDisconnect(handle)
                SeNative.nativeDisconnect(handle)
            }
            if (initAttempted) {
                SeNative.nativeRelease()
                SeNative.nativeRelease()
            }

            // Native workers are stopped before callback admission is closed.
            if (dnsInstalled) {
                assertTrue(
                    "DNS callback lifetime barrier failed after real-server disconnect",
                    dnsResolver.clearAfterNativeWorkersStopped()
                )
            }
            if (socketInstalled) {
                assertTrue(
                    "Socket callback lifetime barrier failed after real-server disconnect",
                    protector.clearAfterNativeWorkersStopped()
                )
            }
            callbacksClosed = true
            runCatching { context.unbindService(connection) }
        }

        assertTrue("Native callback gates were not closed", callbacksClosed)
        Log.i(TAG, "REAL_SERVER_SESSION_TEARDOWN_PASS")
    }

    private companion object {
        const val TAG = "VpnMSoftEtherRealServer"
    }
}
