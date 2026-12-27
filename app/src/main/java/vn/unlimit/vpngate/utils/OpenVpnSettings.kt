package vn.unlimit.vpngate.utils

import de.blinkt.openvpn.VpnProfile
import vn.unlimit.vpngate.App
import java.util.Locale

data class OpenVpnSettingsState(
    val tunMtu: Int = OpenVpnSettings.DEFAULT_TUN_MTU,
    val mssFix: Int = OpenVpnSettings.DEFAULT_MSS_FIX,
    val udpFragment: Int = OpenVpnSettings.DEFAULT_UDP_FRAGMENT,
    val socketBufferPreset: String = OpenVpnSettings.SOCKET_BUFFER_PROFILE,
    val tcpNoDelay: Boolean = OpenVpnSettings.DEFAULT_TCP_NODELAY,
    val fastIo: Boolean = OpenVpnSettings.DEFAULT_FAST_IO,
    val useFloat: Boolean = OpenVpnSettings.DEFAULT_USE_FLOAT,
    val nobindMode: String = OpenVpnSettings.TRI_STATE_PROFILE,
    val lzoMode: String = OpenVpnSettings.LZO_PROFILE,
    val ipv6Mode: String = OpenVpnSettings.IPV6_PROFILE,
    val blockUnusedAf: Boolean = OpenVpnSettings.DEFAULT_BLOCK_UNUSED_AF,
    val allowLocalLanMode: String = OpenVpnSettings.LOCAL_LAN_PROFILE,
    val pushPeerInfo: Boolean = OpenVpnSettings.DEFAULT_PUSH_PEER_INFO,
    val persistTunMode: String = OpenVpnSettings.TRI_STATE_PROFILE,
    val connectRetrySec: Int = OpenVpnSettings.DEFAULT_CONNECT_RETRY_SEC,
    val connectRetryMax: Int = OpenVpnSettings.DEFAULT_CONNECT_RETRY_MAX,
    val connectRetryMaxTimeSec: Int = OpenVpnSettings.DEFAULT_CONNECT_RETRY_MAX_TIME_SEC,
    val connectTimeoutSec: Int = OpenVpnSettings.DEFAULT_CONNECT_TIMEOUT_SEC,
    val authRetryMode: String = OpenVpnSettings.AUTH_RETRY_PROFILE,
    val compatMode: String = OpenVpnSettings.DEFAULT_COMPAT_MODE,
    val dataCiphersPreset: String = OpenVpnSettings.DATA_CIPHERS_PROFILE,
    val useLegacyProvider: Boolean = OpenVpnSettings.DEFAULT_USE_LEGACY_PROVIDER,
    val tlsCertProfile: String = OpenVpnSettings.TLS_CERT_PROFILE_DEFAULT,
    val serverCertVerifyMode: String = OpenVpnSettings.SERVER_CERT_VERIFY_PROFILE,
    val customDirectives: String = "",
)

/**
 * Persisted OpenVPN advanced tuning parameters backed by [DataUtil] and applied
 * identically across Manual (`DetailActivity`), Status reconnect (`StatusViewModel`),
 * and Auto Mode (`AndroidConnectionAdapter`).
 */
object OpenVpnSettings {
    const val KEY_TUN_MTU = "SETTING_OPENVPN_TUN_MTU"
    const val KEY_MSS_FIX = "SETTING_OPENVPN_MSS_FIX"
    const val KEY_UDP_FRAGMENT = "SETTING_OPENVPN_UDP_FRAGMENT"
    const val KEY_SOCKET_BUFFER = "SETTING_OPENVPN_SOCKET_BUFFER"
    const val KEY_TCP_NODELAY = "SETTING_OPENVPN_TCP_NODELAY"
    const val KEY_FAST_IO = "SETTING_OPENVPN_FAST_IO"
    const val KEY_USE_FLOAT = "SETTING_OPENVPN_USE_FLOAT"
    const val KEY_NOBIND = "SETTING_OPENVPN_NOBIND"
    const val KEY_LZO_MODE = "SETTING_OPENVPN_LZO_MODE"
    const val KEY_IPV6_MODE = "SETTING_OPENVPN_IPV6_MODE"
    const val KEY_BLOCK_UNUSED_AF = "SETTING_OPENVPN_BLOCK_UNUSED_AF"
    const val KEY_ALLOW_LOCAL_LAN = "SETTING_OPENVPN_ALLOW_LOCAL_LAN"
    const val KEY_PUSH_PEER_INFO = "SETTING_OPENVPN_PUSH_PEER_INFO"
    const val KEY_PERSIST_TUN = "SETTING_OPENVPN_PERSIST_TUN"
    const val KEY_CONNECT_RETRY_SEC = "SETTING_OPENVPN_CONNECT_RETRY_SEC"
    const val KEY_CONNECT_RETRY_MAX = "SETTING_OPENVPN_CONNECT_RETRY_MAX"
    const val KEY_CONNECT_RETRY_MAX_TIME_SEC = "SETTING_OPENVPN_CONNECT_RETRY_MAX_TIME_SEC"
    const val KEY_CONNECT_TIMEOUT_SEC = "SETTING_OPENVPN_CONNECT_TIMEOUT_SEC"
    const val KEY_AUTH_RETRY_MODE = "SETTING_OPENVPN_AUTH_RETRY_MODE"
    const val KEY_COMPAT_MODE = "SETTING_OPENVPN_COMPAT_MODE"
    const val KEY_DATA_CIPHERS = "SETTING_OPENVPN_DATA_CIPHERS"
    const val KEY_USE_LEGACY_PROVIDER = "SETTING_OPENVPN_USE_LEGACY_PROVIDER"
    const val KEY_TLS_CERT_PROFILE = "SETTING_OPENVPN_TLS_CERT_PROFILE"
    const val KEY_SERVER_CERT_VERIFY = "SETTING_OPENVPN_SERVER_CERT_VERIFY"
    const val KEY_CUSTOM_DIRECTIVES = "SETTING_OPENVPN_CUSTOM_DIRECTIVES"

    const val DEFAULT_TUN_MTU = 0 // 0 = keep .ovpn profile value
    val TUN_MTU_OPTIONS = listOf(0, 1280, 1360, 1400, 1420, 1500)

    const val DEFAULT_MSS_FIX = -1 // -1 = keep .ovpn profile value; 0 = disabled
    val MSS_FIX_OPTIONS = listOf(-1, 0, 1200, 1280, 1360, 1400, 1450)

    const val DEFAULT_UDP_FRAGMENT = 0 // 0 = disabled
    val UDP_FRAGMENT_OPTIONS = listOf(0, 1200, 1280, 1300, 1360, 1400)

    const val SOCKET_BUFFER_PROFILE = "profile"
    const val SOCKET_BUFFER_256KB = "256kb"
    const val SOCKET_BUFFER_512KB = "512kb"
    const val SOCKET_BUFFER_1MB = "1mb"
    val SOCKET_BUFFER_OPTIONS = listOf(
        SOCKET_BUFFER_PROFILE,
        SOCKET_BUFFER_256KB,
        SOCKET_BUFFER_512KB,
        SOCKET_BUFFER_1MB,
    )

    const val DEFAULT_TCP_NODELAY = false
    const val DEFAULT_FAST_IO = false
    const val DEFAULT_USE_FLOAT = false

    const val TRI_STATE_PROFILE = "profile"
    const val TRI_STATE_ON = "on"
    const val TRI_STATE_OFF = "off"
    val TRI_STATE_OPTIONS = listOf(TRI_STATE_PROFILE, TRI_STATE_ON, TRI_STATE_OFF)

    const val LZO_PROFILE = "profile"
    const val LZO_ON = "on"
    const val LZO_OFF = "off"
    val LZO_MODE_OPTIONS = listOf(LZO_PROFILE, LZO_ON, LZO_OFF)

    const val IPV6_PROFILE = "profile"
    const val IPV6_ENABLE = "enable"
    const val IPV6_DISABLE = "disable"
    val IPV6_MODE_OPTIONS = listOf(IPV6_PROFILE, IPV6_ENABLE, IPV6_DISABLE)

    const val DEFAULT_BLOCK_UNUSED_AF = true

    const val LOCAL_LAN_PROFILE = "profile"
    const val LOCAL_LAN_ALLOW = "allow"
    const val LOCAL_LAN_BLOCK = "block"
    val LOCAL_LAN_OPTIONS = listOf(LOCAL_LAN_PROFILE, LOCAL_LAN_ALLOW, LOCAL_LAN_BLOCK)

    const val DEFAULT_PUSH_PEER_INFO = false

    const val DEFAULT_CONNECT_RETRY_SEC = -1 // -1 = keep .ovpn profile value
    val CONNECT_RETRY_OPTIONS = listOf(-1, 1, 2, 3, 5, 10)

    const val DEFAULT_CONNECT_RETRY_MAX = -2 // -2 = keep .ovpn profile value; -1 = unlimited
    val CONNECT_RETRY_MAX_OPTIONS = listOf(-2, -1, 1, 2, 3, 5, 10)

    const val DEFAULT_CONNECT_RETRY_MAX_TIME_SEC = -1 // -1 = keep .ovpn profile value
    val CONNECT_RETRY_MAX_TIME_OPTIONS = listOf(-1, 30, 60, 120, 300)

    const val DEFAULT_CONNECT_TIMEOUT_SEC = 0 // 0 = keep .ovpn / library default
    val CONNECT_TIMEOUT_OPTIONS = listOf(0, 10, 15, 20, 30, 45, 60, 120)

    const val AUTH_RETRY_PROFILE = "profile"
    const val AUTH_RETRY_FORGET = "forget"
    const val AUTH_RETRY_NOINTERACT = "nointeract"
    val AUTH_RETRY_OPTIONS = listOf(AUTH_RETRY_PROFILE, AUTH_RETRY_FORGET, AUTH_RETRY_NOINTERACT)

    const val COMPAT_24X = "2.4"
    const val COMPAT_25X = "2.5"
    const val COMPAT_26X = "2.6"
    const val COMPAT_PROFILE = "profile"
    const val DEFAULT_COMPAT_MODE = COMPAT_24X
    val COMPAT_MODE_OPTIONS = listOf(COMPAT_24X, COMPAT_25X, COMPAT_26X, COMPAT_PROFILE)

    const val DATA_CIPHERS_PROFILE = "profile"
    const val DATA_CIPHERS_MODERN = "modern"
    const val DATA_CIPHERS_CHACHA_FIRST = "chacha_first"
    const val DATA_CIPHERS_BALANCED = "balanced"
    const val DATA_CIPHERS_LEGACY_CBC = "legacy_cbc"
    val DATA_CIPHERS_OPTIONS = listOf(
        DATA_CIPHERS_PROFILE,
        DATA_CIPHERS_MODERN,
        DATA_CIPHERS_CHACHA_FIRST,
        DATA_CIPHERS_BALANCED,
        DATA_CIPHERS_LEGACY_CBC,
    )

    const val DEFAULT_USE_LEGACY_PROVIDER = false

    const val TLS_CERT_PROFILE_DEFAULT = "profile"
    val TLS_CERT_PROFILE_OPTIONS = listOf("profile", "preferred", "legacy", "insecure", "suiteb")

    const val SERVER_CERT_VERIFY_PROFILE = "profile"
    const val SERVER_CERT_VERIFY_REQUIRE = "require"
    const val SERVER_CERT_VERIFY_DISABLE = "disable"
    val SERVER_CERT_VERIFY_OPTIONS = listOf(
        SERVER_CERT_VERIFY_PROFILE,
        SERVER_CERT_VERIFY_REQUIRE,
        SERVER_CERT_VERIFY_DISABLE,
    )

    fun load(dataUtil: DataUtil): OpenVpnSettingsState = OpenVpnSettingsState(
        tunMtu = getTunMtu(dataUtil),
        mssFix = getMssFix(dataUtil),
        udpFragment = getUdpFragment(dataUtil),
        socketBufferPreset = getSocketBufferPreset(dataUtil),
        tcpNoDelay = getTcpNoDelay(dataUtil),
        fastIo = getFastIo(dataUtil),
        useFloat = getUseFloat(dataUtil),
        nobindMode = getNobindMode(dataUtil),
        lzoMode = getLzoMode(dataUtil),
        ipv6Mode = getIpv6Mode(dataUtil),
        blockUnusedAf = getBlockUnusedAf(dataUtil),
        allowLocalLanMode = getAllowLocalLanMode(dataUtil),
        pushPeerInfo = getPushPeerInfo(dataUtil),
        persistTunMode = getPersistTunMode(dataUtil),
        connectRetrySec = getConnectRetrySec(dataUtil),
        connectRetryMax = getConnectRetryMax(dataUtil),
        connectRetryMaxTimeSec = getConnectRetryMaxTimeSec(dataUtil),
        connectTimeoutSec = getConnectTimeoutSec(dataUtil),
        authRetryMode = getAuthRetryMode(dataUtil),
        compatMode = getCompatMode(dataUtil),
        dataCiphersPreset = getDataCiphersPreset(dataUtil),
        useLegacyProvider = getUseLegacyProvider(dataUtil),
        tlsCertProfile = getTlsCertProfile(dataUtil),
        serverCertVerifyMode = getServerCertVerifyMode(dataUtil),
        customDirectives = getCustomDirectives(dataUtil),
    )

    fun getTunMtu(dataUtil: DataUtil): Int =
        dataUtil.getIntSetting(KEY_TUN_MTU, DEFAULT_TUN_MTU).let {
            if (it in TUN_MTU_OPTIONS) it else DEFAULT_TUN_MTU
        }

    fun setTunMtu(dataUtil: DataUtil, value: Int) {
        dataUtil.setIntSetting(KEY_TUN_MTU, if (value in TUN_MTU_OPTIONS) value else DEFAULT_TUN_MTU)
    }

    fun getMssFix(dataUtil: DataUtil): Int =
        dataUtil.getIntSetting(KEY_MSS_FIX, DEFAULT_MSS_FIX).let {
            if (it in MSS_FIX_OPTIONS) it else DEFAULT_MSS_FIX
        }

    fun setMssFix(dataUtil: DataUtil, value: Int) {
        dataUtil.setIntSetting(KEY_MSS_FIX, if (value in MSS_FIX_OPTIONS) value else DEFAULT_MSS_FIX)
    }

    fun getUdpFragment(dataUtil: DataUtil): Int =
        dataUtil.getIntSetting(KEY_UDP_FRAGMENT, DEFAULT_UDP_FRAGMENT).let {
            if (it in UDP_FRAGMENT_OPTIONS) it else DEFAULT_UDP_FRAGMENT
        }

    fun setUdpFragment(dataUtil: DataUtil, value: Int) {
        dataUtil.setIntSetting(
            KEY_UDP_FRAGMENT,
            if (value in UDP_FRAGMENT_OPTIONS) value else DEFAULT_UDP_FRAGMENT,
        )
    }

    fun getSocketBufferPreset(dataUtil: DataUtil): String {
        val raw = dataUtil.getStringSetting(KEY_SOCKET_BUFFER, SOCKET_BUFFER_PROFILE)
        return if (raw in SOCKET_BUFFER_OPTIONS) raw!! else SOCKET_BUFFER_PROFILE
    }

    fun setSocketBufferPreset(dataUtil: DataUtil, preset: String) {
        dataUtil.setStringSetting(
            KEY_SOCKET_BUFFER,
            if (preset in SOCKET_BUFFER_OPTIONS) preset else SOCKET_BUFFER_PROFILE,
        )
    }

    fun getTcpNoDelay(dataUtil: DataUtil): Boolean =
        dataUtil.getBooleanSetting(KEY_TCP_NODELAY, DEFAULT_TCP_NODELAY)

    fun setTcpNoDelay(dataUtil: DataUtil, enabled: Boolean) {
        dataUtil.setBooleanSetting(KEY_TCP_NODELAY, enabled)
    }

    fun getFastIo(dataUtil: DataUtil): Boolean =
        dataUtil.getBooleanSetting(KEY_FAST_IO, DEFAULT_FAST_IO)

    fun setFastIo(dataUtil: DataUtil, enabled: Boolean) {
        dataUtil.setBooleanSetting(KEY_FAST_IO, enabled)
    }

    fun getUseFloat(dataUtil: DataUtil): Boolean =
        dataUtil.getBooleanSetting(KEY_USE_FLOAT, DEFAULT_USE_FLOAT)

    fun setUseFloat(dataUtil: DataUtil, enabled: Boolean) {
        dataUtil.setBooleanSetting(KEY_USE_FLOAT, enabled)
    }

    fun getNobindMode(dataUtil: DataUtil): String {
        val raw = dataUtil.getStringSetting(KEY_NOBIND, TRI_STATE_PROFILE)
        return if (raw in TRI_STATE_OPTIONS) raw!! else TRI_STATE_PROFILE
    }

    fun setNobindMode(dataUtil: DataUtil, mode: String) {
        dataUtil.setStringSetting(KEY_NOBIND, if (mode in TRI_STATE_OPTIONS) mode else TRI_STATE_PROFILE)
    }

    fun getLzoMode(dataUtil: DataUtil): String {
        val raw = dataUtil.getStringSetting(KEY_LZO_MODE, LZO_PROFILE)
        return if (raw in LZO_MODE_OPTIONS) raw!! else LZO_PROFILE
    }

    fun setLzoMode(dataUtil: DataUtil, mode: String) {
        dataUtil.setStringSetting(KEY_LZO_MODE, if (mode in LZO_MODE_OPTIONS) mode else LZO_PROFILE)
    }

    fun getIpv6Mode(dataUtil: DataUtil): String {
        val raw = dataUtil.getStringSetting(KEY_IPV6_MODE, IPV6_PROFILE)
        return if (raw in IPV6_MODE_OPTIONS) raw!! else IPV6_PROFILE
    }

    fun setIpv6Mode(dataUtil: DataUtil, mode: String) {
        dataUtil.setStringSetting(KEY_IPV6_MODE, if (mode in IPV6_MODE_OPTIONS) mode else IPV6_PROFILE)
    }

    fun getBlockUnusedAf(dataUtil: DataUtil): Boolean =
        dataUtil.getBooleanSetting(KEY_BLOCK_UNUSED_AF, DEFAULT_BLOCK_UNUSED_AF)

    fun setBlockUnusedAf(dataUtil: DataUtil, enabled: Boolean) {
        dataUtil.setBooleanSetting(KEY_BLOCK_UNUSED_AF, enabled)
    }

    fun getAllowLocalLanMode(dataUtil: DataUtil): String {
        val raw = dataUtil.getStringSetting(KEY_ALLOW_LOCAL_LAN, LOCAL_LAN_PROFILE)
        return if (raw in LOCAL_LAN_OPTIONS) raw!! else LOCAL_LAN_PROFILE
    }

    fun setAllowLocalLanMode(dataUtil: DataUtil, mode: String) {
        dataUtil.setStringSetting(
            KEY_ALLOW_LOCAL_LAN,
            if (mode in LOCAL_LAN_OPTIONS) mode else LOCAL_LAN_PROFILE,
        )
    }

    fun getPushPeerInfo(dataUtil: DataUtil): Boolean =
        dataUtil.getBooleanSetting(KEY_PUSH_PEER_INFO, DEFAULT_PUSH_PEER_INFO)

    fun setPushPeerInfo(dataUtil: DataUtil, enabled: Boolean) {
        dataUtil.setBooleanSetting(KEY_PUSH_PEER_INFO, enabled)
    }

    fun getPersistTunMode(dataUtil: DataUtil): String {
        val raw = dataUtil.getStringSetting(KEY_PERSIST_TUN, TRI_STATE_PROFILE)
        return if (raw in TRI_STATE_OPTIONS) raw!! else TRI_STATE_PROFILE
    }

    fun setPersistTunMode(dataUtil: DataUtil, mode: String) {
        dataUtil.setStringSetting(
            KEY_PERSIST_TUN,
            if (mode in TRI_STATE_OPTIONS) mode else TRI_STATE_PROFILE,
        )
    }

    fun getConnectRetrySec(dataUtil: DataUtil): Int =
        dataUtil.getIntSetting(KEY_CONNECT_RETRY_SEC, DEFAULT_CONNECT_RETRY_SEC).let {
            if (it in CONNECT_RETRY_OPTIONS) it else DEFAULT_CONNECT_RETRY_SEC
        }

    fun setConnectRetrySec(dataUtil: DataUtil, value: Int) {
        dataUtil.setIntSetting(
            KEY_CONNECT_RETRY_SEC,
            if (value in CONNECT_RETRY_OPTIONS) value else DEFAULT_CONNECT_RETRY_SEC,
        )
    }

    fun getConnectRetryMax(dataUtil: DataUtil): Int =
        dataUtil.getIntSetting(KEY_CONNECT_RETRY_MAX, DEFAULT_CONNECT_RETRY_MAX).let {
            if (it in CONNECT_RETRY_MAX_OPTIONS) it else DEFAULT_CONNECT_RETRY_MAX
        }

    fun setConnectRetryMax(dataUtil: DataUtil, value: Int) {
        dataUtil.setIntSetting(
            KEY_CONNECT_RETRY_MAX,
            if (value in CONNECT_RETRY_MAX_OPTIONS) value else DEFAULT_CONNECT_RETRY_MAX,
        )
    }

    fun getConnectRetryMaxTimeSec(dataUtil: DataUtil): Int =
        dataUtil.getIntSetting(KEY_CONNECT_RETRY_MAX_TIME_SEC, DEFAULT_CONNECT_RETRY_MAX_TIME_SEC).let {
            if (it in CONNECT_RETRY_MAX_TIME_OPTIONS) it else DEFAULT_CONNECT_RETRY_MAX_TIME_SEC
        }

    fun setConnectRetryMaxTimeSec(dataUtil: DataUtil, value: Int) {
        dataUtil.setIntSetting(
            KEY_CONNECT_RETRY_MAX_TIME_SEC,
            if (value in CONNECT_RETRY_MAX_TIME_OPTIONS) value else DEFAULT_CONNECT_RETRY_MAX_TIME_SEC,
        )
    }

    fun getConnectTimeoutSec(dataUtil: DataUtil): Int =
        dataUtil.getIntSetting(KEY_CONNECT_TIMEOUT_SEC, DEFAULT_CONNECT_TIMEOUT_SEC).let {
            if (it in CONNECT_TIMEOUT_OPTIONS) it else DEFAULT_CONNECT_TIMEOUT_SEC
        }

    fun setConnectTimeoutSec(dataUtil: DataUtil, value: Int) {
        dataUtil.setIntSetting(
            KEY_CONNECT_TIMEOUT_SEC,
            if (value in CONNECT_TIMEOUT_OPTIONS) value else DEFAULT_CONNECT_TIMEOUT_SEC,
        )
    }

    fun getAuthRetryMode(dataUtil: DataUtil): String {
        val raw = dataUtil.getStringSetting(KEY_AUTH_RETRY_MODE, AUTH_RETRY_PROFILE)
        return if (raw in AUTH_RETRY_OPTIONS) raw!! else AUTH_RETRY_PROFILE
    }

    fun setAuthRetryMode(dataUtil: DataUtil, mode: String) {
        dataUtil.setStringSetting(
            KEY_AUTH_RETRY_MODE,
            if (mode in AUTH_RETRY_OPTIONS) mode else AUTH_RETRY_PROFILE,
        )
    }

    fun getCompatMode(dataUtil: DataUtil): String {
        val raw = dataUtil.getStringSetting(KEY_COMPAT_MODE, DEFAULT_COMPAT_MODE)
        return if (raw in COMPAT_MODE_OPTIONS) raw!! else DEFAULT_COMPAT_MODE
    }

    fun setCompatMode(dataUtil: DataUtil, mode: String) {
        dataUtil.setStringSetting(
            KEY_COMPAT_MODE,
            if (mode in COMPAT_MODE_OPTIONS) mode else DEFAULT_COMPAT_MODE,
        )
    }

    fun getDataCiphersPreset(dataUtil: DataUtil): String {
        val raw = dataUtil.getStringSetting(KEY_DATA_CIPHERS, DATA_CIPHERS_PROFILE)
        return if (raw in DATA_CIPHERS_OPTIONS) raw!! else DATA_CIPHERS_PROFILE
    }

    fun setDataCiphersPreset(dataUtil: DataUtil, preset: String) {
        dataUtil.setStringSetting(
            KEY_DATA_CIPHERS,
            if (preset in DATA_CIPHERS_OPTIONS) preset else DATA_CIPHERS_PROFILE,
        )
    }

    fun getUseLegacyProvider(dataUtil: DataUtil): Boolean =
        dataUtil.getBooleanSetting(KEY_USE_LEGACY_PROVIDER, DEFAULT_USE_LEGACY_PROVIDER)

    fun setUseLegacyProvider(dataUtil: DataUtil, enabled: Boolean) {
        dataUtil.setBooleanSetting(KEY_USE_LEGACY_PROVIDER, enabled)
    }

    fun getTlsCertProfile(dataUtil: DataUtil): String {
        val raw = dataUtil.getStringSetting(KEY_TLS_CERT_PROFILE, TLS_CERT_PROFILE_DEFAULT)
        return if (raw in TLS_CERT_PROFILE_OPTIONS) raw!! else TLS_CERT_PROFILE_DEFAULT
    }

    fun setTlsCertProfile(dataUtil: DataUtil, profile: String) {
        dataUtil.setStringSetting(
            KEY_TLS_CERT_PROFILE,
            if (profile in TLS_CERT_PROFILE_OPTIONS) profile else TLS_CERT_PROFILE_DEFAULT,
        )
    }

    fun getServerCertVerifyMode(dataUtil: DataUtil): String {
        val raw = dataUtil.getStringSetting(KEY_SERVER_CERT_VERIFY, SERVER_CERT_VERIFY_PROFILE)
        return if (raw in SERVER_CERT_VERIFY_OPTIONS) raw!! else SERVER_CERT_VERIFY_PROFILE
    }

    fun setServerCertVerifyMode(dataUtil: DataUtil, mode: String) {
        dataUtil.setStringSetting(
            KEY_SERVER_CERT_VERIFY,
            if (mode in SERVER_CERT_VERIFY_OPTIONS) mode else SERVER_CERT_VERIFY_PROFILE,
        )
    }

    fun getCustomDirectives(dataUtil: DataUtil): String =
        dataUtil.getStringSetting(KEY_CUSTOM_DIRECTIVES, "").orEmpty()

    fun setCustomDirectives(dataUtil: DataUtil, directives: String) {
        val normalized = directives.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        dataUtil.setStringSetting(KEY_CUSTOM_DIRECTIVES, normalized)
    }

    fun resetDefaults(dataUtil: DataUtil): OpenVpnSettingsState {
        setTunMtu(dataUtil, DEFAULT_TUN_MTU)
        setMssFix(dataUtil, DEFAULT_MSS_FIX)
        setUdpFragment(dataUtil, DEFAULT_UDP_FRAGMENT)
        setSocketBufferPreset(dataUtil, SOCKET_BUFFER_PROFILE)
        setTcpNoDelay(dataUtil, DEFAULT_TCP_NODELAY)
        setFastIo(dataUtil, DEFAULT_FAST_IO)
        setUseFloat(dataUtil, DEFAULT_USE_FLOAT)
        setNobindMode(dataUtil, TRI_STATE_PROFILE)
        setLzoMode(dataUtil, LZO_PROFILE)
        setIpv6Mode(dataUtil, IPV6_PROFILE)
        setBlockUnusedAf(dataUtil, DEFAULT_BLOCK_UNUSED_AF)
        setAllowLocalLanMode(dataUtil, LOCAL_LAN_PROFILE)
        setPushPeerInfo(dataUtil, DEFAULT_PUSH_PEER_INFO)
        setPersistTunMode(dataUtil, TRI_STATE_PROFILE)
        setConnectRetrySec(dataUtil, DEFAULT_CONNECT_RETRY_SEC)
        setConnectRetryMax(dataUtil, DEFAULT_CONNECT_RETRY_MAX)
        setConnectRetryMaxTimeSec(dataUtil, DEFAULT_CONNECT_RETRY_MAX_TIME_SEC)
        setConnectTimeoutSec(dataUtil, DEFAULT_CONNECT_TIMEOUT_SEC)
        setAuthRetryMode(dataUtil, AUTH_RETRY_PROFILE)
        setCompatMode(dataUtil, DEFAULT_COMPAT_MODE)
        setDataCiphersPreset(dataUtil, DATA_CIPHERS_PROFILE)
        setUseLegacyProvider(dataUtil, DEFAULT_USE_LEGACY_PROVIDER)
        setTlsCertProfile(dataUtil, TLS_CERT_PROFILE_DEFAULT)
        setServerCertVerifyMode(dataUtil, SERVER_CERT_VERIFY_PROFILE)
        setCustomDirectives(dataUtil, "")
        return load(dataUtil)
    }

    /**
     * Applies all persisted OpenVPN settings to a parsed [VpnProfile].
     */
    fun applyToProfile(dataUtil: DataUtil, profile: VpnProfile, useUdp: Boolean) {
        val state = load(dataUtil)

        // Transport, MTU & Framing
        if (state.tunMtu > 0) {
            profile.mTunMtu = state.tunMtu
        }
        if (state.mssFix >= 0) {
            profile.mMssFix = state.mssFix
        }
        if (state.useFloat) {
            profile.mUseFloat = true
        }
        when (state.nobindMode) {
            TRI_STATE_ON -> profile.mNobind = true
            TRI_STATE_OFF -> profile.mNobind = false
        }
        when (state.lzoMode) {
            LZO_ON -> profile.mUseLzo = true
            LZO_OFF -> profile.mUseLzo = false
        }

        // Routing & Addressing
        when (state.ipv6Mode) {
            IPV6_ENABLE -> {
                profile.mUseIPv6 = true
                profile.mUseDefaultRoutev6 = true
            }
            IPV6_DISABLE -> {
                profile.mUseIPv6 = false
                profile.mUseDefaultRoutev6 = false
            }
        }
        profile.mBlockUnusedAddressFamilies = state.blockUnusedAf
        when (state.allowLocalLanMode) {
            LOCAL_LAN_ALLOW -> profile.mAllowLocalLAN = true
            LOCAL_LAN_BLOCK -> profile.mAllowLocalLAN = false
        }
        if (state.pushPeerInfo) {
            profile.mPushPeerInfo = true
        }

        // Connection, Retry & Reconnect
        when (state.persistTunMode) {
            TRI_STATE_ON -> profile.mPersistTun = true
            TRI_STATE_OFF -> profile.mPersistTun = false
        }
        if (state.connectRetrySec > 0) {
            profile.mConnectRetry = state.connectRetrySec.toString()
        }
        if (state.connectRetryMax >= -1) {
            profile.mConnectRetryMax = state.connectRetryMax.toString()
        }
        if (state.connectRetryMaxTimeSec > 0) {
            profile.mConnectRetryMaxTime = state.connectRetryMaxTimeSec.toString()
        }
        if (state.connectTimeoutSec > 0) {
            profile.mConnections?.forEach { conn ->
                if (conn != null) {
                    conn.mConnectTimeout = state.connectTimeoutSec
                }
            }
        }
        when (state.authRetryMode) {
            AUTH_RETRY_FORGET -> profile.mAuthRetry = VpnProfile.AUTH_RETRY_NONE_FORGET
            AUTH_RETRY_NOINTERACT -> profile.mAuthRetry = VpnProfile.AUTH_RETRY_NOINTERACT
        }

        // Crypto, TLS & Compatibility
        when (state.compatMode) {
            COMPAT_24X -> profile.mCompatMode = App.VPN_PROFILE_COMPAT_MODE_24X
            COMPAT_25X -> profile.mCompatMode = 20500
            COMPAT_26X -> profile.mCompatMode = 20600
            COMPAT_PROFILE -> Unit // preserve parsed compat-mode (0 unless profile specifies one)
        }
        when (state.dataCiphersPreset) {
            DATA_CIPHERS_MODERN -> profile.mDataCiphers = "AES-256-GCM:AES-128-GCM:CHACHA20-POLY1305"
            DATA_CIPHERS_CHACHA_FIRST -> profile.mDataCiphers = "CHACHA20-POLY1305:AES-256-GCM:AES-128-GCM"
            DATA_CIPHERS_BALANCED -> profile.mDataCiphers = "AES-256-GCM:AES-128-GCM:CHACHA20-POLY1305:AES-256-CBC:AES-128-CBC"
            DATA_CIPHERS_LEGACY_CBC -> profile.mDataCiphers = "AES-256-CBC:AES-128-CBC:BF-CBC"
        }
        val needsLegacyForCipher =
            profile.mDataCiphers.orEmpty().uppercase(Locale.ROOT).contains("BF-CBC") ||
                profile.mCipher.orEmpty().uppercase(Locale.ROOT) == "BF-CBC"
        profile.mUseLegacyProvider = profile.mUseLegacyProvider || state.useLegacyProvider || needsLegacyForCipher

        if (state.tlsCertProfile != TLS_CERT_PROFILE_DEFAULT) {
            profile.mTlSCertProfile = state.tlsCertProfile
        }
        when (state.serverCertVerifyMode) {
            SERVER_CERT_VERIFY_REQUIRE -> profile.mExpectTLSCert = true
            SERVER_CERT_VERIFY_DISABLE -> {
                profile.mExpectTLSCert = false
                profile.mCheckRemoteCN = false
            }
        }

        // Custom / Socket / Transport directives injected cleanly without protocol mismatch
        val extraDirectives = buildList {
            when (state.socketBufferPreset) {
                SOCKET_BUFFER_256KB -> {
                    add("sndbuf 262144")
                    add("rcvbuf 262144")
                }
                SOCKET_BUFFER_512KB -> {
                    add("sndbuf 524288")
                    add("rcvbuf 524288")
                }
                SOCKET_BUFFER_1MB -> {
                    add("sndbuf 1048576")
                    add("rcvbuf 1048576")
                }
            }
            if (useUdp) {
                if (state.udpFragment > 0) {
                    // Strip any profile-level fragment option from <connection> blocks to avoid duplicates
                    profile.mConnections?.forEach { conn ->
                        if (conn != null && !conn.mCustomConfiguration.isNullOrBlank()) {
                            conn.mCustomConfiguration = conn.mCustomConfiguration
                                .lineSequence()
                                .filterNot { line ->
                                    val trimmed = line.trim().lowercase(Locale.ROOT)
                                    trimmed == "fragment" || trimmed.startsWith("fragment ")
                                }
                                .joinToString("\n")
                            conn.mUseCustomConfig = conn.mCustomConfiguration.isNotBlank()
                        }
                    }
                    add("fragment ${state.udpFragment}")
                }
                if (state.fastIo) {
                    add("fast-io")
                }
            } else {
                if (state.tcpNoDelay) {
                    add("tcp-nodelay")
                }
            }
            if (state.customDirectives.isNotBlank()) {
                state.customDirectives.lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.startsWith("#") }
                    .forEach { add(it) }
            }
        }

        if (extraDirectives.isNotEmpty()) {
            val baseCustom = profile.mCustomConfigOptions.orEmpty().trimEnd()
            val merged = if (baseCustom.isEmpty()) {
                extraDirectives.joinToString("\n")
            } else {
                baseCustom + "\n" + extraDirectives.joinToString("\n")
            }
            profile.mCustomConfigOptions = merged
            profile.mUseCustomConfig = true
        }
    }
}
