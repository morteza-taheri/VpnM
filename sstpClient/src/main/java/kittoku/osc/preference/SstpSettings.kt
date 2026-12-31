package kittoku.osc.preference

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import androidx.preference.PreferenceManager
import kittoku.osc.DEFAULT_MRU
import kittoku.osc.DEFAULT_MTU
import kittoku.osc.MAX_MRU
import kittoku.osc.MAX_MTU
import kittoku.osc.MIN_MRU
import kittoku.osc.MIN_MTU
import kittoku.osc.preference.accessor.getBooleanPrefValue
import kittoku.osc.preference.accessor.getIntPrefValue
import kittoku.osc.preference.accessor.getSetPrefValue
import kittoku.osc.preference.accessor.getStringPrefValue
import kittoku.osc.preference.accessor.getURIPrefValue
import kittoku.osc.preference.accessor.setBooleanPrefValue
import kittoku.osc.preference.accessor.setIntPrefValue
import kittoku.osc.preference.accessor.setSetPrefValue
import kittoku.osc.preference.accessor.setStringPrefValue
import kittoku.osc.preference.accessor.setURIPrefValue
import javax.net.ssl.SSLContext

/**
 * Snapshot of all user-configurable MS-SSTP protocol options backed by
 * [OscPrefKey] entries in default [SharedPreferences].
 */
data class SstpSettingsState(
    val mtu: Int = DEFAULT_MTU,
    val mru: Int = DEFAULT_MRU,
    val tcpNoDelay: Boolean = true,
    val ipv4Enabled: Boolean = true,
    val ipv6Enabled: Boolean = false,
    val requestStaticIpv4: Boolean = false,
    val staticIpv4Address: String = "",
    val requestDnsFromServer: Boolean = true,
    val sslVerify: Boolean = true,
    val sslVersion: String = "DEFAULT",
    val useCustomSni: Boolean = false,
    val customSni: String = "",
    val selectSuites: Boolean = false,
    val selectedSuites: Set<String> = emptySet(),
    val specifyCertDir: Boolean = false,
    val certDirUri: Uri? = null,
    val authProtocols: Set<String> = setOf(AUTH_PROTOCOl_PAP, AUTH_PROTOCOL_MSCHAPv2),
    val authTimeoutSec: Int = 3,
    val useProxy: Boolean = false,
    val proxyHostname: String = "",
    val proxyPort: Int = 8080,
    val proxyUsername: String = "",
    val proxyPassword: String = "",
    val connectTimeoutSec: Int = 10,
    val echoIntervalSec: Int = 20,
    val reconnectionEnabled: Boolean = false,
    val reconnectionCount: Int = 3,
    val reconnectionIntervalSec: Int = 10,
    val addDefaultRoute: Boolean = true,
    val routePrivateAddresses: Boolean = false,
    val addCustomRoutes: Boolean = false,
    val customRoutes: String = "",
    val saveLog: Boolean = false,
    val logDirUri: Uri? = null,
)

/**
 * Public typed facade over `sstpClient`'s internal [OscPrefKey] preference
 * accessors so `:app` never has to guess `String` vs `Int` storage formats.
 */
object SstpSettings {
    const val DEFAULT_MTU_VALUE: Int = DEFAULT_MTU
    const val DEFAULT_MRU_VALUE: Int = DEFAULT_MRU
    const val DEFAULT_CONNECT_TIMEOUT_SEC: Int = 10
    const val DEFAULT_ECHO_INTERVAL_SEC: Int = 20
    const val DEFAULT_AUTH_TIMEOUT_SEC: Int = 3
    const val DEFAULT_RECONNECT_COUNT: Int = 3
    const val DEFAULT_RECONNECT_INTERVAL_SEC: Int = 10

    val MTU_OPTIONS: List<Int> = listOf(1280, 1360, 1400, 1420, 1500)
    val MRU_OPTIONS: List<Int> = listOf(1280, 1360, 1400, 1420, 1500)
    val CONNECT_TIMEOUT_OPTIONS: List<Int> = listOf(5, 10, 15, 20, 30)
    val ECHO_INTERVAL_OPTIONS: List<Int> = listOf(10, 20, 30, 45, 60)
    val AUTH_TIMEOUT_OPTIONS: List<Int> = listOf(3, 5, 10, 15, 30)
    val RECONNECT_COUNT_OPTIONS: List<Int> = listOf(1, 3, 5, 10)
    val RECONNECT_INTERVAL_OPTIONS: List<Int> = listOf(5, 10, 15, 30, 60)
    val AUTH_PROTOCOL_OPTIONS: List<String> = listOf(
        AUTH_PROTOCOl_PAP,
        AUTH_PROTOCOL_MSCHAPv2,
        AUTH_PROTOCOL_EAP_MSCHAPv2,
    )

    private fun prefs(context: Context): SharedPreferences =
        PreferenceManager.getDefaultSharedPreferences(context)

    fun load(context: Context): SstpSettingsState = load(prefs(context))

    internal fun load(p: SharedPreferences): SstpSettingsState = SstpSettingsState(
        mtu = getIntPrefValue(OscPrefKey.PPP_MTU, p).coerceIn(MIN_MTU, MAX_MTU),
        mru = getIntPrefValue(OscPrefKey.PPP_MRU, p).coerceIn(MIN_MRU, MAX_MRU),
        tcpNoDelay = getBooleanPrefValue(OscPrefKey.SSL_TCP_NODELAY, p),
        ipv4Enabled = getBooleanPrefValue(OscPrefKey.PPP_IPv4_ENABLED, p),
        ipv6Enabled = getBooleanPrefValue(OscPrefKey.PPP_IPv6_ENABLED, p),
        requestStaticIpv4 = getBooleanPrefValue(OscPrefKey.PPP_DO_REQUEST_STATIC_IPv4_ADDRESS, p),
        staticIpv4Address = getStringPrefValue(OscPrefKey.PPP_STATIC_IPv4_ADDRESS, p),
        requestDnsFromServer = getBooleanPrefValue(OscPrefKey.DNS_DO_REQUEST_ADDRESS, p),
        sslVerify = getBooleanPrefValue(OscPrefKey.SSL_DO_VERIFY, p),
        sslVersion = getStringPrefValue(OscPrefKey.SSL_VERSION, p).ifBlank { "DEFAULT" },
        useCustomSni = getBooleanPrefValue(OscPrefKey.SSL_DO_USE_CUSTOM_SNI, p),
        customSni = getStringPrefValue(OscPrefKey.SSL_CUSTOM_SNI, p),
        selectSuites = getBooleanPrefValue(OscPrefKey.SSL_DO_SELECT_SUITES, p),
        selectedSuites = getSetPrefValue(OscPrefKey.SSL_SUITES, p),
        specifyCertDir = getBooleanPrefValue(OscPrefKey.SSL_DO_SPECIFY_CERT, p),
        certDirUri = getURIPrefValue(OscPrefKey.SSL_CERT_DIR, p),
        authProtocols = getSetPrefValue(OscPrefKey.PPP_AUTH_PROTOCOLS, p),
        authTimeoutSec = getIntPrefValue(OscPrefKey.PPP_AUTH_TIMEOUT, p).coerceIn(1, 60),
        useProxy = getBooleanPrefValue(OscPrefKey.PROXY_DO_USE_PROXY, p),
        proxyHostname = getStringPrefValue(OscPrefKey.PROXY_HOSTNAME, p),
        proxyPort = getIntPrefValue(OscPrefKey.PROXY_PORT, p).coerceIn(1, 65535),
        proxyUsername = getStringPrefValue(OscPrefKey.PROXY_USERNAME, p),
        proxyPassword = getStringPrefValue(OscPrefKey.PROXY_PASSWORD, p),
        connectTimeoutSec = getIntPrefValue(OscPrefKey.SSL_CONNECT_TIMEOUT_SEC, p).coerceIn(5, 60),
        echoIntervalSec = getIntPrefValue(OscPrefKey.PPP_ECHO_INTERVAL_SEC, p).coerceIn(10, 120),
        reconnectionEnabled = getBooleanPrefValue(OscPrefKey.RECONNECTION_ENABLED, p),
        reconnectionCount = getIntPrefValue(OscPrefKey.RECONNECTION_COUNT, p).coerceIn(1, 20),
        reconnectionIntervalSec = getIntPrefValue(OscPrefKey.RECONNECTION_INTERVAL, p).coerceIn(1, 120),
        addDefaultRoute = getBooleanPrefValue(OscPrefKey.ROUTE_DO_ADD_DEFAULT_ROUTE, p),
        routePrivateAddresses = getBooleanPrefValue(OscPrefKey.ROUTE_DO_ROUTE_PRIVATE_ADDRESSES, p),
        addCustomRoutes = getBooleanPrefValue(OscPrefKey.ROUTE_DO_ADD_CUSTOM_ROUTES, p),
        customRoutes = getStringPrefValue(OscPrefKey.ROUTE_CUSTOM_ROUTES, p),
        saveLog = getBooleanPrefValue(OscPrefKey.LOG_DO_SAVE_LOG, p),
        logDirUri = getURIPrefValue(OscPrefKey.LOG_DIR, p),
    )

    fun getSupportedSslVersions(): List<String> = runCatching {
        val tls = SSLContext.getDefault().supportedSSLParameters.protocols
            .filter { it.startsWith("TLS") && it != "TLSv1" && it != "TLSv1.1" }
            .sortedDescending()
        listOf("DEFAULT") + tls.ifEmpty { listOf("TLSv1.3", "TLSv1.2") }
    }.getOrDefault(listOf("DEFAULT", "TLSv1.3", "TLSv1.2"))

    fun getSupportedCipherSuites(): List<String> = runCatching {
        SSLContext.getDefault().supportedSSLParameters.cipherSuites
            .filter { it.startsWith("TLS_") }
            .sorted()
    }.getOrDefault(emptyList())

    fun setMtu(context: Context, value: Int) {
        setIntPrefValue(value.coerceIn(MIN_MTU, MAX_MTU), OscPrefKey.PPP_MTU, prefs(context))
    }

    fun setMru(context: Context, value: Int) {
        setIntPrefValue(value.coerceIn(MIN_MRU, MAX_MRU), OscPrefKey.PPP_MRU, prefs(context))
    }

    fun setTcpNoDelay(context: Context, enabled: Boolean) {
        setBooleanPrefValue(enabled, OscPrefKey.SSL_TCP_NODELAY, prefs(context))
    }

    fun setIpv4Enabled(context: Context, enabled: Boolean) {
        val p = prefs(context)
        if (!enabled && !getBooleanPrefValue(OscPrefKey.PPP_IPv6_ENABLED, p)) {
            setBooleanPrefValue(true, OscPrefKey.PPP_IPv6_ENABLED, p)
        }
        setBooleanPrefValue(enabled, OscPrefKey.PPP_IPv4_ENABLED, p)
    }

    fun setIpv6Enabled(context: Context, enabled: Boolean) {
        val p = prefs(context)
        if (!enabled && !getBooleanPrefValue(OscPrefKey.PPP_IPv4_ENABLED, p)) {
            setBooleanPrefValue(true, OscPrefKey.PPP_IPv4_ENABLED, p)
        }
        setBooleanPrefValue(enabled, OscPrefKey.PPP_IPv6_ENABLED, p)
    }

    fun setStaticIpv4(context: Context, enabled: Boolean, address: String) {
        val p = prefs(context)
        val trimmed = address.trim()
        if (enabled && trimmed.isEmpty()) {
            setBooleanPrefValue(false, OscPrefKey.PPP_DO_REQUEST_STATIC_IPv4_ADDRESS, p)
        } else {
            setBooleanPrefValue(enabled, OscPrefKey.PPP_DO_REQUEST_STATIC_IPv4_ADDRESS, p)
            setStringPrefValue(trimmed, OscPrefKey.PPP_STATIC_IPv4_ADDRESS, p)
        }
    }

    fun setRequestDnsFromServer(context: Context, enabled: Boolean) {
        setBooleanPrefValue(enabled, OscPrefKey.DNS_DO_REQUEST_ADDRESS, prefs(context))
    }

    fun setSslVerify(context: Context, enabled: Boolean) {
        setBooleanPrefValue(enabled, OscPrefKey.SSL_DO_VERIFY, prefs(context))
    }

    fun setSslVersion(context: Context, version: String) {
        val p = prefs(context)
        val normalized = version.ifBlank { "DEFAULT" }
        setStringPrefValue(normalized, OscPrefKey.SSL_VERSION, p)
        if (normalized == "DEFAULT" && getBooleanPrefValue(OscPrefKey.SSL_DO_SPECIFY_CERT, p)) {
            setBooleanPrefValue(false, OscPrefKey.SSL_DO_SPECIFY_CERT, p)
        }
    }

    fun setCustomSni(context: Context, enabled: Boolean, hostname: String) {
        val p = prefs(context)
        val trimmed = hostname.trim()
        if (enabled && (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || trimmed.isEmpty())) {
            setBooleanPrefValue(false, OscPrefKey.SSL_DO_USE_CUSTOM_SNI, p)
        } else {
            setBooleanPrefValue(enabled, OscPrefKey.SSL_DO_USE_CUSTOM_SNI, p)
            setStringPrefValue(trimmed, OscPrefKey.SSL_CUSTOM_SNI, p)
        }
    }

    fun setCipherSuites(context: Context, enabled: Boolean, suites: Set<String>) {
        val p = prefs(context)
        if (enabled && suites.isEmpty()) {
            setBooleanPrefValue(false, OscPrefKey.SSL_DO_SELECT_SUITES, p)
        } else {
            setBooleanPrefValue(enabled, OscPrefKey.SSL_DO_SELECT_SUITES, p)
            setSetPrefValue(suites, OscPrefKey.SSL_SUITES, p)
        }
    }

    fun setCertDirectory(context: Context, enabled: Boolean, uri: Uri?) {
        val p = prefs(context)
        if (enabled && uri == null) {
            setBooleanPrefValue(false, OscPrefKey.SSL_DO_SPECIFY_CERT, p)
        } else {
            setURIPrefValue(uri, OscPrefKey.SSL_CERT_DIR, p)
            setBooleanPrefValue(enabled, OscPrefKey.SSL_DO_SPECIFY_CERT, p)
            if (enabled && getStringPrefValue(OscPrefKey.SSL_VERSION, p) == "DEFAULT") {
                val explicitVersion = getSupportedSslVersions().firstOrNull { it != "DEFAULT" } ?: "TLSv1.3"
                setStringPrefValue(explicitVersion, OscPrefKey.SSL_VERSION, p)
            }
        }
    }

    fun setAuthProtocols(context: Context, protocols: Set<String>) {
        val sanitized = protocols.filter { it in AUTH_PROTOCOL_OPTIONS }.toSet()
        if (sanitized.isEmpty()) return
        setSetPrefValue(sanitized, OscPrefKey.PPP_AUTH_PROTOCOLS, prefs(context))
    }

    fun setAuthTimeoutSec(context: Context, seconds: Int) {
        setIntPrefValue(seconds.coerceIn(1, 60), OscPrefKey.PPP_AUTH_TIMEOUT, prefs(context))
    }

    fun setProxyConfig(
        context: Context,
        enabled: Boolean,
        hostname: String,
        port: Int,
        username: String,
        password: String,
    ) {
        val p = prefs(context)
        val trimmedHost = hostname.trim()
        val validHost = trimmedHost.isNotEmpty() && isValidHostname(trimmedHost)
        val validPort = port in 1..65535
        setStringPrefValue(trimmedHost, OscPrefKey.PROXY_HOSTNAME, p)
        setIntPrefValue(if (validPort) port else 8080, OscPrefKey.PROXY_PORT, p)
        setStringPrefValue(username, OscPrefKey.PROXY_USERNAME, p)
        setStringPrefValue(password, OscPrefKey.PROXY_PASSWORD, p)
        setBooleanPrefValue(enabled && validHost && validPort, OscPrefKey.PROXY_DO_USE_PROXY, p)
    }

    fun setConnectTimeoutSec(context: Context, seconds: Int) {
        setIntPrefValue(seconds.coerceIn(5, 60), OscPrefKey.SSL_CONNECT_TIMEOUT_SEC, prefs(context))
    }

    fun setEchoIntervalSec(context: Context, seconds: Int) {
        setIntPrefValue(seconds.coerceIn(10, 120), OscPrefKey.PPP_ECHO_INTERVAL_SEC, prefs(context))
    }

    fun setReconnectionEnabled(context: Context, enabled: Boolean) {
        setBooleanPrefValue(enabled, OscPrefKey.RECONNECTION_ENABLED, prefs(context))
    }

    fun setReconnectionCount(context: Context, count: Int) {
        setIntPrefValue(count.coerceIn(1, 20), OscPrefKey.RECONNECTION_COUNT, prefs(context))
    }

    fun setReconnectionIntervalSec(context: Context, seconds: Int) {
        setIntPrefValue(seconds.coerceIn(1, 120), OscPrefKey.RECONNECTION_INTERVAL, prefs(context))
    }

    fun setAddDefaultRoute(context: Context, enabled: Boolean) {
        setBooleanPrefValue(enabled, OscPrefKey.ROUTE_DO_ADD_DEFAULT_ROUTE, prefs(context))
    }

    fun setRoutePrivateAddresses(context: Context, enabled: Boolean) {
        setBooleanPrefValue(enabled, OscPrefKey.ROUTE_DO_ROUTE_PRIVATE_ADDRESSES, prefs(context))
    }

    fun setCustomRoutes(context: Context, enabled: Boolean, routes: String) {
        val p = prefs(context)
        setStringPrefValue(routes.trim(), OscPrefKey.ROUTE_CUSTOM_ROUTES, p)
        setBooleanPrefValue(enabled, OscPrefKey.ROUTE_DO_ADD_CUSTOM_ROUTES, p)
    }

    fun setSaveLog(context: Context, enabled: Boolean, uri: Uri?) {
        val p = prefs(context)
        if (enabled && uri == null) {
            setBooleanPrefValue(false, OscPrefKey.LOG_DO_SAVE_LOG, p)
        } else {
            setURIPrefValue(uri, OscPrefKey.LOG_DIR, p)
            setBooleanPrefValue(enabled, OscPrefKey.LOG_DO_SAVE_LOG, p)
        }
    }

    fun isValidProxyHost(host: String): Boolean = isValidHostname(host.trim())

    /**
     * Resets all SSTP user-tunable settings to recommended defaults while
     * keeping TLS verification enabled (`SSL_DO_VERIFY = true`) and
     * preserving global DNS, app exclusions, and per-server runtime fields.
     */
    fun resetDefaults(context: Context): SstpSettingsState {
        val p = prefs(context)
        setIntPrefValue(DEFAULT_MTU, OscPrefKey.PPP_MTU, p)
        setIntPrefValue(DEFAULT_MRU, OscPrefKey.PPP_MRU, p)
        setBooleanPrefValue(true, OscPrefKey.SSL_TCP_NODELAY, p)
        setBooleanPrefValue(true, OscPrefKey.PPP_IPv4_ENABLED, p)
        setBooleanPrefValue(false, OscPrefKey.PPP_IPv6_ENABLED, p)
        setBooleanPrefValue(false, OscPrefKey.PPP_DO_REQUEST_STATIC_IPv4_ADDRESS, p)
        setStringPrefValue("", OscPrefKey.PPP_STATIC_IPv4_ADDRESS, p)
        setBooleanPrefValue(true, OscPrefKey.DNS_DO_REQUEST_ADDRESS, p)

        setBooleanPrefValue(true, OscPrefKey.SSL_DO_VERIFY, p)
        setStringPrefValue("DEFAULT", OscPrefKey.SSL_VERSION, p)
        setBooleanPrefValue(false, OscPrefKey.SSL_DO_USE_CUSTOM_SNI, p)
        setStringPrefValue("", OscPrefKey.SSL_CUSTOM_SNI, p)
        setBooleanPrefValue(false, OscPrefKey.SSL_DO_SELECT_SUITES, p)
        setSetPrefValue(emptySet(), OscPrefKey.SSL_SUITES, p)
        setBooleanPrefValue(false, OscPrefKey.SSL_DO_SPECIFY_CERT, p)
        setURIPrefValue(null, OscPrefKey.SSL_CERT_DIR, p)

        setSetPrefValue(setOf(AUTH_PROTOCOl_PAP, AUTH_PROTOCOL_MSCHAPv2), OscPrefKey.PPP_AUTH_PROTOCOLS, p)
        setIntPrefValue(DEFAULT_AUTH_TIMEOUT_SEC, OscPrefKey.PPP_AUTH_TIMEOUT, p)
        setBooleanPrefValue(false, OscPrefKey.PROXY_DO_USE_PROXY, p)
        setStringPrefValue("", OscPrefKey.PROXY_HOSTNAME, p)
        setIntPrefValue(8080, OscPrefKey.PROXY_PORT, p)
        setStringPrefValue("", OscPrefKey.PROXY_USERNAME, p)
        setStringPrefValue("", OscPrefKey.PROXY_PASSWORD, p)

        setIntPrefValue(DEFAULT_CONNECT_TIMEOUT_SEC, OscPrefKey.SSL_CONNECT_TIMEOUT_SEC, p)
        setIntPrefValue(DEFAULT_ECHO_INTERVAL_SEC, OscPrefKey.PPP_ECHO_INTERVAL_SEC, p)
        setBooleanPrefValue(false, OscPrefKey.RECONNECTION_ENABLED, p)
        setIntPrefValue(DEFAULT_RECONNECT_COUNT, OscPrefKey.RECONNECTION_COUNT, p)
        setIntPrefValue(DEFAULT_RECONNECT_INTERVAL_SEC, OscPrefKey.RECONNECTION_INTERVAL, p)

        setBooleanPrefValue(true, OscPrefKey.ROUTE_DO_ADD_DEFAULT_ROUTE, p)
        setBooleanPrefValue(false, OscPrefKey.ROUTE_DO_ROUTE_PRIVATE_ADDRESSES, p)
        setBooleanPrefValue(false, OscPrefKey.ROUTE_DO_ADD_CUSTOM_ROUTES, p)
        setStringPrefValue("", OscPrefKey.ROUTE_CUSTOM_ROUTES, p)

        setBooleanPrefValue(false, OscPrefKey.LOG_DO_SAVE_LOG, p)
        setURIPrefValue(null, OscPrefKey.LOG_DIR, p)
        return load(p)
    }
}
