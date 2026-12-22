package vn.unlimit.softether.engine.consumer

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.ComponentName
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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.softether.android.SeNative
import vn.unlimit.softether.engine.OfficialSoftEtherCfgSecretChecks
import vn.unlimit.softether.engine.OfficialSoftEtherDnsBackend
import vn.unlimit.softether.engine.OfficialSoftEtherDnsResolver
import vn.unlimit.softether.engine.OfficialSoftEtherSocketProtector
import java.net.InetAddress
import java.io.File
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
 *   username   account username (VPN Gate anonymous auth uses "vpn")
 *   auth_method password (default) or anonymous
 *   password_file   required only for password authentication
 *   tls_trust_source  custom-ca (default) or platform; platform tests Android's effective default roots
 *   ca_der_base64  Base64 DER trust anchor, required only for custom-ca mode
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
        val authMethod = args.getString("auth_method")?.trim()?.lowercase() ?: "password"
        assertTrue("auth_method must be 'password' or 'anonymous'", authMethod == "password" || authMethod == "anonymous")
        val password = if (authMethod == "password") {
            val passwordFileName = required("password_file")
            require(passwordFileName == "vpnm-real-server-password.tmp") { "Unexpected password file name" }
            val passwordFile = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, passwordFileName)
            val passwordBytes = try { passwordFile.readBytes() } finally { passwordFile.delete() }
            try { passwordBytes.toString(Charsets.UTF_8) } finally { passwordBytes.fill(0) }
                .also { require(it.isNotEmpty()) { "Disposable test password file was empty" } }
        } else {
            require(username.isNotBlank()) { "Anonymous account username must be supplied (VPN Gate uses 'vpn')" }
            ""
        }
        assertTrue("Server port is outside 1..65535", port in 1..65535)
        val resolvedAddress = InetAddress.getByName(dnsIpv4).address
        assertTrue("dns_ipv4 must be an IPv4 literal", resolvedAddress.size == 4)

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
            ?: throw AssertionError("No validated non-VPN physical Network is available for the real-server probe")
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
                // The probe deliberately injects the supplied numeric endpoint.
                // Requiring public/underlay DNS here would contradict the
                // documented -HostName -> -ServerIPv4 test mapping.
                arrayOf(resolvedAddress.copyOf())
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
            Log.i(TAG, "REAL_SERVER_CALLBACKS_INSTALLED_BEFORE_INIT injectedDns=instrumentation_argument")

            SeNative.nativeSetPaths(hamcore.absolutePath, context.cacheDir.absolutePath)
            initAttempted = true
            SeNative.nativeInitMayaqua()
            SeNative.nativeInitCedar()
            SeNative.nativeCreateCedar()
            val platformCaSeed = SeNative.seedPlatformCaAnchors()
            assertTrue("Android platform CA anchors were not seeded into Cedar", platformCaSeed.accepted > 0)
            assertTrue("Not all Android platform CA anchors were accepted", platformCaSeed.accepted == platformCaSeed.total)
            Log.i(TAG, "REAL_SERVER_PLATFORM_CA_SEEDED accepted=${platformCaSeed.accepted} total=${platformCaSeed.total}")
            Log.i(TAG, "REAL_SERVER_NATIVE_RUNTIME_READY endpoint=$hostname:$port hub=$hubName")

            // Both modes keep peer-chain and hostname verification enabled.
            // custom-ca validates an explicit trust anchor; platform mode relies
            // only on Android's effective default roots.
            val trustSource = args.getString("tls_trust_source")
                ?.trim()
                ?.lowercase()
                ?.ifEmpty { "custom-ca" }
                ?: "custom-ca"
            assertTrue(
                "tls_trust_source must be 'custom-ca' or 'platform'",
                trustSource == "custom-ca" || trustSource == "platform"
            )
            val caBase64 = args.getString("ca_der_base64").orEmpty()
            if (trustSource == "custom-ca") {
                assertTrue("ca_der_base64 is required for custom-ca trust mode", caBase64.isNotBlank())
                val caDer = try {
                    Base64.decode(caBase64, Base64.DEFAULT)
                } catch (error: IllegalArgumentException) {
                    throw AssertionError("Instrumentation argument 'ca_der_base64' is not valid Base64", error)
                }
                assertTrue("ca_der_base64 did not decode to a DER certificate", caDer.isNotEmpty())
                try {
                    SeNative.addValidatedCaAnchor(caDer)
                    Log.i(TAG, "REAL_SERVER_CUSTOM_CA_INSTALLED bytes=${caDer.size}")
                } finally {
                    caDer.fill(0)
                }
            } else {
                assertTrue(
                    "platform trust mode must not receive a custom CA that could mask missing platform roots",
                    caBase64.isBlank()
                )
            }
            Log.i(TAG, "REAL_SERVER_TLS_TRUST_SOURCE source=$trustSource checkServerCert=true")

            val cfg = if (authMethod == "anonymous") {
                SeNative.buildAnonymousAccountCfg(
                    accountName = "VpnM real-server anonymous integration",
                    hostname = hostname,
                    port = port,
                    hubName = hubName,
                    username = username,
                    checkServerCert = true
                )
            } else {
                SeNative.buildPasswordAccountCfg(
                    accountName = "VpnM real-server integration",
                    hostname = hostname,
                    port = port,
                    hubName = hubName,
                    username = username,
                    password = password,
                    checkServerCert = true
                )
            }

            // Do not let a static-IP profile accidentally satisfy the
            // CONFIG_OK gate and be reported as a DHCP success.
            val cfgTriples = SeNative.nativeCfgParse(cfg)
                ?: throw AssertionError("Official parser rejected the real-server CFG")
            assertTrue("Real-server CFG triples are malformed", cfgTriples.isNotEmpty() && cfgTriples.size % 3 == 0)
            val cfgValues = cfgTriples.toList().chunked(3)
                .associate { triple -> triple[0] to triple[2] }
            // Sensitive fields are checked individually. A whole-CFG substring
            // check false-positives when a short password shares characters with
            // the username, hostname or account name.
            if (authMethod == "password") {
                val secretViolations = OfficialSoftEtherCfgSecretChecks.passwordLeakViolations(
                    cfgValues, password, ::decodeCfgBase64
                )
                assertTrue(
                    "Generated integration CFG exposed the plaintext password or a malformed hash: " +
                        secretViolations.joinToString("; "),
                    secretViolations.isEmpty()
                )
            } else {
                val authRoot = "AccountDatabase/Account0/ClientAuth/"
                assertTrue("Anonymous probe must set AuthType=0", cfgValues[authRoot + "AuthType"] == "0")
                // SeCfgFromTriples omits zero-length BYTE items when composing the
                // normalized CFG. Cedar's anonymous auth path also emits no password
                // fields, so absence (null) is the canonical safe representation.
                // Accept an explicit "0" as well for parser/version compatibility,
                // but reject every non-empty credential value.
                assertTrue(
                    "Anonymous probe must not retain a password hash",
                    cfgValues[authRoot + "HashedPassword"].let { it == null || it == "0" }
                )
                assertTrue(
                    "Anonymous probe must not retain an encrypted password",
                    cfgValues[authRoot + "EncryptedPassword"].let { it == null || it == "0" }
                )
            }
            assertTrue(
                "Real-server probe must enable server certificate verification",
                cfgValues[OfficialSoftEtherCfgSecretChecks.ACCOUNT_ROOT + "CheckServerCert"] == "true"
            )
            assertTrue(
                "Android platform roots are injected into Cedar; AddDefaultCA must remain disabled",
                cfgValues[OfficialSoftEtherCfgSecretChecks.ACCOUNT_ROOT + "AddDefaultCA"] == "false"
            )
            val androidOptions = "AccountDatabase/Account0/AndroidOptions/"
            assertTrue("Real-server probe must explicitly request IPv4", cfgValues[androidOptions + "UseIPv4"] == "true")
            assertTrue("Real-server probe must explicitly use DHCP, not static IPv4", cfgValues[androidOptions + "IPv4Mode"] == "dhcp")
            assertTrue("Real-server probe must disable IPv6 for this DHCP acceptance gate", cfgValues[androidOptions + "UseIPv6"] == "false")
            assertTrue("Official SeCfgLoadAccount rejected the real-server CFG", SeNative.nativeCfgLoadAccount(cfg))

            Log.i(TAG, "REAL_SERVER_DHCP_PROFILE_VALIDATED auth_method=$authMethod")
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

            // Read the configuration actually negotiated by VLanAndroid, not
            // merely the requested DHCP mode in the input CFG. This exercises
            // the same JNI getter the VpnM TUN builder will consume.
            val ipv4Info = SeNative.nativeGetIPv4Info(handle)
                ?: throw AssertionError("nativeGetIPv4Info returned no DHCP configuration")
            assertTrue(
                "nativeGetIPv4Info must return IP, mask, gateway, DNS1, DNS2 and routes",
                ipv4Info.size == 6
            )
            fun isIpv4Literal(value: String): Boolean {
                val octets = value.split('.')
                return octets.size == 4 && octets.all { part ->
                    part.isNotEmpty() && part.all(Char::isDigit) &&
                        part.toIntOrNull()?.let { it in 0..255 } == true
                }
            }
            assertTrue("DHCP IPv4 address is missing or malformed", isIpv4Literal(ipv4Info[0]))
            assertTrue("DHCP IPv4 subnet mask is missing or malformed", isIpv4Literal(ipv4Info[1]))
            for (index in 2..4) {
                assertTrue(
                    "Optional DHCP IPv4 field $index is malformed",
                    ipv4Info[index].isEmpty() || isIpv4Literal(ipv4Info[index])
                )
            }
            Log.i(TAG, "REAL_SERVER_NEGOTIATED_IPV4_INFO_PASS")
            Log.i(
                TAG,
                "REAL_SERVER_AUTH_DHCP_PASS auth_method=$authMethod dnsCallbacks=${dnsCalls.get()} socketCallbacks=${service.socketCallbackCount()}"
            )
        } finally {
            var workersStopped = handle == 0L
            var cleanupFailure: Throwable? = null

            // nativeDisconnect is a one-shot handle teardown, not an idempotent
            // probe. Never call it twice and never release callbacks/runtime if
            // the native VLan/IPv6 workers cannot be proven joined.
            if (handle != 0L) {
                workersStopped = runCatching { SeNative.nativeDisconnect(handle) }
                    .onFailure { cleanupFailure = it }
                    .getOrDefault(false)
                if (workersStopped) handle = 0L
                else if (cleanupFailure == null) {
                    cleanupFailure = AssertionError(
                        "nativeDisconnect did not confirm worker termination; retaining callback/runtime ownership"
                    )
                }
            }

            if (workersStopped) {
                // Match the production lifecycle contract: join workers, clear
                // callback gates, then release process-global Cedar/Mayaqua.
                if (dnsInstalled) {
                    val cleared = runCatching {
                        dnsResolver.clearAfterNativeWorkersStopped()
                    }.onFailure { cleanupFailure = it }.getOrDefault(false)
                    if (cleared) dnsInstalled = false
                    else if (cleanupFailure == null) {
                        cleanupFailure = AssertionError("DNS callback lifetime barrier failed")
                    }
                }
                if (socketInstalled) {
                    val cleared = runCatching {
                        protector.clearAfterNativeWorkersStopped()
                    }.onFailure { cleanupFailure = it }.getOrDefault(false)
                    if (cleared) socketInstalled = false
                    else if (cleanupFailure == null) {
                        cleanupFailure = AssertionError("Socket callback lifetime barrier failed")
                    }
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
            } else {
                // Deliberately retain the service binding and callback gates:
                // native code may still invoke them after a failed join.
                callbacksClosed = false
            }

            if (cleanupFailure != null) {
                throw AssertionError("Fail-closed real-server teardown failed", cleanupFailure)
            }
            if (!workersStopped || !callbacksClosed || initAttempted) {
                throw AssertionError(
                    "Real-server teardown incomplete: workersStopped=$workersStopped " +
                        "callbacksClosed=$callbacksClosed runtimeReleasePending=$initAttempted"
                )
            }
        }

        assertTrue("Native callback gates were not closed", callbacksClosed)
        Log.i(TAG, "REAL_SERVER_SESSION_TEARDOWN_PASS")
    }

    private fun decodeCfgBase64(value: String): ByteArray? =
        runCatching { Base64.decode(value, Base64.DEFAULT) }.getOrNull()

    private companion object {
        const val TAG = "VpnMSoftEtherRealServer"
    }
}
