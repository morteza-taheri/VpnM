package vn.unlimit.softether.engine

import java.net.Inet6Address
import java.net.InetAddress

/**
 * Authentication modes currently representable by VpnM's ConnectionConfig.
 * Certificate authentication is intentionally absent until VpnM can supply
 * and preserve the certificate/key material from an imported account CFG.
 */
internal enum class OfficialAccountAuthMethod {
    AUTO,
    ANONYMOUS,
    PASSWORD,
    PLAIN_PASSWORD
}

internal enum class OfficialAccountIpv4Mode(val cfgValue: String) {
    DHCP("dhcp"),
    STATIC("static")
}

internal enum class OfficialAccountIpv6Mode(val cfgValue: String) {
    ROUTER_ADVERTISEMENT("ra"),
    STATIC("static")
}

internal data class OfficialAccountCfgInput(
    val hostname: String,
    val port: Int,
    val hubName: String,
    val username: String,
    val password: String,
    val authMethod: OfficialAccountAuthMethod,
    /** Explicit policy: never inherit the upstream sample's default silently. */
    val checkServerCert: Boolean,
    val useEncrypt: Boolean = true,
    val useCompress: Boolean = false,
    val useIpv4: Boolean = true,
    val useIpv6: Boolean = false,
    val ipv4Mode: OfficialAccountIpv4Mode = OfficialAccountIpv4Mode.DHCP,
    val ipv6Mode: OfficialAccountIpv6Mode = OfficialAccountIpv6Mode.ROUTER_ADVERTISEMENT,
    val staticIpv4Address: String = "",
    val staticIpv4Mask: String = "",
    val staticIpv4Gateway: String = "",
    val staticIpv4Dns1: String = "",
    val staticIpv4Dns2: String = "",
    val staticIpv6Address: String = "",
    val staticIpv6PrefixLength: Int = 64,
    val staticIpv6Gateway: String = "",
    val staticIpv6Dns: String = ""
)

/**
 * Maps VpnM-owned endpoint/authentication settings into a default or imported
 * official SoftEther account CFG triple list.
 *
 * Password hashing/encryption and CFG serialization are injected because they
 * are implemented by the pinned Cedar/Mayaqua JNI bridge, not by this pure core.
 * Unknown triples are preserved. Duplicate instances of a field this mapper owns
 * are collapsed to one value so a stale duplicate cannot shadow the new setting.
 */
internal object OfficialSoftEtherAccountCfgMapper {
    private const val ACCOUNT = "AccountDatabase/Account0/"
    private const val CLIENT_OPTION = ACCOUNT + "ClientOption/"
    private const val CLIENT_AUTH = ACCOUNT + "ClientAuth/"
    private const val ANDROID_OPTIONS = ACCOUNT + "AndroidOptions/"

    fun compose(
        defaultTriples: Array<String>,
        input: OfficialAccountCfgInput,
        hashPassword: (username: String, password: String) -> String,
        encryptPassword: (password: String) -> String,
        composeCfg: (Array<String>) -> String
    ): String {
        require(defaultTriples.isNotEmpty() && defaultTriples.size % 3 == 0) {
            "Official default CFG must contain complete path/type/value triples"
        }
        validateEndpoint(input)

        val triples = defaultTriples.toMutableList()

        fun existing(path: String): List<String> =
            triples.indices.step(3).filter { triples[it] == path }.map { triples[it + 2] }

        // Do not silently turn a certificate profile into password/anonymous auth.
        val certificatePaths = listOf(
            CLIENT_AUTH + "ClientCert",
            CLIENT_AUTH + "ClientKey"
        )
        val hasCertificateMaterial = certificatePaths.any { path ->
            existing(path).any { it.isNotBlank() && it != "0" }
        }
        require(!hasCertificateMaterial) {
            "Certificate-authenticated account CFG cannot be represented by the current VpnM connection model"
        }

        validateStaticNetwork(input)

        fun set(path: String, type: String, value: String) {
            val indices = triples.indices.step(3).filter { triples[it] == path }
            if (indices.isEmpty()) {
                triples.addAll(listOf(path, type, value))
            } else {
                val first = indices.first()
                triples[first + 1] = type
                triples[first + 2] = value
                indices.drop(1).asReversed().forEach { index ->
                    repeat(3) { triples.removeAt(index) }
                }
            }
        }

        val authType = when (input.authMethod) {
            OfficialAccountAuthMethod.ANONYMOUS -> 0
            OfficialAccountAuthMethod.PASSWORD -> 1
            OfficialAccountAuthMethod.PLAIN_PASSWORD -> 2
            OfficialAccountAuthMethod.AUTO -> if (input.password.isEmpty()) 0 else 1
        }

        val hashedPassword: String
        val encryptedPassword: String
        when (authType) {
            0 -> {
                hashedPassword = "0"
                encryptedPassword = "0"
            }
            1 -> {
                require(input.username.isNotBlank()) { "Username is required for password authentication" }
                require(input.password.isNotEmpty()) { "Password is required for password authentication" }
                hashedPassword = hashPassword(input.username, input.password)
                require(hashedPassword.isNotBlank() && hashedPassword != "0") {
                    "Official password hashing failed"
                }
                encryptedPassword = "0"
            }
            2 -> {
                require(input.username.isNotBlank()) { "Username is required for plain-password authentication" }
                require(input.password.isNotEmpty()) { "Password is required for plain-password authentication" }
                encryptedPassword = encryptPassword(input.password)
                require(encryptedPassword.isNotBlank() && encryptedPassword != "0") {
                    "Official password encryption failed"
                }
                hashedPassword = "0"
            }
            else -> error("Unsupported authentication type")
        }

        set(CLIENT_OPTION + "Hostname", "string", input.hostname)
        set(CLIENT_OPTION + "Port", "uint", input.port.toString())
        set(CLIENT_OPTION + "HubName", "string", input.hubName)
        set(CLIENT_OPTION + "UseEncrypt", "bool", input.useEncrypt.toString())
        set(CLIENT_OPTION + "UseCompress", "bool", input.useCompress.toString())

        set(CLIENT_AUTH + "Username", "string", input.username)
        set(CLIENT_AUTH + "AuthType", "uint", authType.toString())
        set(CLIENT_AUTH + "HashedPassword", "byte", hashedPassword)
        set(CLIENT_AUTH + "EncryptedPassword", "byte", encryptedPassword)
        set(ACCOUNT + "CheckServerCert", "bool", input.checkServerCert.toString())

        set(ANDROID_OPTIONS + "UseIPv4", "bool", input.useIpv4.toString())
        set(ANDROID_OPTIONS + "UseIPv6", "bool", input.useIpv6.toString())
        set(ANDROID_OPTIONS + "IPv4Mode", "string", input.ipv4Mode.cfgValue)
        set(ANDROID_OPTIONS + "IPv6Mode", "string", input.ipv6Mode.cfgValue)
        set(ANDROID_OPTIONS + "StaticIp", "string", input.staticIpv4Address)
        set(ANDROID_OPTIONS + "StaticMask", "string", input.staticIpv4Mask)
        set(ANDROID_OPTIONS + "StaticGw", "string", input.staticIpv4Gateway)
        set(ANDROID_OPTIONS + "Dns1", "string", input.staticIpv4Dns1)
        set(ANDROID_OPTIONS + "Dns2", "string", input.staticIpv4Dns2)
        set(ANDROID_OPTIONS + "StaticIPv6", "string", input.staticIpv6Address)
        set(ANDROID_OPTIONS + "StaticMask6", "string", input.staticIpv6PrefixLength.toString())
        set(ANDROID_OPTIONS + "StaticGw6", "string", input.staticIpv6Gateway)
        set(ANDROID_OPTIONS + "StaticDns6", "string", input.staticIpv6Dns)

        return composeCfg(triples.toTypedArray()).also {
            require(it.isNotBlank()) { "Official CFG serialization returned an empty result" }
        }
    }

    private fun validateEndpoint(input: OfficialAccountCfgInput) {
        val host = input.hostname
        require(host.isNotBlank() && host == host.trim()) {
            "Server hostname is required and must not contain surrounding whitespace"
        }
        require(host.length <= 253 && host.none { it.isWhitespace() || it == '/' || it == '\\\\' }) {
            "Server hostname is malformed"
        }
        // A colon means the caller supplied an IPv6 literal; never pass it to DNS parsing.
        if (host.contains(':')) {
            require(isIpv6Literal(host)) { "Server IPv6 address is malformed" }
        } else if (host.all { it in '0'..'9' || it == '.' }) {
            // Numeric dotted input is an IP literal, never a DNS hostname fallback.
            require(isIpv4Literal(host)) { "Server IPv4 address is malformed" }
        } else {
            require(host.split('.').all { label ->
                label.isNotEmpty() && label.length <= 63 &&
                    label.first().isLetterOrDigit() && label.last().isLetterOrDigit() &&
                    label.all { it.isLetterOrDigit() || it == '-' }
            }) { "Server hostname is malformed" }
        }
        require(input.port in 1..65535) { "Server port must be between 1 and 65535" }
        require(input.hubName.isNotBlank() && input.hubName == input.hubName.trim()) {
            "Virtual hub is required and must not contain surrounding whitespace"
        }
        require(input.hubName.length <= 128 && input.hubName.none { it.isISOControl() }) {
            "Virtual hub name is malformed"
        }
    }

    private fun validateStaticNetwork(input: OfficialAccountCfgInput) {
        if (input.ipv4Mode == OfficialAccountIpv4Mode.STATIC) {
            require(input.useIpv4) { "Static IPv4 settings cannot be used while IPv4 is disabled" }
            require(isIpv4Literal(input.staticIpv4Address)) { "Static IPv4 address is malformed" }
            require(isIpv4Mask(input.staticIpv4Mask)) { "Static IPv4 mask must be a contiguous subnet mask" }
            requireOptionalIpv4(input.staticIpv4Gateway, "Static IPv4 gateway")
            requireOptionalIpv4(input.staticIpv4Dns1, "Primary IPv4 DNS")
            requireOptionalIpv4(input.staticIpv4Dns2, "Secondary IPv4 DNS")
        } else {
            requireOptionalIpv4(input.staticIpv4Gateway, "Static IPv4 gateway")
            requireOptionalIpv4(input.staticIpv4Dns1, "Primary IPv4 DNS")
            requireOptionalIpv4(input.staticIpv4Dns2, "Secondary IPv4 DNS")
        }

        if (input.ipv6Mode == OfficialAccountIpv6Mode.STATIC) {
            require(input.useIpv6) { "Static IPv6 settings cannot be used while IPv6 is disabled" }
            require(isIpv6Literal(input.staticIpv6Address)) { "Static IPv6 address is malformed" }
            require(input.staticIpv6PrefixLength in 0..128) {
                "Static IPv6 prefix must be between 0 and 128"
            }
            requireOptionalIpv6(input.staticIpv6Gateway, "Static IPv6 gateway")
            requireOptionalIpv6(input.staticIpv6Dns, "Static IPv6 DNS")
        } else {
            requireOptionalIpv6(input.staticIpv6Gateway, "Static IPv6 gateway")
            requireOptionalIpv6(input.staticIpv6Dns, "Static IPv6 DNS")
        }
    }

    private fun requireOptionalIpv4(value: String, label: String) {
        require(value.isEmpty() || isIpv4Literal(value)) { "$label must be a valid IPv4 literal" }
    }

    private fun requireOptionalIpv6(value: String, label: String) {
        require(value.isEmpty() || isIpv6Literal(value)) { "$label must be a valid IPv6 literal" }
    }

    private fun isIpv4Literal(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.isNotEmpty() && part.length <= 3 &&
                part.all { it in '0'..'9' } &&
                (part.length == 1 || part[0] != '0') &&
                part.toIntOrNull() in 0..255
        }
    }

    private fun isIpv4Mask(value: String): Boolean {
        if (!isIpv4Literal(value)) return false
        val bits = value.split('.').fold(0L) { acc, part ->
            (acc shl 8) or part.toLong()
        }
        val inverted = bits.inv() and 0xFFFF_FFFFL
        return (inverted and (inverted + 1)) == 0L
    }

    private fun isIpv6Literal(value: String): Boolean {
        if (value.isEmpty() || '%' in value || value.any { it !in "0123456789abcdefABCDEF:." }) {
            return false
        }
        return try {
            InetAddress.getByName(value) is Inet6Address
        } catch (_: Exception) {
            false
        }
    }
}
