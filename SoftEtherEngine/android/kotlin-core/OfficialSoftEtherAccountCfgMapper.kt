package vn.unlimit.softether.engine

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
        require(input.hostname.isNotBlank()) { "Server hostname is required" }
        require(input.hostname == input.hostname.trim()) { "Server hostname must not contain surrounding whitespace" }
        require(input.port in 1..65535) { "Server port must be between 1 and 65535" }
        require(input.hubName.isNotBlank()) { "Virtual hub is required" }
        require(input.hubName == input.hubName.trim()) { "Virtual hub must not contain surrounding whitespace" }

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

        if (input.ipv4Mode == OfficialAccountIpv4Mode.STATIC) {
            require(input.staticIpv4Address.isNotBlank()) { "Static IPv4 address is required" }
            require(input.staticIpv4Mask.isNotBlank()) { "Static IPv4 mask is required" }
        }
        if (input.ipv6Mode == OfficialAccountIpv6Mode.STATIC) {
            require(input.staticIpv6Address.isNotBlank()) { "Static IPv6 address is required" }
            require(input.staticIpv6PrefixLength in 1..128) { "Static IPv6 prefix must be between 1 and 128" }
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
}
