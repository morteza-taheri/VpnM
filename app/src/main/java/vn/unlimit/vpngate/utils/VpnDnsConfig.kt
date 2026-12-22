package vn.unlimit.vpngate.utils

/**
 * One DNS policy shared by manual and Auto Mode connection preparation.
 *
 * A disabled custom-DNS switch always selects the app default, even when old
 * custom addresses remain stored. When enabled, each blank/missing address
 * independently falls back to the corresponding default so a malformed or
 * partially saved preference can never install an empty DNS server.
 */
internal object VpnDnsConfig {
    data class Servers(
        val primary: String,
        val secondary: String,
    )

    fun resolve(
        useCustomDns: Boolean,
        customPrimary: String?,
        customSecondary: String?,
    ): Servers {
        if (!useCustomDns) {
            return Servers(DnsPresets.DEFAULT.primary, DnsPresets.DEFAULT.secondary)
        }
        return Servers(
            primary = customPrimary?.takeIf { it.isNotBlank() } ?: DnsPresets.DEFAULT.primary,
            secondary = customSecondary?.takeIf { it.isNotBlank() } ?: DnsPresets.DEFAULT.secondary,
        )
    }
}
