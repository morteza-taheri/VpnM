package vn.unlimit.vpngate.data.remote

/**
 * Independently hosted mirrors for the app-published emergency CSV.
 *
 * Keep this allowlist narrow: only the exact built-in GitHub URL is eligible
 * for automatic host switching. User-configured URLs remain confined to
 * their own authority and are never rewritten.
 */
internal object EmergencySourceFallbacks {
    const val DEFAULT_GITHUB_URL =
        "https://raw.githubusercontent.com/morteza-taheri/VpnM/main/Servers.csv"

    const val DEFAULT_JSDELIVR_URL =
        "https://cdn.jsdelivr.net/gh/morteza-taheri/VpnM@main/Servers.csv"

    fun candidates(configuredUrl: String): List<String> {
        val normalized = configuredUrl.trim()
        return if (normalized == DEFAULT_GITHUB_URL) {
            listOf(DEFAULT_GITHUB_URL, DEFAULT_JSDELIVR_URL)
        } else {
            listOf(normalized)
        }
    }
}
