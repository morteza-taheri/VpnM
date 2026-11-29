package vn.unlimit.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CidrListParserTest {
    @Test fun parsesCommentsCanonicalizesAndDeduplicates() {
        val result = CidrListParser.parse(
            "# Iran IPv4 feed\\n192.0.2.129/24\\n192.0.2.0/24\\n\\n198.51.100.0/24",
            ipv4 = true,
            minEntries = 2,
        )
        assertEquals(listOf("192.0.2.0/24", "198.51.100.0/24"), result.map { it.toString() })
    }

    @Test fun rejectsMalformedAndCrossFamilyEntriesAsOneFeed() {
        assertThrows(IllegalArgumentException::class.java) {
            CidrListParser.parse("192.0.2.0/24\\nnot-an-ip", ipv4 = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CidrListParser.parse("2001:db8::/32", ipv4 = true)
        }
    }

    @Test fun enforcesMinimumAndMaximumEntryCounts() {
        assertThrows(IllegalArgumentException::class.java) {
            CidrListParser.parse("192.0.2.0/24", ipv4 = true, minEntries = 2)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CidrListParser.parse(
                "192.0.2.0/24\\n198.51.100.0/24",
                ipv4 = true,
                maxEntries = 1,
            )
        }
    }

    @Test fun requiresExplicitPrefix() {
        assertThrows(IllegalArgumentException::class.java) {
            CidrListParser.parse("192.0.2.1", ipv4 = true)
        }
    }
}
