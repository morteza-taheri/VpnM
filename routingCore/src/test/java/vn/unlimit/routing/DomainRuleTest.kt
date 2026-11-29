package vn.unlimit.routing

import org.junit.Assert.*
import org.junit.Test

class DomainRuleTest {
    @Test fun suffixMatchesApexAndSubdomainsOnLabelBoundary() {
        val rule = DomainRule.suffix(".example.ir")!!
        assertTrue(rule.matches("example.ir"))
        assertTrue(rule.matches("www.example.ir"))
        assertFalse(rule.matches("notexample.ir"))
        assertFalse(rule.matches("example.ir.attacker.test"))
    }

    @Test fun normalizesCaseAndInternationalizedNames() {
        val rule = DomainRule.exact("WWW.Example.IR.")!!
        assertTrue(rule.matches("www.example.ir"))
        assertNotNull(DomainRule.exact("مثال.ir"))
    }

    @Test fun rejectsMalformedRules() {
        assertNull(DomainRule.exact(""))
        assertNull(DomainRule.exact("bad..example"))
        assertNull(DomainRule.exact("https://example.ir/path"))
        assertNull(DomainRule.exact("-bad.example"))
    }

    @Test fun parserIgnoresCommentsAndSupportsWildcardSuffix() {
        assertNull(DomainRule.parse("# comment"))
        assertEquals(DomainRule.Match.SUFFIX, DomainRule.parse("*.example.ir")!!.match)
    }
}
