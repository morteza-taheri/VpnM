package vn.unlimit.softether.controller

import android.content.Context
import android.net.TrafficStats
import android.os.Process
import android.util.Log
import org.softether.android.SeConfig
import org.softether.android.SeNative
import org.softether.android.newInnerMac
import vn.unlimit.softether.SoftEtherRuntimeTelemetry
import vn.unlimit.softether.model.AuthMethod
import vn.unlimit.softether.model.ConnectionConfig
import vn.unlimit.softether.model.ConnectionState
import vn.unlimit.softether.model.Route
import vn.unlimit.softether.model.UdpAccelerationPolicy
import vn.unlimit.softether.security.ServerKey
import vn.unlimit.softether.security.TofuDecision
import vn.unlimit.softether.security.VerifyResult
import vn.unlimit.softether.security.toDecision
import vn.unlimit.softether.security.tofuVerify
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.security.MessageDigest

/**
 * Adapter integrating the official SoftEtherVPN 5.2.5192 native core
 * (`org.softether.android.SeNative`) with VpnM's [ConnectionController],
 * split routing bypasses, TOFU pinning, and live traffic/health reporting.
 */
internal object OfficialSoftEtherEngine {
    private const val TAG = "OfficialSoftEtherEngine"
    private const val SE5_TOFU_PREFS = "tls_server_fingerprints_se5"

    /**
     * The official Cedar engine can authenticate only after its TLS handshake.
     * Its TOFU check therefore cannot protect credentials on first use. Use it
     * only when CA-chain verification is explicitly enabled; otherwise retain
     * the legacy engine, which enforces an existing TOFU pin before auth packets.
     */
    internal fun shouldUseOfficialEngine(checkServerCert: Boolean, nativeAvailable: Boolean): Boolean =
        checkServerCert && nativeAvailable

    data class TrafficBaseline(
        val rxBytes: Long,
        val txBytes: Long,
        val rxPackets: Long,
        val txPackets: Long,
    )

    fun isAvailable(): Boolean = SeNative.isAvailable()

    /**
     * Resolve all A/AAAA addresses for [host] before TUN establishment so they
     * can be added to `bypassRoutes`. This prevents Cedar's primary, additional,
     * and UDP-acceleration sockets from looping into `tun0` without disallowing
     * the app package from the VPN.
     */
    fun resolveServerBypassRoutes(host: String): List<Route> {
        val trimmed = host.trim()
        if (trimmed.isEmpty()) return emptyList()
        val addresses = InetAddress.getAllByName(trimmed)
        val out = ArrayList<Route>(addresses.size)
        for (addr in addresses) {
            val ip = addr.hostAddress?.substringBefore('%') ?: continue
            when (addr) {
                is Inet4Address -> out.add(Route(ip, 32))
                is Inet6Address -> out.add(Route(ip, 128))
            }
        }
        return out.distinct()
    }

    /**
     * Derive the deterministic virtual NIC MAC address matching VpnM's
     * local-bridge ARP stability policy (`5E:...` unicast locally administered).
     */
    fun deriveStableMac(serverHost: String, serverPort: Int): String {
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("vpngate-mac:$serverHost:$serverPort".toByteArray())
            val mac = ByteArray(6)
            mac[0] = 0x5E
            for (i in 1..5) mac[i] = digest[i]
            mac[0] = (mac[0].toInt() and 0xFE).toByte()
            mac.joinToString(":") { String.format("%02X", it) }
        }.getOrDefault("")
    }

    /**
     * Translate VpnM's [ConnectionConfig] into an official SoftEther 5.2.5192
     * account CFG string.
     */
    fun buildCfg(context: Context, config: ConnectionConfig): String {
        SeNative.prepareAndInit(context)
        val sessionTitle = config.sessionName.ifBlank { "SoftEther VPN" }
        val defaultCfg = SeNative.nativeCfgDefault(sessionTitle)
        val baseTriples = SeNative.nativeCfgParse(defaultCfg)
        val se = if (baseTriples != null && baseTriples.isNotEmpty() && baseTriples.size % 3 == 0) {
            SeConfig.fromTriples(baseTriples)
        } else {
            SeConfig()
        }

        val effectivePort = when {
            config.udpOnly && config.serverPort <= 0 && config.udpPort > 0 -> config.udpPort
            config.serverPort > 0 -> config.serverPort
            config.udpPort > 0 -> config.udpPort
            else -> 443
        }
        val fullDuplex = DuplexModeSelector.resolve(context, config)
        val authTypeOverride = when (config.authMethod) {
            AuthMethod.ANONYMOUS -> 0
            AuthMethod.PASSWORD -> 1
            AuthMethod.PLAIN_PASSWORD -> 2
            AuthMethod.AUTO -> if (config.password.isEmpty()) 0 else 1
        }

        se.host = config.serverHost.trim()
        se.port = effectivePort
        se.hub = config.virtualHub.ifBlank { "VPN" }
        se.user = config.username
        se.pass = config.password
        se.authTypeOverride = authTypeOverride
        se.dhcp = true
        se.useIpv4 = true
        se.useIpv6 = false
        applyTuningOptions(se, config, fullDuplex)

        Log.d(
            TAG,
            "Prepared SoftEther 5.2 CFG host=${se.host}:${se.port} hub=${se.hub} " +
                "maxConn=${se.maxConnection} interval=${se.additionalConnectionInterval}s " +
                "half=${se.halfConnection} compress=${se.compress} checkCert=${se.checkServerCert} " +
                "noNatT=${se.disableNatTraversal} noRouteTrack=${se.noRoutingTracking} " +
                "randMac=${se.randomMacPerConnect} udpPolicy=${config.udpAccelerationPolicy} " +
                "udpAccel=${!se.noUdpAcceleration} mtu=${config.mtu} core=${SeNative.coreVersion}",
        )
        return se.toCfg()
    }

    internal fun applyTuningOptions(
        se: SeConfig,
        config: ConnectionConfig,
        fullDuplex: Boolean,
    ) {
        val tryUdpAccel = shouldEnableUdpAcceleration(config)
        se.encrypt = true
        se.checkServerCert = config.checkServerCert
        se.compress = config.useCompression
        se.halfConnection = !fullDuplex
        se.maxConnection = config.maxConnections.coerceIn(1, 32)
        se.disableNatTraversal = config.disableNatTraversal
        se.noUdpAcceleration = !tryUdpAccel
        se.noRoutingTracking = config.noRoutingTracking
        se.additionalConnectionInterval = config.additionalConnectionIntervalSec.coerceIn(1, 30)
        se.randomMacPerConnect = config.randomMacPerConnect
        se.macAddress = if (config.randomMacPerConnect) {
            newInnerMac()
        } else {
            deriveStableMac(config.serverHost, config.serverPort)
        }
    }

    internal fun shouldEnableUdpAcceleration(config: ConnectionConfig): Boolean =
        when (config.udpAccelerationPolicy) {
            UdpAccelerationPolicy.AUTO -> true
            UdpAccelerationPolicy.ONLY_ADVERTISED_UDP ->
                config.useUdp || config.udpPort > 0 || config.udpOnly
            UdpAccelerationPolicy.OFF -> false
        }

    /**
     * Build a live telemetry snapshot without fabricating values that the native
     * core does not explicitly expose.
     *
     * Index `[6]` of `nativeGetConnInfo` is the peer cert SHA-1 digest (never logged
     * or exposed here). If future or upstream builds embed self-describing tokens
     * such as `udp_accel=true` or `connections=8`, they are parsed cleanly;
     * otherwise `udpAccelActive` and `activeConnections` stay `null`.
     */
    internal fun parseRuntimeTelemetry(
        connInfo: Array<String>?,
        config: ConnectionConfig,
        fullDuplexApplied: Boolean?,
        engineName: String,
    ): SoftEtherRuntimeTelemetry {
        var udpAccelActive: Boolean? = null
        var activeConnections: Int? = null
        if (connInfo != null) {
            for (raw in connInfo) {
                val lower = raw.trim().lowercase()
                if (lower.isEmpty()) continue
                if (udpAccelActive == null && ("udp" in lower && "accel" in lower)) {
                    udpAccelActive = when {
                        "true" in lower || "yes" in lower || "active" in lower || "enabled" in lower || "on" == lower.substringAfter('=').trim() -> true
                        "false" in lower || "no" in lower || "inactive" in lower || "disabled" in lower || "off" == lower.substringAfter('=').trim() -> false
                        else -> null
                    }
                }
                if (activeConnections == null &&
                    (lower.startsWith("connections=") || lower.startsWith("num_connections=") || lower.startsWith("active_connections="))
                ) {
                    activeConnections = lower.substringAfter('=').trim().toIntOrNull()?.takeIf { it >= 0 }
                }
            }
        }
        return SoftEtherRuntimeTelemetry(
            udpAccelActive = udpAccelActive,
            activeConnections = activeConnections,
            requestedConnections = config.maxConnections.coerceIn(1, 32),
            fullDuplexApplied = fullDuplexApplied,
            effectiveMtu = config.mtu,
            udpAccelPolicyName = config.udpAccelerationPolicy.name,
            engineName = engineName,
        )
    }

    /**
     * Map native status text from `SeNative.nativeGetStatusText` to VpnM's
     * [ConnectionState] progression.
     */
    fun mapStatusTextToState(statusText: String): ConnectionState {
        val lower = statusText.lowercase()
        return when {
            "negotiating" in lower -> ConnectionState.PROTOCOL_HANDSHAKE
            "authenticating" in lower -> ConnectionState.AUTHENTICATING
            "applying ipv4" in lower || "applying ipv6" in lower -> ConnectionState.SESSION_SETUP
            "reconnecting" in lower -> ConnectionState.CONNECTING
            else -> ConnectionState.TLS_HANDSHAKE
        }
    }

    /**
     * TOFU verification for SoftEther 5.2.5192 peer certificates using the
     * SHA-1 digest returned in `nativeGetConnInfo(handle)[6]`.
     */
    fun verifyServerTofu(context: Context, config: ConnectionConfig, handle: Long): TofuDecision {
        val connInfo = runCatching { SeNative.nativeGetConnInfo(handle) }.getOrNull()
        val rawSha1 = connInfo?.getOrNull(6).orEmpty()
        val normalized = rawSha1.replace(":", "").trim().lowercase()
        val serverKey = ServerKey(
            hostname = config.serverHost,
            ip = config.serverHost,
            port = config.serverPort,
        )
        val prefs = context.applicationContext.getSharedPreferences(SE5_TOFU_PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getString(serverKey.canonical, null)
        val result = tofuVerify(existing, normalized)
        when (result) {
            VerifyResult.FIRST_USE -> {
                prefs.edit().putString(serverKey.canonical, normalized).apply()
                Log.i(TAG, "[TOFU] se5 first-use stored key=${serverKey.canonical} sha1=$normalized")
            }
            VerifyResult.MATCH -> {
                Log.i(TAG, "[TOFU] se5 match key=${serverKey.canonical}")
            }
            VerifyResult.MISSING -> {
                Log.e(TAG, "[TOFU] se5 missing key=${serverKey.canonical} (no peer cert SHA-1; blocking)")
            }
            VerifyResult.MISMATCH -> {
                Log.e(TAG, "[TOFU] se5 mismatch key=${serverKey.canonical} presented=$normalized")
            }
        }
        return result.toDecision()
    }

    /**
     * Build the [ConnectionConfig] handed to `SoftEtherVpnService.establishVpnInterface`
     * from DHCPv4 leases (`nativeGetIPv4Info`), option 121 routes, and the
     * resolved server bypass routes.
     */
    fun buildEffectiveTunConfig(
        baseConfig: ConnectionConfig,
        info4: Array<String>?,
        serverBypassRoutes: List<Route>,
    ): ConnectionConfig {
        val ip = info4?.getOrNull(0)?.takeIf { it.isNotBlank() } ?: baseConfig.localAddress
        val mask = info4?.getOrNull(1).orEmpty()
        val prefix = if (mask.isNotBlank()) prefixFromMask(mask) else baseConfig.prefixLength

        val extraRoutes = parseOption121Routes(info4?.getOrNull(5).orEmpty())
        val combinedRoutes = (baseConfig.routes + extraRoutes).distinct()

        val existingBypass = if (baseConfig.splitRoutingEnabled) baseConfig.bypassRoutes else emptyList()
        val combinedBypass = (existingBypass + serverBypassRoutes).distinct()

        return baseConfig.copy(
            localAddress = ip,
            prefixLength = prefix,
            routes = combinedRoutes,
            splitRoutingEnabled = combinedBypass.isNotEmpty() || baseConfig.splitRoutingEnabled,
            bypassRoutes = combinedBypass,
        )
    }

    fun prefixFromMask(mask: String): Int {
        val parts = mask.trim().split('.')
        if (parts.size != 4) return 24
        var value = 0
        for (p in parts) {
            val octet = p.toIntOrNull()?.takeIf { it in 0..255 } ?: return 24
            value = (value shl 8) or octet
        }
        var prefix = 0
        var seenZero = false
        for (bit in 31 downTo 0) {
            val isOne = ((value ushr bit) and 1) == 1
            if (isOne) {
                if (seenZero) return prefix
                prefix++
            } else {
                seenZero = true
            }
        }
        return prefix
    }

    internal fun parseOption121Routes(serialized: String): List<Route> {
        if (serialized.isBlank()) return emptyList()
        val routes = mutableListOf<Route>()
        for (entry in serialized.split(';')) {
            val destPart = entry.substringBefore('@').trim()
            if (destPart.isEmpty()) continue
            val slash = destPart.indexOf('/')
            if (slash <= 0) continue
            val addr = destPart.substring(0, slash).trim()
            val plen = destPart.substring(slash + 1).trim().toIntOrNull() ?: continue
            if (addr.isNotEmpty() && plen in 1..32) {
                routes.add(Route(addr, plen))
            }
        }
        return routes
    }

    fun captureTrafficBaseline(): TrafficBaseline {
        val uid = Process.myUid()
        return TrafficBaseline(
            rxBytes = sanitizeCounter(TrafficStats.getUidRxBytes(uid)),
            txBytes = sanitizeCounter(TrafficStats.getUidTxBytes(uid)),
            rxPackets = sanitizeCounter(TrafficStats.getUidRxPackets(uid)),
            txPackets = sanitizeCounter(TrafficStats.getUidTxPackets(uid)),
        )
    }

    private fun sanitizeCounter(value: Long): Long = if (value < 0L) 0L else value
}
