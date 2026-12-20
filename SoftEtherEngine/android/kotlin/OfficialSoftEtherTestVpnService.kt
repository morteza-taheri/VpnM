package vn.unlimit.softether.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.annotation.Keep
import java.io.File
import java.net.Inet6Address
import java.net.InetAddress
import vn.unlimit.softether.NativeLifetimeRegistry
import vn.unlimit.softether.NativeLifetimeRegistryOfficialProcessLease
import vn.unlimit.softether.TunInstallResult
import vn.unlimit.softether.TunOwnershipCoordinator
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Test-only VpnService for the isolated official SoftEther runtime consumer APK.
 * It owns the ParcelFileDescriptor; Cedar/VLanAndroid receives only a borrowed fd.
 */
class OfficialSoftEtherTestVpnService : VpnService() {
    private val io = Executors.newSingleThreadExecutor { task ->
        Thread(task, "VpnM-SoftEther-TestVpnService").apply { isDaemon = true }
    }
    private val selectedNetwork = AtomicReference<Network?>(null)
    private val sessionIds = AtomicInteger(1)
    private val socketCallbackCount = AtomicInteger(0)
    private val networkLock = Any()
    private val networkRevision = AtomicLong(0L)
    private val networkNotificationLock = Any()
    private val candidates = LinkedHashMap<Network, NetworkCapabilities>()
    private val networkReady = java.util.concurrent.CountDownLatch(1)
    // Service-wide sticky stop gate covers the interval before an owner exists.
    private val stopRequested = AtomicBoolean(false)
    private val tunOwnership = TunOwnershipCoordinator<ParcelFileDescriptor> { it.close() }
    @Volatile private var owner: OfficialSoftEtherAndroidSessionOwner? = null
    @Volatile private var activeSessionId: Int = TunOwnershipCoordinator.NO_SESSION
    @Volatile private var serviceStatus: String = "IDLE"
    @Volatile private var networkCallbackRegistered = false

    private val connectivity by lazy {
        getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            updateSelectedNetwork {
                if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                    !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                ) candidates[network] = capabilities else candidates.remove(network)
            }
        }

        override fun onLost(network: Network) {
            updateSelectedNetwork { candidates.remove(network) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                requestStop()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                if (VpnService.prepare(this) != null) {
                    serviceStatus = "VPN_PERMISSION_REQUIRED"
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                startForegroundCompat(intent.getStringExtra(EXTRA_TLS_MODE) ?: TLS_MODE_STANDARD)
                io.execute { startTunnel(intent, startId) }
                return START_NOT_STICKY
            }
            else -> {
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }
    }

    private fun startTunnel(intent: Intent, startId: Int) {
        if (stopRequested.get()) {
            serviceStatus = "STOPPED_BEFORE_START"
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return
        }
        if (owner != null) {
            serviceStatus = "BUSY"
            return
        }
        val host = intent.getStringExtra(EXTRA_HOST)?.trim().orEmpty()
        val tlsHostname = intent.getStringExtra(EXTRA_TLS_HOSTNAME)
            ?.trim()?.takeIf { it.isNotEmpty() } ?: host
        val destinationIpv4 = intent.getStringExtra(EXTRA_DESTINATION_IPV4)?.trim().orEmpty()
        val hub = intent.getStringExtra(EXTRA_HUB)?.trim().orEmpty()
        val username = intent.getStringExtra(EXTRA_USERNAME)?.trim().orEmpty()
        val password = intent.getStringExtra(EXTRA_PASSWORD).orEmpty()
        val authMethod = intent.getStringExtra(EXTRA_AUTH_METHOD) ?: AUTH_ANONYMOUS
        val port = intent.getIntExtra(EXTRA_PORT, DEFAULT_PORT)
        val dns = intent.getStringExtra(EXTRA_DNS_IPV4)?.trim().orEmpty()
        val dnsIpv6 = intent.getStringExtra(EXTRA_DNS_IPV6)?.trim().orEmpty()
        val useIpv4 = intent.getBooleanExtra(EXTRA_USE_IPV4, true)
        val useIpv6 = intent.getBooleanExtra(EXTRA_USE_IPV6, false)
        val mtu = intent.getIntExtra(EXTRA_MTU, DEFAULT_MTU)
        val tlsMode = intent.getStringExtra(EXTRA_TLS_MODE) ?: TLS_MODE_STANDARD
        val insecureConfirmed = intent.getBooleanExtra(EXTRA_INSECURE_CONFIRMED, false)
        val directDestination = destinationIpv4.isNotEmpty()
        val passwordAuth = authMethod == AUTH_PASSWORD
        if (authMethod !in setOf(AUTH_ANONYMOUS, AUTH_PASSWORD) ||
            tlsMode !in setOf(TLS_MODE_STANDARD, TLS_MODE_CUSTOM_CA, TLS_MODE_INSECURE) ||
            (tlsMode == TLS_MODE_INSECURE && !insecureConfirmed) ||
            (tlsMode == TLS_MODE_CUSTOM_CA && !File(filesDir, CUSTOM_CA_FILE).isFile) ||
            host.isBlank() || tlsHostname.isBlank() || hub.isBlank() ||
            (passwordAuth && username.isBlank()) || (passwordAuth && password.isEmpty()) ||
            port !in 1..65535 || mtu !in 576..9000 ||
            (!useIpv4 && !useIpv6) ||
            (dns.isNotEmpty() && (!useIpv4 || !isIpv4Literal(dns))) ||
            (dnsIpv6.isNotEmpty() && (!useIpv6 || !isIpv6Literal(dnsIpv6))) ||
            (directDestination && !useIpv4) ||
            (directDestination && !isIpv4Literal(destinationIpv4)) ||
            (directDestination && !isDnsHostname(tlsHostname))
        ) {
            serviceStatus = "INVALID_CONFIGURATION"
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return
        }
        val dnsHostOverride = if (directDestination) {
            ScopedDnsHostOverride(tlsHostname, InetAddress.getByName(destinationIpv4).address)
        } else {
            null
        }

        serviceStatus = when (tlsMode) {
            TLS_MODE_STANDARD -> "TLS_STANDARD_VALIDATION"
            TLS_MODE_CUSTOM_CA -> "TLS_CUSTOM_CA_VALIDATION"
            TLS_MODE_INSECURE -> "TLS_INSECURE_VALIDATION_DISABLED"
            else -> "TLS_INVALID_MODE"
        }
        Log.i(TAG, "TLS policy selected: $tlsMode")
        try {
            registerPhysicalNetworkCallback()
            if (selectedNetwork.get() == null &&
                !networkReady.await(NETWORK_WAIT_SECONDS, TimeUnit.SECONDS)
            ) throw IllegalStateException("No validated non-VPN underlay network is available")
            if (stopRequested.get()) throw java.util.concurrent.CancellationException("Service stop requested while waiting for underlay network")

            val sessionId = sessionIds.getAndIncrement().coerceAtLeast(1)
            activeSessionId = sessionId
            tunOwnership.claim(sessionId)

            val native = OfficialSoftEtherNativeSessionLifecycleImpl(
                context = applicationContext,
                accountCfgProvider = {
                    val cfg = if (passwordAuth) {
                        org.softether.android.SeNative.buildPasswordAccountCfg(
                            accountName = "VpnM isolated native TUN acceptance",
                            hostname = tlsHostname,
                            port = port,
                            hubName = hub,
                            username = username,
                            password = password,
                            checkServerCert = tlsMode != TLS_MODE_INSECURE,
                            useIpv4 = useIpv4,
                            useIpv6 = useIpv6
                        )
                    } else {
                        org.softether.android.SeNative.buildAnonymousAccountCfg(
                            accountName = "VpnM isolated native TUN acceptance",
                            hostname = tlsHostname,
                            port = port,
                            hubName = hub,
                            username = username,
                            checkServerCert = tlsMode != TLS_MODE_INSECURE,
                            useIpv4 = useIpv4,
                            useIpv6 = useIpv6
                        )
                    }
                    cfg.also {
                        if (tlsMode == TLS_MODE_CUSTOM_CA) {
                            val caFile = File(filesDir, CUSTOM_CA_FILE)
                            require(caFile.isFile && caFile.length() in 1..MAX_CA_CERT_BYTES.toLong()) {
                                "Custom CA certificate file must be between 1 byte and $MAX_CA_CERT_BYTES bytes"
                            }
                            val caDer = caFile.readBytes()
                            require(caDer.isNotEmpty() && caDer.size <= MAX_CA_CERT_BYTES) {
                                "Custom CA certificate must be between 1 byte and $MAX_CA_CERT_BYTES bytes"
                            }
                            try {
                                org.softether.android.SeNative.addValidatedCaAnchor(caDer)
                            } finally {
                                caDer.fill(0)
                            }
                            Log.i(TAG, "TLS_CUSTOM_CA_INSTALLED file=${caFile.name}")
                        }
                    }
                },
                useIpv4 = useIpv4,
                useIpv6 = useIpv6,
                seedPlatformTrustAnchors = tlsMode != TLS_MODE_INSECURE
            )
            val sessionOwner = OfficialSoftEtherAndroidSessionOwner(
                service = this,
                selectedNetworkProvider = { selectedNetwork.get() },
                nativeSession = native,
                dnsHostOverride = dnsHostOverride,
                processLease = NativeLifetimeRegistryOfficialProcessLease(NativeLifetimeRegistry.process),
                withServiceTunFd = { attach ->
                    tunOwnership.withHandle(sessionId) { descriptor -> attach(descriptor.fd) } ?: false
                },
                releaseServiceTun = {
                    val fdBeforeClose = tunOwnership.withHandle(sessionId) { it.fd } ?: -1
                    Log.i(
                        TAG,
                        "SERVICE_TUN_CLOSE_BEGIN session=$sessionId fd=$fdBeforeClose " +
                            "elapsedRealtimeNanos=${SystemClock.elapsedRealtimeNanos()} phase=owner_teardown"
                    )
                    tunOwnership.releaseIfOwnedOrAbsent(sessionId).also { released ->
                        Log.i(
                            TAG,
                            "SERVICE_TUN_CLOSE_RETURN session=$sessionId fd=$fdBeforeClose released=$released " +
                                "elapsedRealtimeNanos=${SystemClock.elapsedRealtimeNanos()} phase=owner_teardown"
                        )
                    }
                }
            )
            // Publish first, then re-check the service gate. If stop wins before
            // publication it is observed here; if it wins after publication its
            // callback sees this owner and signals it. Owner cancellation is sticky.
            owner = sessionOwner
            if (stopRequested.get()) {
                sessionOwner.requestCancellation()
                throw java.util.concurrent.CancellationException("Service stop requested before native start")
            }
            serviceStatus = "CONNECTING_NATIVE_SESSION"
            Log.i(
                TAG,
                "SERVICE_NATIVE_START_BEGIN session=$sessionId host=$host " +
                    "tlsHostname=$tlsHostname destinationOverride=${dnsHostOverride != null} " +
                    "port=$port authMethod=$authMethod tlsMode=$tlsMode"
            )
            val nativeStarted = sessionOwner.start()
            Log.i(TAG, "SERVICE_NATIVE_START_RETURN success=$nativeStarted ownerState=${sessionOwner.state}")
            if (!nativeStarted) {
                throw IllegalStateException("Official SoftEther native session did not reach configured state")
            }

            Log.i(TAG, "SERVICE_NEGOTIATED_ADDRESSES_READ_BEGIN")
            val negotiated = sessionOwner.negotiatedAddresses()
                ?: throw IllegalStateException("Native session returned no negotiated interface addresses")
            serviceStatus = "ESTABLISHING_ANDROID_TUN"
            val builder = Builder()
                .setSession("VpnM official SoftEther test")
                .setMtu(mtu)
            if (useIpv4) {
                val address = negotiated.ipv4Address
                    ?: throw IllegalStateException("IPv4 was enabled but no IPv4 address was negotiated")
                val prefix = negotiated.ipv4PrefixLength
                    ?: throw IllegalStateException("Negotiated IPv4 prefix is missing")
                builder.addAddress(address, prefix)
                    .addRoute("0.0.0.0", 0)
                if (dns.isNotEmpty()) builder.addDnsServer(dns)
            }
            if (useIpv6) {
                val address = negotiated.ipv6Address
                    ?: throw IllegalStateException("IPv6 was enabled but no autonomous IPv6 address was negotiated")
                val prefix = negotiated.ipv6PrefixLength
                    ?: throw IllegalStateException("Negotiated IPv6 prefix is missing")
                builder.addAddress(address, prefix)
                    .addRoute("::", 0)
                if (dnsIpv6.isNotEmpty()) builder.addDnsServer(dnsIpv6)
            }
            // Serialize this initial metadata update with network callbacks.
            // Otherwise an older startup snapshot could overwrite a newer callback.
            synchronized(networkNotificationLock) {
                runCatching {
                    setUnderlyingNetworks(selectedNetwork.get()?.let { arrayOf(it) })
                }
            }

            Log.i(TAG, "SERVICE_ANDROID_TUN_ESTABLISH_BEGIN ipv4=$useIpv4 ipv6=$useIpv6 mtu=$mtu")
            val installed = tunOwnership.install(sessionId) { builder.establish() }
            val descriptor = when (installed) {
                is TunInstallResult.Installed -> installed.handle
                TunInstallResult.RefusedOwnership ->
                    throw IllegalStateException("TUN installation was refused by the session owner")
                TunInstallResult.EstablishFailed ->
                    throw IllegalStateException("VpnService.Builder.establish() returned null")
            }

            serviceStatus = "ATTACHING_NATIVE_TUN_FD"
            Log.i(TAG, "SERVICE_NATIVE_TUN_ATTACH_BEGIN fd=${descriptor.fd}")
            if (!sessionOwner.attachOwnedTunFd()) {
                throw IllegalStateException("Native VLanAndroid rejected the service-owned TUN fd")
            }
            serviceStatus = if (tlsMode == TLS_MODE_INSECURE) {
                "RUNNING_TLS_VALIDATION_DISABLED_UNSAFE"
            } else {
                "RUNNING_TLS_VALIDATION_ENABLED"
            }
            startForegroundCompat(tlsMode)
            Log.i(TAG, "Official SoftEther test VPN is running; session=$sessionId fd=${descriptor.fd} tlsMode=$tlsMode")
        } catch (failure: Throwable) {
            Log.e(TAG, "Official SoftEther test VPN start failed", failure)
            serviceStatus = "START_FAILED: ${failure.javaClass.simpleName}: ${failure.message.orEmpty()}"
            Log.i(TAG, "SERVICE_FAILURE_CLEANUP_BEGIN ownerPresent=${owner != null}")
            val stopped = runCatching { owner?.stop() ?: true }.getOrDefault(false)
            Log.i(TAG, "SERVICE_FAILURE_CLEANUP_RESULT stopped=$stopped")
            if (stopped) {
                owner = null
                val sessionId = activeSessionId
                if (sessionId != TunOwnershipCoordinator.NO_SESSION) {
                    val fdBeforeClose = tunOwnership.withHandle(sessionId) { it.fd } ?: -1
                    Log.i(
                        TAG,
                        "SERVICE_TUN_CLOSE_BEGIN session=$sessionId fd=$fdBeforeClose " +
                            "elapsedRealtimeNanos=${SystemClock.elapsedRealtimeNanos()} phase=service_fallback"
                    )
                    tunOwnership.releaseIfOwnedOrAbsent(sessionId).also { released ->
                        Log.i(
                            TAG,
                            "SERVICE_TUN_CLOSE_RETURN session=$sessionId fd=$fdBeforeClose released=$released " +
                                "elapsedRealtimeNanos=${SystemClock.elapsedRealtimeNanos()} phase=service_fallback"
                        )
                    }
                }
                activeSessionId = TunOwnershipCoordinator.NO_SESSION
                unregisterPhysicalNetworkCallback()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            } else {
                serviceStatus = "FAILED_RETAINED: native cleanup unresolved"
                Log.e(TAG, "SERVICE_FAILURE_CLEANUP_RETAINED session=$activeSessionId")
            }
        }
    }

    private fun registerPhysicalNetworkCallback() {
        if (networkCallbackRegistered) return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        connectivity.registerNetworkCallback(request, networkCallback)
        networkCallbackRegistered = true
        connectivity.allNetworks.forEach { network ->
            val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull()
            if (caps != null) networkCallback.onCapabilitiesChanged(network, caps)
        }
    }

    /**
     * Mutate/select under networkLock, but never call the session owner or Android
     * service APIs while holding it. The revision check drops stale notifications
     * if two ConnectivityManager callbacks race and complete out of order.
     */
    private fun updateSelectedNetwork(mutation: () -> Unit) {
        val (next, revision) = synchronized(networkLock) {
            mutation()
            val selected = candidates.keys.firstOrNull()
            selectedNetwork.set(selected)
            selected to networkRevision.incrementAndGet()
        }

        synchronized(networkNotificationLock) {
            // Serialize dispatch as well as selection: if an older callback wins
            // the dispatch lock first, the newer callback follows it; if it loses,
            // the revision check suppresses it. Owner notifications cannot regress.
            if (networkRevision.get() != revision) return
            owner?.onSelectedPhysicalNetworkChanged(next)
            runCatching { setUnderlyingNetworks(next?.let { arrayOf(it) }) }
        }
        if (next != null) networkReady.countDown()
    }

    /** JNI callback: protect first, then bind the same socket to the physical Network. */
    @Keep
    fun protectAndBindSocket(fd: Int): Boolean {
        if (fd < 0) return false
        // Serialize the selected-Network snapshot and socket binding with
        // candidate updates. A callback must not bind to a stale underlay while
        // a concurrent network-change callback is publishing a replacement.
        val protected = synchronized(networkLock) {
            val network = selectedNetwork.get() ?: return@synchronized false
            try {
                ParcelFileDescriptor.fromFd(fd).use { socket ->
                    if (!protect(socket.fd)) {
                        false
                    } else {
                        network.bindSocket(socket.fileDescriptor)
                        true
                    }
                }
            } catch (failure: Throwable) {
                Log.w(TAG, "Could not protect/bind native socket to physical network", failure)
                false
            }
        }
        val call = socketCallbackCount.incrementAndGet()
        if (call <= 12 || call % 25 == 0) {
            Log.i(TAG, "SOCKET_PROTECT_CALLBACK call=$call success=$protected")
        }
        return protected
    }

    private fun requestStop() {
        stopRequested.set(true)
        networkReady.countDown() // Wake startup blocked waiting for a physical network.
        owner?.requestCancellation()
        io.execute { stopTunnel() }
    }

    private fun stopTunnel() {
        val current = owner
        if (current == null) {
            unregisterPhysicalNetworkCallback()
            serviceStatus = "STOPPED"
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        serviceStatus = "STOPPING"
        val stopped = runCatching { current.stop() }.getOrDefault(false)
        if (!stopped) {
            serviceStatus = "FAILED_RETAINED: cleanup barrier not confirmed"
            Log.e(TAG, "Retaining native owner and TUN because cleanup is not confirmed")
            return
        }
        owner = null
        val sessionId = activeSessionId
        if (sessionId != TunOwnershipCoordinator.NO_SESSION) {
            val fdBeforeClose = tunOwnership.withHandle(sessionId) { it.fd } ?: -1
            Log.i(
                TAG,
                "SERVICE_TUN_CLOSE_BEGIN session=$sessionId fd=$fdBeforeClose " +
                    "elapsedRealtimeNanos=${SystemClock.elapsedRealtimeNanos()} phase=normal_stop"
            )
            tunOwnership.releaseIfOwnedOrAbsent(sessionId).also { released ->
                Log.i(
                    TAG,
                    "SERVICE_TUN_CLOSE_RETURN session=$sessionId fd=$fdBeforeClose released=$released " +
                        "elapsedRealtimeNanos=${SystemClock.elapsedRealtimeNanos()} phase=normal_stop"
                )
            }
        }
        activeSessionId = TunOwnershipCoordinator.NO_SESSION
        unregisterPhysicalNetworkCallback()
        serviceStatus = "STOPPED"
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun unregisterPhysicalNetworkCallback() {
        if (networkCallbackRegistered) {
            runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
            networkCallbackRegistered = false
        }
        synchronized(networkLock) {
            candidates.clear()
            selectedNetwork.set(null)
            networkRevision.incrementAndGet()
        }
    }

    private fun startForegroundCompat(tlsMode: String = TLS_MODE_STANDARD) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "SoftEther test VPN", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val tlsLabel = when (tlsMode) {
            TLS_MODE_INSECURE -> "WARNING: TLS certificate validation DISABLED"
            TLS_MODE_CUSTOM_CA -> "TLS validation enabled (additional trusted CA)"
            else -> "TLS certificate validation enabled"
        }
        val notification = builder.setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("SoftEther native test VPN")
            .setContentText(tlsLabel)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun isIpv4Literal(value: String): Boolean {
        val parts = value.split('.')
        return parts.size == 4 && parts.all {
            it.isNotEmpty() && it.all(Char::isDigit) && (it.toIntOrNull() ?: -1) in 0..255
        }
    }

    private fun isIpv6Literal(value: String): Boolean {
        if (value.isEmpty() || ':' !in value || '%' in value ||
            value.any { it !in "0123456789abcdefABCDEF:." }
        ) return false
        return try {
            InetAddress.getByName(value) is Inet6Address
        } catch (_: Exception) {
            false
        }
    }

    private fun isDnsHostname(value: String): Boolean {
        if (value.isBlank() || value.length > 253 || value.contains(':') || value.endsWith('.')) return false
        return value.split('.').all { label ->
            label.isNotEmpty() && label.length <= 63 &&
                label.first().isLetterOrDigit() && label.last().isLetterOrDigit() &&
                label.all { it.isLetterOrDigit() || it == '-' }
        }
    }

    override fun onRevoke() {
        requestStop()
        super.onRevoke()
    }

    override fun onDestroy() {
        // Close startup admission even when the owner has not been constructed yet.
        stopRequested.set(true)
        networkReady.countDown()
        // Signal cancellation before waiting: this is lock-free and is observed
        // immediately after nativeConnect returns and during native status polling.
        owner?.requestCancellation()

        // Serialize destruction behind any in-flight startup. If the bounded wait
        // expires, the strict process lease and retained owner prevent unsafe reuse;
        // the queued cleanup continues after a blocking nativeConnect returns.
        val teardown = runCatching { io.submit { stopTunnel() } }.getOrNull()
        if (teardown == null) {
            Log.e(TAG, "Could not enqueue destruction teardown; native ownership is retained")
        } else {
            try {
                teardown.get(DESTROY_BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                serviceStatus = "FAILED_RETAINED: destruction barrier timed out"
                Log.e(TAG, "Destruction barrier timed out; retaining executor/owner for deferred cleanup")
            } catch (failure: Throwable) {
                serviceStatus = "FAILED_RETAINED: destruction barrier failed"
                Log.e(TAG, "Destruction barrier failed; native ownership must remain retained", failure)
            }
        }

        // Graceful shutdown does not interrupt an in-flight JNI call or discard the
        // queued teardown; it drains both when the native call eventually returns.
        io.shutdown()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "vn.unlimit.softether.engine.testvpn.START"
        const val ACTION_STOP = "vn.unlimit.softether.engine.testvpn.STOP"
        const val EXTRA_HOST = "host"
        /** TLS identity used in the SoftEther CFG; defaults to EXTRA_HOST. */
        const val EXTRA_TLS_HOSTNAME = "tls_hostname"
        /** Optional numeric IPv4 destination, mapped only by the forward DNS callback. */
        const val EXTRA_DESTINATION_IPV4 = "destination_ipv4"
        const val EXTRA_PORT = "port"
        const val EXTRA_HUB = "hub"
        const val EXTRA_USERNAME = "username"
        const val EXTRA_PASSWORD = "password"
        const val EXTRA_AUTH_METHOD = "auth_method"
        const val AUTH_ANONYMOUS = "ANONYMOUS"
        const val AUTH_PASSWORD = "PASSWORD"
        const val EXTRA_DNS_IPV4 = "dns_ipv4"
        const val EXTRA_DNS_IPV6 = "dns_ipv6"
        const val EXTRA_USE_IPV4 = "use_ipv4"
        const val EXTRA_USE_IPV6 = "use_ipv6"
        const val EXTRA_MTU = "mtu"
        const val EXTRA_TLS_MODE = "tls_mode"
        const val EXTRA_INSECURE_CONFIRMED = "tls_insecure_confirmed"
        const val TLS_MODE_STANDARD = "STANDARD"
        const val TLS_MODE_CUSTOM_CA = "CUSTOM_CA"
        const val TLS_MODE_INSECURE = "INSECURE"
        const val CUSTOM_CA_FILE = "softether-custom-ca.der"
        private const val MAX_CA_CERT_BYTES = 65_536
        private const val DEFAULT_PORT = 443
        private const val DEFAULT_MTU = 1400
        private const val NETWORK_WAIT_SECONDS = 15L
        private const val DESTROY_BARRIER_TIMEOUT_SECONDS = 2L
        private const val CHANNEL_ID = "vpnm_softether_native_test"
        private const val NOTIFICATION_ID = 2401
        private const val TAG = "VpnMSoftEtherTestVpn"

        /**
         * Instrumentation-only entry point. Runs the exact owner/lifecycle
         * composition used by startTunnel() (native runtime preparation, socket
         * and DNS callback install, native session start, teardown) against an
         * unreachable endpoint, without VPN consent or a TUN descriptor.
         *
         * Returns a compact status string so the test can prove the native
         * library was loaded before the first callback install and that a failed
         * connect still completes the fail-closed teardown (state=FAILED, not
         * FAILED_RETAINED).
         */
        @JvmStatic
        fun runUnreachableStartPathForInstrumentation(
            service: android.app.Service,
            network: Network,
            host: String,
            port: Int,
            hub: String,
            username: String,
            password: String
        ): String {
            val context = service.applicationContext
            val native = OfficialSoftEtherNativeSessionLifecycleImpl(
                context = context,
                accountCfgProvider = {
                    org.softether.android.SeNative.buildPasswordAccountCfg(
                        accountName = "VpnM native start-order probe",
                        hostname = host,
                        port = port,
                        hubName = hub,
                        username = username,
                        password = password,
                        checkServerCert = true
                    )
                },
                useIpv4 = true,
                useIpv6 = false,
                connectTimeoutMillis = 10_000L,
                pollIntervalMillis = 250L
            )
            val owner = OfficialSoftEtherAndroidSessionOwner(
                service = service,
                selectedNetworkProvider = { network },
                nativeSession = native,
                processLease = NativeLifetimeRegistryOfficialProcessLease(NativeLifetimeRegistry.process),
                withServiceTunFd = { false },
                releaseServiceTun = { true }
            )
            val started = owner.start()
            val state = owner.state
            val stopped = owner.stop()
            return "started=$started state=${state.name} stopped=$stopped " +
                "nativeLoaded=${org.softether.android.SeNative.isNativeLibraryLoaded()}"
        }
    }
}
