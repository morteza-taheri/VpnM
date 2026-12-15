package kittoku.osc.preference

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.widget.Toast
import kittoku.osc.MAX_MRU
import kittoku.osc.MAX_MTU
import kittoku.osc.MIN_MRU
import kittoku.osc.MIN_MTU
import kittoku.osc.preference.accessor.getBooleanPrefValue
import kittoku.osc.preference.accessor.getIntPrefValue
import kittoku.osc.preference.accessor.getSetPrefValue
import kittoku.osc.preference.accessor.getStringPrefValue
import kittoku.osc.preference.accessor.getURIPrefValue
import kittoku.osc.unit.ppp.auth.isValidPapFieldLength


/**
 * SEC-F15: the hostname fields are interpolated verbatim into an HTTP
 * `Host:` header and a proxy `CONNECT` request line. Reject control
 * characters, whitespace and delimiters so an imported/preference value
 * cannot inject a header or a second request line.
 */
private val SAFE_HOST_RE = Regex("^[A-Za-z0-9.-]+$")

internal fun isValidHostname(value: String): Boolean {
    if (value.isEmpty() || value.length > 253) return false
    if (!SAFE_HOST_RE.matches(value)) return false
    if (value.startsWith('.') || value.endsWith('.')) return false

    // Validate DNS label boundaries as well as the overall header-safe syntax.
    // This rejects empty labels, labels over 63 octets, and leading/trailing
    // hyphens that are not valid host labels.
    return value.split('.').all { label ->
        label.isNotEmpty() &&
            label.length <= 63 &&
            label.first().isLetterOrDigit() &&
            label.last().isLetterOrDigit()
    }
}

internal const val MIN_IPV6_LINK_MTU = 1280

internal fun isValidPppMtu(mtu: Int, ipv6Enabled: Boolean): Boolean =
    mtu in MIN_MTU..MAX_MTU && (!ipv6Enabled || mtu >= MIN_IPV6_LINK_MTU)

internal fun isValidPapCredentials(username: String, password: String): Boolean =
    isValidPapFieldLength(username.toByteArray(Charsets.US_ASCII).size) &&
        isValidPapFieldLength(password.toByteArray(Charsets.US_ASCII).size)

internal fun toastInvalidSetting(message: String, context: Context) {
    Toast.makeText(context, "INVALID SETTING: $message", Toast.LENGTH_LONG).show()
}

internal fun checkPreferences(prefs: SharedPreferences): String? {
    getStringPrefValue(OscPrefKey.HOME_HOSTNAME, prefs).also {
        if (it.isEmpty()) return "Hostname is missing"
        if (!isValidHostname(it)) return "Hostname contains invalid characters"
    }

    getIntPrefValue(OscPrefKey.SSL_PORT, prefs).also {
        if (it !in 1..65535) return "The given port is out of 1-65535"
    }

    val doSpecifyCerts = getBooleanPrefValue(OscPrefKey.SSL_DO_SPECIFY_CERT, prefs)
    val version = getStringPrefValue(OscPrefKey.SSL_VERSION, prefs)
    val certDir = getURIPrefValue(OscPrefKey.SSL_CERT_DIR, prefs)
    if (doSpecifyCerts && version == "DEFAULT") return "Specifying trusted certificates needs SSL version to be specified"

    if (doSpecifyCerts && certDir == null) return "No certificates directory was selected"

    val doSelectSuites = getBooleanPrefValue(OscPrefKey.SSL_DO_SELECT_SUITES, prefs)
    val suites = getSetPrefValue(OscPrefKey.SSL_SUITES, prefs)
    if (doSelectSuites && suites.isEmpty()) return "No cipher suite was selected"

    val doUseCustomSNI = getBooleanPrefValue(OscPrefKey.SSL_DO_USE_CUSTOM_SNI, prefs)
    val isAPILevelLacked = Build.VERSION.SDK_INT < Build.VERSION_CODES.N
    val customSNIHostname = getStringPrefValue(OscPrefKey.SSL_CUSTOM_SNI, prefs)
    if (doUseCustomSNI && isAPILevelLacked) return "Custom SNI needs 24 or higher API level"
    if (doUseCustomSNI && customSNIHostname.isEmpty()) return "Custom SNI Hostname must not be blank"

    if (getBooleanPrefValue(OscPrefKey.PROXY_DO_USE_PROXY, prefs)) {
        // SEC-F15: this used to re-check HOME_HOSTNAME, leaving the actual
        // proxy host completely unvalidated before it reached CONNECT.
        getStringPrefValue(OscPrefKey.PROXY_HOSTNAME, prefs).also {
            if (it.isEmpty()) return "Proxy server hostname is missing"
            if (!isValidHostname(it)) return "Proxy server hostname contains invalid characters"
        }

        getIntPrefValue(OscPrefKey.PROXY_PORT, prefs).also {
            if (it !in 1..65535) return "The given proxy server port is out of 1-65535"
        }
    }

    getIntPrefValue(OscPrefKey.PPP_MRU, prefs).also {
        if (it !in MIN_MRU..MAX_MRU) return "The given MRU is out of $MIN_MRU-$MAX_MRU"
    }

    val isIPv6Enabled = getBooleanPrefValue(OscPrefKey.PPP_IPv6_ENABLED, prefs)
    getIntPrefValue(OscPrefKey.PPP_MTU, prefs).also {
        if (it !in MIN_MTU..MAX_MTU) return "The given MTU is out of $MIN_MTU-$MAX_MTU"
        if (!isValidPppMtu(it, isIPv6Enabled)) {
            return "IPv6 requires an MTU of at least $MIN_IPV6_LINK_MTU"
        }
    }

    val isIPv4Enabled = getBooleanPrefValue(OscPrefKey.PPP_IPv4_ENABLED, prefs)
    if (!isIPv4Enabled && !isIPv6Enabled) return "No network protocol was enabled"

    val isStaticIPv4Requested = getBooleanPrefValue(OscPrefKey.PPP_DO_REQUEST_STATIC_IPv4_ADDRESS, prefs)
    if (isIPv4Enabled && isStaticIPv4Requested) {
        getStringPrefValue(OscPrefKey.PPP_STATIC_IPv4_ADDRESS, prefs).also {
            if (it.isEmpty()) return "No static IPv4 address was given"
        }
    }

    val authProtocols = getSetPrefValue(OscPrefKey.PPP_AUTH_PROTOCOLS, prefs)
    if (authProtocols.isEmpty()) return "No authentication protocol was selected"
    if (AUTH_PROTOCOl_PAP in authProtocols) {
        val username = getStringPrefValue(OscPrefKey.HOME_USERNAME, prefs)
        val password = getStringPrefValue(OscPrefKey.HOME_PASSWORD, prefs)
        if (!isValidPapCredentials(username, password)) {
            return "PAP username and password must each be 255 bytes or fewer"
        }
    }

    getIntPrefValue(OscPrefKey.PPP_AUTH_TIMEOUT, prefs).also {
        if (it < 1) return "PPP authentication timeout period must be >=1 second"
    }

    val isCustomDNSServerUsed = getBooleanPrefValue(OscPrefKey.DNS_DO_USE_CUSTOM_SERVER, prefs)
    val isCustomAddressEmpty = getStringPrefValue(OscPrefKey.DNS_CUSTOM_ADDRESS, prefs).isEmpty()
    if (isCustomDNSServerUsed && isCustomAddressEmpty) {
        return "No custom DNS server address was given"
    }

    getIntPrefValue(OscPrefKey.RECONNECTION_COUNT, prefs).also {
        if (it < 1) return "Retry Count must be a positive integer"
    }

    val doSaveLog = getBooleanPrefValue(OscPrefKey.LOG_DO_SAVE_LOG, prefs)
    val logDir = getURIPrefValue(OscPrefKey.LOG_DIR, prefs)
    if (doSaveLog && logDir == null) return "No log directory was selected"


    return null
}
