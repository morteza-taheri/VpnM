package vn.unlimit.routing

import org.junit.Assert.*
import org.junit.Test

class DomainListParserTest {
    @Test fun parsesAndCanonicalizesDomains() {
        val result = DomainListParser.parse(
            "# generated list\nExample.IR\nwww.example.ir.\n",
            minEntries = 2,
        )
        assertEquals(listOf("example.ir", "www.example.ir"), result.domains)
        assertEquals(1, result.ignoredCommentLines)
    }

    @Test fun deduplicatesCaseAndTrailingDotVariants() {
        val result = DomainListParser.parse(
            "Example.ir\nexample.IR.\nother.example\n",
            minEntries = 2,
        )
        assertEquals(listOf("example.ir", "other.example"), result.domains)
        assertEquals(1, result.duplicateLines)
    }

    @Test fun rejectsMalformedEntriesInsteadOfPartiallyApplyingFeed() {
        try {
            DomainListParser.parse("good.example\nhttps://bad.example/path\n", minEntries = 1)
            fail("Expected malformed feed to be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected: callers must retain the previous known-good snapshot.
        }
    }

    @Test fun rejectsUnexpectedlySmallFeed() {
        try {
            DomainListParser.parse("one.example\n", minEntries = 2)
            fail("Expected small feed to be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
    }

    @Test fun supportsInternationalizedDomainNames() {
        val result = DomainListParser.parse("مثال.ir\n", minEntries = 1)
        assertEquals("xn--mgbh0fb.ir", result.domains.single())
    }
}
