package vn.unlimit.vpngate.ui.screens.status

import java.util.Locale

/**
 * Prevents the Status report from combining a live tunnel with metadata belonging
 * to a different, merely last-selected server.
 *
 * A live endpoint may be represented by either its hostname or its resolved IP.
 * When the tracker has not published endpoint identity (legacy/manual callbacks),
 * the persisted last-server record remains the only available metadata source.
 */
internal object StatusServerIdentity {
    fun matches(
        liveHost: String?,
        liveIp: String?,
        savedHost: String?,
        savedCalculatedHost: String?,
        savedIp: String?,
    ): Boolean {
        val live = setOfNotNull(normalize(liveHost), normalize(liveIp))
        if (live.isEmpty()) return true

        val saved = setOfNotNull(
            normalize(savedHost),
            normalize(savedCalculatedHost),
            normalize(savedIp),
        )
        return live.any(saved::contains)
    }

    private fun normalize(value: String?): String? =
        value?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
}
