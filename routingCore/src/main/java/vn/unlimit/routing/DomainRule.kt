package vn.unlimit.routing

import java.net.IDN
import java.util.Locale

/**
 * A normalized hostname rule. Suffix rules match the apex and its subdomains
 * on DNS-label boundaries (never arbitrary string suffixes).
 */
class DomainRule private constructor(
    val value: String,
    val match: Match
) {
    enum class Match { EXACT, SUFFIX }

    fun matches(hostname: String): Boolean {
        val host = normalizeHostname(hostname) ?: return false
        return when (match) {
            Match.EXACT -> host == value
            Match.SUFFIX -> host == value || host.endsWith(".$value")
        }
    }

    override fun equals(other: Any?): Boolean =
        other is DomainRule && value == other.value && match == other.match

    override fun hashCode(): Int = 31 * value.hashCode() + match.hashCode()

    override fun toString(): String = "${match.name.lowercase()}:$value"

    companion object {
        fun exact(hostname: String): DomainRule? =
            normalizeHostname(hostname)?.let { DomainRule(it, Match.EXACT) }

        fun suffix(domain: String): DomainRule? =
            normalizeHostname(domain.removePrefix("*."))?.let { DomainRule(it, Match.SUFFIX) }

        fun parse(line: String): DomainRule? {
            val candidate = line.trim()
            if (candidate.isEmpty() || candidate.startsWith("#")) return null
            return if (candidate.startsWith("*.")) suffix(candidate)
            else exact(candidate)
        }

        internal fun normalizeHostname(input: String): String? {
            val raw = input.trim().trimEnd('.').removePrefix(".")
            if (raw.isEmpty() || raw.length > 253 || raw.contains('/') ||
                raw.contains(':') || raw.any { it.isWhitespace() }
            ) return null

            return try {
                val ascii = IDN.toASCII(raw, IDN.USE_STD3_ASCII_RULES)
                    .lowercase(Locale.ROOT)
                if (ascii.length > 253) return null
                val labels = ascii.split('.')
                if (labels.any { label ->
                        label.isEmpty() || label.length > 63 ||
                            label.startsWith('-') || label.endsWith('-') ||
                            !label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
                    }
                ) null else ascii
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}
