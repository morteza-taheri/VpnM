package vn.unlimit.softether.model

import android.os.Parcel
import android.os.Parcelable

/**
 * Authentication method for SoftEther VPN connection
 */
enum class AuthMethod {
    AUTO,           // Auto-detect: password if non-empty, else anonymous
    ANONYMOUS,      // Anonymous authentication (no password)
    PASSWORD,       // Hashed password authentication (CLIENT_AUTHTYPE_PASSWORD)
    PLAIN_PASSWORD  // Plain text password for RADIUS authentication (CLIENT_AUTHTYPE_PLAIN_PASSWORD)
}

/**
 * Controls whether SoftEther attempts UDP Acceleration for data transport.
 */
enum class UdpAccelerationPolicy {
    /** Always request UDP Acceleration (even on TCP-only servers via TCP control channel). */
    AUTO,
    /** Request UDP Acceleration only when the server advertises a UDP port or UDP transport is selected. */
    ONLY_ADVERTISED_UDP,
    /** Disable UDP Acceleration and force pure TCP/TLS transport (for restrictive networks). */
    OFF
}

/**
 * Controls SoftEther half/full-duplex negotiation policy.
 */
enum class DuplexPolicy {
    /** Prefer Full-Duplex by default; fall back to Half-Duplex only on severely constrained devices. */
    AUTO_FULL,
    /** Always request Full-Duplex (all TCP connections carry both directions). */
    FULL,
    /** Always request Half-Duplex (separate directional C2S/S2C connections). */
    HALF
}

/**
 * Configuration for SoftEther VPN connection
 */
data class ConnectionConfig(
    val serverHost: String,
    val serverPort: Int = 443,
    val username: String,
    val password: String,
    val virtualHub: String = "VPN",
    val sessionName: String = "SoftEther VPN",
    val localAddress: String = "10.21.0.2",
    val prefixLength: Int = 24,
    val dnsServer: String = "8.8.8.8",
    val secondaryDnsServer: String = "8.8.4.4",
    val mtu: Int = 1400,
    val routes: List<Route> = listOf(Route("0.0.0.0", 0)), // Default route all traffic
    val localAddressV6: String = "",
    val prefixLengthV6: Int = 128,
    val dnsServerV6: String = "2001:4860:4860::8888",
    val routesV6: List<Route> = listOf(Route("::", 0)),
    val excludedApps: List<String> = emptyList(), // Apps excluded from VPN (bypass VPN tunnel)
    val isMetered: Boolean = false,
    val useTcp: Boolean = true,
    val useUdp: Boolean = false,
    val udpPort: Int = 0, // SoftEther UDP port (seUdpPort); enables the direct R-UDP stage
    val udpOnly: Boolean = false, // seTcpPort <= 0; skips the doomed direct-TCP attempt
    val connectTimeoutMs: Int = 30000,
    val keepAliveIntervalMs: Int = 60000,
    val country: String = "",
    val isL2TPSupport: Boolean = false,
    val isSSTPSupport: Boolean = false,
    val authMethod: AuthMethod = AuthMethod.AUTO,
    val clientProductName: String = "VPN Gate Connector",
    val clientVersion: String = "1.0.0",
    val clientBuild: Int = 1,
    // Target number of concurrent TCP connections requested in the login PACK.
    // The native ceiling is 32; the app's fresh-install default is 16.
    val maxConnections: Int = 16,
    // Manual override for half/full-duplex auto-selection.
    // null = auto-select (defaults to Full-Duplex on modern devices); true = force full-duplex;
    // false = force half-duplex (directional C2S/S2C split).
    val fullDuplex: Boolean? = null,
    // Split routing is opt-in; defaults preserve the historical route set.
    val splitRoutingEnabled: Boolean = false,
    // Numeric IPv4/IPv6 CIDRs that should bypass the VPN when enabled.
    val bypassRoutes: List<Route> = emptyList(),
    // UDP Acceleration policy; defaults to AUTO (try UDP Acceleration even on TCP-only servers).
    val udpAccelerationPolicy: UdpAccelerationPolicy = UdpAccelerationPolicy.AUTO,
    // SoftEther payload compression (ClientOption/UseCompress). Default false saves CPU on encrypted/fast links.
    val useCompression: Boolean = false,
    // SoftEther NAT Traversal (ClientOption/DisableNatTraversal). Default false keeps NAT-T enabled for CGNAT/mobile.
    val disableNatTraversal: Boolean = false,
    // SoftEther routing-table tracking (ClientOption/NoRoutingTracking). Default true is recommended on Android VpnService.
    val noRoutingTracking: Boolean = true,
    // Generate a fresh locally-administered virtual MAC per connect instead of a deterministic per-server MAC.
    val randomMacPerConnect: Boolean = false,
    // Delay (seconds) between establishing additional parallel TCP connections (1..30, default 1).
    val additionalConnectionIntervalSec: Int = 1,
    // Verify server TLS certificate against Android CA store (default false for self-signed VPN Gate servers).
    val checkServerCert: Boolean = false
) : Parcelable {

    constructor(parcel: Parcel) : this(
        serverHost = parcel.readString() ?: "",
        serverPort = parcel.readInt(),
        username = parcel.readString() ?: "",
        password = parcel.readString() ?: "",
        virtualHub = parcel.readString() ?: "VPN",
        sessionName = parcel.readString() ?: "SoftEther VPN",
        localAddress = parcel.readString() ?: "10.21.0.2",
        prefixLength = parcel.readInt(),
        dnsServer = parcel.readString() ?: "8.8.8.8",
        secondaryDnsServer = parcel.readString() ?: "8.8.4.4",
        mtu = parcel.readInt(),
        routes = parcel.createTypedArrayList(Route.CREATOR) ?: listOf(Route("0.0.0.0", 0)),
        localAddressV6 = parcel.readString() ?: "",
        prefixLengthV6 = parcel.readInt(),
        dnsServerV6 = parcel.readString() ?: "2001:4860:4860::8888",
        routesV6 = parcel.createTypedArrayList(Route.CREATOR) ?: listOf(Route("::", 0)),
        excludedApps = parcel.createStringArrayList() ?: emptyList(),
        isMetered = parcel.readByte() != 0.toByte(),
        useTcp = parcel.readByte() != 0.toByte(),
        useUdp = parcel.readByte() != 0.toByte(),
        udpPort = parcel.readInt(),
        udpOnly = parcel.readByte() != 0.toByte(),
        connectTimeoutMs = parcel.readInt(),
        keepAliveIntervalMs = parcel.readInt(),
        country = parcel.readString() ?: "",
        isL2TPSupport = parcel.readByte() != 0.toByte(),
        isSSTPSupport = parcel.readByte() != 0.toByte(),
        authMethod = runCatching {
            AuthMethod.valueOf(parcel.readString() ?: AuthMethod.AUTO.name)
        }.getOrDefault(AuthMethod.AUTO),
        clientProductName = parcel.readString() ?: "VPN Gate Connector",
        clientVersion = parcel.readString() ?: "1.0.0",
        clientBuild = parcel.readInt(),
        maxConnections = parcel.readInt(),
        fullDuplex = parcel.readByte().let { b ->
            when (b) {
                0.toByte() -> null
                1.toByte() -> true
                else -> false
            }
        },
        splitRoutingEnabled = parcel.readByte() != 0.toByte(),
        bypassRoutes = parcel.createTypedArrayList(Route.CREATOR) ?: emptyList(),
        udpAccelerationPolicy = runCatching {
            UdpAccelerationPolicy.valueOf(parcel.readString() ?: UdpAccelerationPolicy.AUTO.name)
        }.getOrDefault(UdpAccelerationPolicy.AUTO),
        useCompression = parcel.readByte() != 0.toByte(),
        disableNatTraversal = parcel.readByte() != 0.toByte(),
        noRoutingTracking = parcel.readByte() != 0.toByte(),
        randomMacPerConnect = parcel.readByte() != 0.toByte(),
        additionalConnectionIntervalSec = parcel.readInt(),
        checkServerCert = parcel.readByte() != 0.toByte()
    )

    override fun writeToParcel(parcel: Parcel, flags: Int) {
        parcel.writeString(serverHost)
        parcel.writeInt(serverPort)
        parcel.writeString(username)
        parcel.writeString(password)
        parcel.writeString(virtualHub)
        parcel.writeString(sessionName)
        parcel.writeString(localAddress)
        parcel.writeInt(prefixLength)
        parcel.writeString(dnsServer)
        parcel.writeString(secondaryDnsServer)
        parcel.writeInt(mtu)
        parcel.writeTypedList(routes)
        parcel.writeString(localAddressV6)
        parcel.writeInt(prefixLengthV6)
        parcel.writeString(dnsServerV6)
        parcel.writeTypedList(routesV6)
        parcel.writeStringList(excludedApps)
        parcel.writeByte(if (isMetered) 1 else 0)
        parcel.writeByte(if (useTcp) 1 else 0)
        parcel.writeByte(if (useUdp) 1 else 0)
        parcel.writeInt(udpPort)
        parcel.writeByte(if (udpOnly) 1 else 0)
        parcel.writeInt(connectTimeoutMs)
        parcel.writeInt(keepAliveIntervalMs)
        parcel.writeString(country)
        parcel.writeByte(if (isL2TPSupport) 1 else 0)
        parcel.writeByte(if (isSSTPSupport) 1 else 0)
        parcel.writeString(authMethod.name)
        parcel.writeString(clientProductName)
        parcel.writeString(clientVersion)
        parcel.writeInt(clientBuild)
        parcel.writeInt(maxConnections)
        parcel.writeByte(when (fullDuplex) {
            null -> 0
            true -> 1
            false -> 2
        })
        parcel.writeByte(if (splitRoutingEnabled) 1 else 0)
        parcel.writeTypedList(bypassRoutes)
        parcel.writeString(udpAccelerationPolicy.name)
        parcel.writeByte(if (useCompression) 1 else 0)
        parcel.writeByte(if (disableNatTraversal) 1 else 0)
        parcel.writeByte(if (noRoutingTracking) 1 else 0)
        parcel.writeByte(if (randomMacPerConnect) 1 else 0)
        parcel.writeInt(additionalConnectionIntervalSec)
        parcel.writeByte(if (checkServerCert) 1 else 0)
    }

    override fun describeContents(): Int = 0

    companion object CREATOR : Parcelable.Creator<ConnectionConfig> {
        override fun createFromParcel(parcel: Parcel): ConnectionConfig {
            return ConnectionConfig(parcel)
        }

        override fun newArray(size: Int): Array<ConnectionConfig?> {
            return arrayOfNulls(size)
        }
    }
}

/**
 * Route configuration for VPN tunnel
 */
data class Route(
    val address: String,
    val prefixLength: Int
) : Parcelable {

    constructor(parcel: Parcel) : this(
        address = parcel.readString() ?: "",
        prefixLength = parcel.readInt()
    )

    override fun writeToParcel(parcel: Parcel, flags: Int) {
        parcel.writeString(address)
        parcel.writeInt(prefixLength)
    }

    override fun describeContents(): Int = 0

    companion object CREATOR : Parcelable.Creator<Route> {
        override fun createFromParcel(parcel: Parcel): Route {
            return Route(parcel)
        }

        override fun newArray(size: Int): Array<Route?> {
            return arrayOfNulls(size)
        }
    }
}

/**
 * Server information from VPNGate or other sources
 */
data class ServerInfo(
    val ip: String,
    val port: Int,
    val hostname: String = "",
    val country: String = "",
    val score: Int = 0,
    val ping: Int = 0,
    val speed: Long = 0,
    val sessionCount: Int = 0,
    val uptime: Long = 0,
    val operator: String = "",
    val message: String = "",
    val supportsSoftEther: Boolean = true
)

/**
 * Connection state enumeration
 */
enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    TLS_HANDSHAKE,
    PROTOCOL_HANDSHAKE,
    AUTHENTICATING,
    SESSION_SETUP,
    CONNECTED,
    DISCONNECTING,
    ERROR
}
