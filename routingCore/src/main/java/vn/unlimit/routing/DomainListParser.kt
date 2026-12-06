package vn.unlimit.routing

/**
 * Parser for newline-delimited hostname feeds such as iran-hosted-domains.
 *
 * The parser deliberately accepts only one hostname per line. It does not
 * interpret URLs, hosts-file syntax, routing directives, or binary geosite
 * assets as text. Invalid non-comment entries fail the whole refresh.
 */
object DomainListParser {
    data class Result(
        val domains: List<String>,
        val ignoredCommentLines: Int,
        val duplicateLines: Int,
    )

    fun parse(
        content: String,
        minEntries: Int = DEFAULT_MIN_ENTRIES,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
    ): Result {
        require(minEntries >= 1) { "minEntries must be positive" }
        require(maxEntries >= minEntries) { "maxEntries must be >= minEntries" }
        require(content.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) {
            "Domain list exceeds size limit"
        }

        val domains = LinkedHashSet<String>()
        var comments = 0
        var duplicates = 0
        var dataLines = 0

        content.lineSequence().forEachIndexed { index, original ->
            val line = original.removePrefix("\uFEFF").trim()
            if (line.isEmpty()) return@forEachIndexed
            if (line.startsWith("#") || line.startsWith(";")) {
                comments++
                return@forEachIndexed
            }
            dataLines++
            require(dataLines <= maxEntries * 2) {
                "Domain list contains too many data lines"
            }
            val rule = DomainRule.exact(line)
                ?: throw IllegalArgumentException("Invalid domain entry at line ${index + 1}")
            val canonical = rule.value
            if (!domains.add(canonical)) duplicates++
            require(domains.size <= maxEntries) {
                "Domain list contains too many unique entries"
            }
        }

        require(domains.size >= minEntries) {
            "Domain list is unexpectedly small: ${domains.size} entries"
        }
        return Result(domains.toList().sorted(), comments, duplicates)
    }

    const val DEFAULT_MIN_ENTRIES = 1_000
    const val DEFAULT_MAX_ENTRIES = 200_000
    const val MAX_BYTES = 8 * 1024 * 1024
}
