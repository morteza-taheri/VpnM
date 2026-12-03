package vn.unlimit.routing

/**
 * Bounded, TTL-aware DNS observation cache for a future packet-level domain
 * router. This class deliberately does not install Android VPN routes.
 *
 * A packet router must still account for shared CDN addresses: an IP mapping
 * is evidence that a domain resolved to an address, not proof that every
 * connection to that address belongs to that domain.
 */
class DomainIpMappingCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxTtlSeconds: Long = DEFAULT_MAX_TTL_SECONDS,
) {
    data class Mapping(
        val domain: String,
        val address: String,
        val expiresAtMillis: Long,
    )

    private val mappings = LinkedHashMap<Pair<String, String>, Mapping>()

    init {
        require(maxEntries > 0)
        require(maxTtlSeconds > 0)
    }

    @Synchronized
    fun observe(
        response: DnsResponseParser.ParsedResponse,
        rules: Collection<DomainRule>,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        prune(nowMillis)
        // Record both matching and non-matching questions. If two observed
        // hostnames share an address, the packet router must not classify that
        // address as bypassable merely because one of the names matched.
        val observedQuestions = response.questions
            .mapNotNull { question -> DomainRule.exact(question)?.value }
            .distinct()
        if (observedQuestions.isEmpty()) return

        val cnameEdges = response.cnames.mapNotNull { (owner, target) ->
            val from = DomainRule.exact(owner)?.value ?: return@mapNotNull null
            val to = DomainRule.exact(target)?.value ?: return@mapNotNull null
            from to to
        }.toMap()

        val answersByOwner = response.addresses.groupBy { answer ->
            DomainRule.exact(answer.hostname)?.value
        }

        for (domain in observedQuestions) {
            val visited = HashSet<String>()
            var owner = domain
            var chainTtl = Long.MAX_VALUE
            while (visited.add(owner) && visited.size <= MAX_CNAME_DEPTH) {
                val answers = answersByOwner[owner].orEmpty()
                for (answer in answers) {
                    if (answer.ttlSeconds <= 0) continue
                    val ttl = minOf(answer.ttlSeconds, chainTtl, maxTtlSeconds)
                    val expiresAt = safeExpiry(nowMillis, ttl)
                    val address = normalizeAddress(answer.address) ?: continue
                    mappings[domain to address] = Mapping(domain, address, expiresAt)
                    trimToLimit()
                }
                val nextOwner = cnameEdges[owner] ?: break
                // A DNS mapping is valid only while every CNAME edge and the
                // final address answer remain valid.
                val edgeTtl = response.cnameTtls[owner]
                if (edgeTtl != null) {
                    if (edgeTtl <= 0) break
                    chainTtl = minOf(chainTtl, edgeTtl)
                }
                owner = nextOwner
            }
        }
    }

    @Synchronized
    fun domainsForAddress(address: String, nowMillis: Long = System.currentTimeMillis()): Set<String> {
        prune(nowMillis)
        val normalized = normalizeAddress(address) ?: return emptySet()
        return mappings.values.asSequence()
            .filter { it.address == normalized }
            .map { it.domain }
            .toSet()
    }

    /**
     * Returns true only when every currently observed hostname for this IP
     * matches an enabled domain rule. This reduces shared-CDN false bypasses,
     * but cannot prove that an unobserved hostname will not use the same IP.
     */
    @Synchronized
    fun isAddressSafeToBypass(
        address: String,
        rules: Collection<DomainRule>,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        if (rules.isEmpty()) return false
        val observedDomains = domainsForAddress(address, nowMillis)
        return observedDomains.isNotEmpty() &&
            observedDomains.all { domain -> rules.any { it.matches(domain) } }
    }

    @Synchronized
    fun snapshot(nowMillis: Long = System.currentTimeMillis()): List<Mapping> {
        prune(nowMillis)
        return mappings.values.toList()
    }

    @Synchronized
    fun clear() {
        mappings.clear()
    }

    private fun prune(nowMillis: Long) {
        val iterator = mappings.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.expiresAtMillis <= nowMillis) iterator.remove()
        }
    }

    private fun trimToLimit() {
        while (mappings.size > maxEntries) {
            val oldest = mappings.entries.iterator()
            if (!oldest.hasNext()) break
            oldest.next()
            oldest.remove()
        }
    }

    private fun safeExpiry(nowMillis: Long, ttlSeconds: Long): Long {
        val delta = ttlSeconds.coerceAtMost(Long.MAX_VALUE / 1000) * 1000
        return if (nowMillis > Long.MAX_VALUE - delta) Long.MAX_VALUE else nowMillis + delta
    }

    private fun normalizeAddress(value: String): String? = try {
        val address = java.net.InetAddress.getByName(value)
        // Reject hostnames: DNS answer records must contain numeric addresses.
        if (address.hostAddress.substringBefore('%') != value.substringBefore('%')) null
        else address.hostAddress.substringBefore('%').lowercase()
    } catch (_: Exception) {
        null
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 8192
        const val DEFAULT_MAX_TTL_SECONDS = 24 * 60 * 60L
        private const val MAX_CNAME_DEPTH = 8
    }
}
