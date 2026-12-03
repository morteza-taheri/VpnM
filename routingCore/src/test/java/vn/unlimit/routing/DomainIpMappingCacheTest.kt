package vn.unlimit.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DomainIpMappingCacheTest {
    @Test fun recordsMatchingQuestionThroughCnameChainAndHonorsTtl() {
        val cache = DomainIpMappingCache()
        val response = DnsResponseParser.ParsedResponse(
            questions = listOf("www.example.ir"),
            addresses = listOf(
                DnsResponseParser.AddressAnswer("edge.cdn.test", "203.0.113.10", 30),
            ),
            cnames = mapOf(
                "www.example.ir" to "alias.example.ir",
                "alias.example.ir" to "edge.cdn.test",
            ),
        )

        cache.observe(response, listOf(DomainRule.suffix("example.ir")!!), nowMillis = 1_000)

        assertEquals(setOf("www.example.ir"), cache.domainsForAddress("203.0.113.10", 2_000))
        assertTrue(cache.domainsForAddress("203.0.113.10", 31_000).isEmpty())
    }

    @Test fun cnameTtlExpiresMappingBeforeAddressAnswerTtl() {
        val cache = DomainIpMappingCache()
        val response = DnsResponseParser.ParsedResponse(
            questions = listOf("www.example.ir"),
            addresses = listOf(
                DnsResponseParser.AddressAnswer("edge.cdn.test", "203.0.113.13", 300),
            ),
            cnames = mapOf(
                "www.example.ir" to "edge.cdn.test",
            ),
            cnameTtls = mapOf("www.example.ir" to 5),
        )

        cache.observe(response, listOf(DomainRule.suffix("example.ir")!!), nowMillis = 1_000)

        assertEquals(setOf("www.example.ir"), cache.domainsForAddress("203.0.113.13", 5_999))
        assertTrue(cache.domainsForAddress("203.0.113.13", 6_000).isEmpty())
    }

    @Test fun ignoresUnmatchedQuestionsAndZeroTtlAnswers() {
        val cache = DomainIpMappingCache()
        val response = DnsResponseParser.ParsedResponse(
            questions = listOf("outside.test"),
            addresses = listOf(
                DnsResponseParser.AddressAnswer("outside.test", "203.0.113.11", 60),
            ),
            cnames = emptyMap(),
        )
        cache.observe(response, listOf(DomainRule.suffix("example.ir")!!), nowMillis = 0)
        assertTrue(cache.snapshot(0).isEmpty())

        val matchingZeroTtl = response.copy(
            questions = listOf("www.example.ir"),
            addresses = listOf(
                DnsResponseParser.AddressAnswer("www.example.ir", "203.0.113.12", 0),
            ),
        )
        cache.observe(matchingZeroTtl, listOf(DomainRule.suffix("example.ir")!!), nowMillis = 0)
        assertTrue(cache.snapshot(0).isEmpty())
    }

    @Test fun evictsOldestEntryWhenCapacityIsReached() {
        val cache = DomainIpMappingCache(maxEntries = 1)
        val rule = listOf(DomainRule.suffix("example.ir")!!)
        fun response(domain: String, ip: String) = DnsResponseParser.ParsedResponse(
            questions = listOf(domain),
            addresses = listOf(DnsResponseParser.AddressAnswer(domain, ip, 300)),
            cnames = emptyMap(),
        )

        cache.observe(response("one.example.ir", "203.0.113.1"), rule, 0)
        cache.observe(response("two.example.ir", "203.0.113.2"), rule, 1)

        assertTrue(cache.domainsForAddress("203.0.113.1", 2).isEmpty())
        assertEquals(setOf("two.example.ir"), cache.domainsForAddress("203.0.113.2", 2))
    }
}
