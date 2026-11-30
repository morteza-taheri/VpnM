package vn.unlimit.routing

/**
 * Strict parser for newline-delimited CIDR feeds.
 *
 * Comment and blank lines are ignored. Every data line must be a numeric CIDR
 * of the requested address family; one malformed or cross-family entry rejects
 * the complete feed so callers can retain their last-known-good snapshot.
 */
object CidrListParser {
    fun parse(
        text: String,
        ipv4: Boolean,
        minEntries: Int = 1,
        maxEntries: Int = 4096
    ): List<IpCidr> {
        require(minEntries >= 0) { "minEntries must not be negative" }
        require(maxEntries > 0 && minEntries <= maxEntries) { "Invalid entry bounds" }

        val result = LinkedHashSet<IpCidr>()
        text.lineSequence().forEachIndexed { index, raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            val cidr = IpCidr.parse(line)
                ?: throw IllegalArgumentException("Invalid CIDR at line ${index + 1}")
            if (!line.contains('/')) {
                throw IllegalArgumentException("CIDR prefix is required at line ${index + 1}")
            }
            if (cidr.isIpv4 != ipv4) {
                throw IllegalArgumentException("Wrong address family at line ${index + 1}")
            }
            result += cidr
            if (result.size > maxEntries) {
                throw IllegalArgumentException("CIDR feed exceeds $maxEntries entries")
            }
        }
        if (result.size < minEntries) {
            throw IllegalArgumentException("CIDR feed contains fewer than $minEntries entries")
        }
        return result.toList()
    }
}
