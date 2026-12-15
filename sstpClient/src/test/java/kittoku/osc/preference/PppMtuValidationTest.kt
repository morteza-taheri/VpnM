package kittoku.osc.preference

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PppMtuValidationTest {
    @Test
    fun ipv4OnlyMayUseTheConfiguredGeneralMtuRange() {
        assertTrue(isValidPppMtu(68, ipv6Enabled = false))
        assertTrue(isValidPppMtu(1500, ipv6Enabled = false))
        assertTrue(isValidPppMtu(2000, ipv6Enabled = false))
    }

    @Test
    fun enabledIpv6RequiresTheMinimumLinkMtu() {
        assertFalse(isValidPppMtu(1279, ipv6Enabled = true))
        assertTrue(isValidPppMtu(1280, ipv6Enabled = true))
        assertTrue(isValidPppMtu(1500, ipv6Enabled = true))
        assertTrue(isValidPppMtu(2000, ipv6Enabled = true))
    }

    @Test
    fun valuesOutsideTheConfiguredMtuRangeAreRejected() {
        assertFalse(isValidPppMtu(67, ipv6Enabled = false))
        assertFalse(isValidPppMtu(2001, ipv6Enabled = false))
        assertFalse(isValidPppMtu(67, ipv6Enabled = true))
        assertFalse(isValidPppMtu(2001, ipv6Enabled = true))
    }
}
