package vn.unlimit.softether.engine.consumer

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.IBinder
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.AfterClass
import org.junit.BeforeClass
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.softether.android.SeNative
import vn.unlimit.softether.engine.OfficialSoftEtherDnsBackend
import vn.unlimit.softether.engine.OfficialSoftEtherDnsResolver
import vn.unlimit.softether.engine.OfficialSoftEtherSocketProtector
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Negative TLS acceptance tests: with CheckServerCert=true the official runtime
 * must reject a server certificate that is not anchored, and must reject a
 * hostname that does not match the certificate even when the chain is trusted.
 * A successful connection in either case would mean verification is bypassed.
 *
 * Uses the same instrumentation arguments as SoftEtherRealServerIntegrationTest
 * (host, dns_ipv4, port, hub, username, password_file); ca_der_base64 is
 * optional and only consumed by the hostname-mismatch case.
 */
@RunWith(AndroidJUnit4::class)
class SoftEtherInvalidCertificateTest {
    @Test(timeout = 90_000)
    fun rejectsCertificateOutsidePlatformTrustStoreWhenNoCustomAnchorIsInstalled() {
        runCertificateRejectionProbe(installTrustAnchor = false)
    }

    @Test(timeout = 90_000)
    fun rejectsHostnameMismatchWhenCertificateChainIsTrusted() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(
            "ca_der_base64 is required for the hostname-mismatch probe",
            !args.getString("ca_der_base64").isNullOrBlank()
        )
        runCertificateRejectionProbe(installTrustAnchor = true)
    }

    private fun runCertificateRejectionProbe(installTrustAnchor: Boolean) {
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
        val passwordFileName = required("password_file")
        require(passwordFileName == "vpnm-real-server-password.tmp") {
            "Unexpected password file name"
        }
        assertTrue("Server port is outside 1..65535", port in 1..65535)

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        fun isEligibleUnderlay(network: Network): Boolean {
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return false
            return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        val active = connectivity.activeNetwork?.takeIf(::isEligibleUnderlay)
        val underlay = active ?: connectivity.allNetworks.firstOrNull(::isEligibleUnderlay)
            ?: throw AssertionError("No validated non-VPN physical Network is available for the TLS rejection probe")

        val passwordFile = File(context.filesDir, passwordFileName)
        // The class contains two independent probes. Cache the one-shot secret
        // before either test runs so the first method cannot consume the file
        // needed by the second method. @AfterClass zeroes the cached bytes.
        val passwordBytes = cachedPasswordBytes?.copyOf()
            ?: throw AssertionError("Disposable test password was not staged before the TLS probe class")
        val password = try {
            passwordBytes.toString(Charsets.UTF_8)
        } finally {
            passwordBytes.fill(0)
        }
        assertTrue("Disposable test password file was empty", password.isNotEmpty())
        assertTrue(
            "Probe APK must declare android.permission.INTERNET",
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
                runCatching {
                    underlay.getAllByName(requested)
                        .map { it.address }
                        .filter { it.size == 4 || it.size == 16 }
                        .distinctBy { it.contentToString() }
                        .toTypedArray()
                        .takeIf { it.isNotEmpty() }
                }.getOrNull()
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
            assertTrue("Native-session callback Service did not bind", serviceConnected.await(10, TimeUnit.SECONDS))
            val service = probeService
                ?: throw AssertionError("Native-session callback Service returned no binder")
            assertTrue("Native socket-protection callback installation failed", protector.install(service))
            socketInstalled = true
            assertTrue("Native DNS callback installation failed", dnsResolver.install())
            dnsInstalled = true

            SeNative.nativeSetPaths(hamcore.absolutePath, context.cacheDir.absolutePath)
            initAttempted = true
            SeNative.nativeInitMayaqua()
            SeNative.nativeInitCedar()
            SeNative.nativeCreateCedar()
            val platformCaSeed = SeNative.seedPlatformCaAnchors()
            assertTrue("Android platform CA anchors were not seeded into Cedar", platformCaSeed.accepted > 0)
            assertTrue("Not all Android platform CA anchors were accepted", platformCaSeed.accepted == platformCaSeed.total)
            Log.i(TAG, "PLATFORM_CA_SEEDED accepted=${platformCaSeed.accepted} total=${platformCaSeed.total}")
            if (installTrustAnchor) {
                val caDer = try {
                    Base64.decode(required("ca_der_base64"), Base64.DEFAULT)
                } catch (error: IllegalArgumentException) {
                    throw AssertionError("Instrumentation argument 'ca_der_base64' is not valid Base64", error)
                }
                try {
                    SeNative.addValidatedCaAnchor(caDer)
                    Log.i(TAG, "HOSTNAME_PROBE_CA_INSTALLED bytes=${caDer.size}")
                } finally {
                    caDer.fill(0)
                }
            }
            Log.i(TAG, "INVALID_CERT_PROBE_BEGIN install_trust_anchor=$installTrustAnchor endpoint=$hostname:$port")

            val cfg = SeNative.buildPasswordAccountCfg(
                accountName = "VpnM TLS rejection probe",
                hostname = hostname,
                port = port,
                hubName = hubName,
                username = username,
                password = password,
                checkServerCert = true
            )
            val cfgValues = SeNative.nativeCfgParse(cfg)?.toList()?.chunked(3)
                ?.associate { triple -> triple[0] to triple[2] }
                ?: throw AssertionError("Official parser rejected the TLS rejection probe CFG")
            assertTrue(
                "TLS rejection probe must enable server certificate verification",
                cfgValues["AccountDatabase/Account0/CheckServerCert"] == "true"
            )
            assertTrue(
                "Platform roots are injected into Cedar; AddDefaultCA must remain disabled",
                cfgValues["AccountDatabase/Account0/AddDefaultCA"] == "false"
            )
            assertTrue("Official SeCfgLoadAccount rejected the TLS rejection probe CFG", SeNative.nativeCfgLoadAccount(cfg))

            handle = SeNative.nativeConnect(cfg, false)
            assertTrue("Official nativeConnect rejected the TLS rejection probe CFG", handle != 0L)

            val deadline = SystemClock.elapsedRealtime() + 45_000L
            var status = 0
            var statusText = "Connecting."
            while (SystemClock.elapsedRealtime() < deadline) {
                status = SeNative.nativeGetStatus(handle)
                statusText = SeNative.nativeGetStatusText(handle)
                Log.i(TAG, "INVALID_CERT_SESSION_STATUS code=$status text=$statusText")
                if (status == 1 || status == 2 || status == 3) break
                SystemClock.sleep(250L)
            }

            assertFalse(
                "Runtime connected although TLS verification should have rejected the certificate: status=$status text=$statusText",
                status == 1
            )
            // Upstream Network.c maps an untrusted chain to 85 and a
            // trusted-chain hostname mismatch to 149. Do not accept generic
            // connection failure or status-text keyword matches as TLS proof.
            val expectedNativeError = if (installTrustAnchor) 149 else 85
            val nativeErrorCode = Regex("""\((\d+)\)""")
                .findAll(statusText)
                .lastOrNull()
                ?.groupValues
                ?.getOrNull(1)
                ?.toIntOrNull()
            assertEquals(
                "Wrong or missing native TLS verification error; status=$status text=$statusText",
                expectedNativeError,
                nativeErrorCode
            )
            Log.i(
                TAG,
                "INVALID_CERT_REJECTED_PASS trust_anchor=$installTrustAnchor status=$status native_error=$nativeErrorCode dnsCallbacks=${dnsCalls.get()}"
            )
        } finally {
            var workersStopped = handle == 0L
            var cleanupFailure: Throwable? = null
            if (handle != 0L) {
                workersStopped = runCatching { SeNative.nativeDisconnect(handle) }
                    .onFailure { cleanupFailure = it }
                    .getOrDefault(false)
                if (workersStopped) handle = 0L
            }
            if (workersStopped) {
                if (dnsInstalled) {
                    val cleared = runCatching { dnsResolver.clearAfterNativeWorkersStopped() }
                        .onFailure { cleanupFailure = it }
                        .getOrDefault(false)
                    if (cleared) dnsInstalled = false
                }
                if (socketInstalled) {
                    val cleared = runCatching { protector.clearAfterNativeWorkersStopped() }
                        .onFailure { cleanupFailure = it }
                        .getOrDefault(false)
                    if (cleared) socketInstalled = false
                }
                callbacksClosed = !dnsInstalled && !socketInstalled
                if (callbacksClosed && initAttempted) {
                    runCatching { SeNative.nativeRelease() }
                        .onSuccess { initAttempted = false }
                        .onFailure { cleanupFailure = it }
                }
                if (callbacksClosed) {
                    runCatching { context.unbindService(connection) }
                }
            }
            passwordFile.delete()
            if (cleanupFailure != null) {
                throw AssertionError("Fail-closed TLS rejection probe teardown failed", cleanupFailure)
            }
            if (!workersStopped || !callbacksClosed || initAttempted) {
                throw AssertionError(
                    "TLS rejection probe teardown incomplete: workersStopped=$workersStopped " +
                        "callbacksClosed=$callbacksClosed runtimeReleasePending=$initAttempted"
                )
            }
            Log.i(TAG, "INVALID_CERT_SESSION_TEARDOWN_PASS trust_anchor=$installTrustAnchor")
        }
    }

    companion object {
        const val TAG = "VpnMSoftEtherInvalidCert"
        private var cachedPasswordBytes: ByteArray? = null

        @BeforeClass
        @JvmStatic
        fun stageDisposablePasswordForClass() {
            val args = InstrumentationRegistry.getArguments()
            val passwordFileName = args.getString("password_file")
                ?.takeIf { it.isNotBlank() }
                ?: throw AssertionError("Missing instrumentation argument: password_file")
            require(passwordFileName == "vpnm-real-server-password.tmp") {
                "Unexpected password file name"
            }
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val passwordFile = File(context.filesDir, passwordFileName)
            val bytes = try {
                passwordFile.readBytes()
            } finally {
                // Consume the hand-off file exactly once, before either test.
                passwordFile.delete()
            }
            assertTrue("Disposable test password file was empty", bytes.isNotEmpty())
            cachedPasswordBytes = bytes
        }

        @AfterClass
        @JvmStatic
        fun clearDisposablePasswordForClass() {
            cachedPasswordBytes?.fill(0)
            cachedPasswordBytes = null
        }
    }
}
