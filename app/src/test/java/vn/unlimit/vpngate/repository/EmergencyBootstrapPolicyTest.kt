package vn.unlimit.vpngate.repository

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression coverage for the bootstrap-only emergency-source eligibility rule. */
class EmergencyBootstrapPolicyTest {

    @Test
    fun `empty VPN Gate and manual lists allow bootstrap`() {
        assertTrue(EmergencyBootstrapPolicy.shouldFetch(0, 0))
    }

    @Test
    fun `any stored VPN Gate server suppresses bootstrap`() {
        assertFalse(EmergencyBootstrapPolicy.shouldFetch(1, 0))
    }

    @Test
    fun `any enabled manual server suppresses bootstrap`() {
        assertFalse(EmergencyBootstrapPolicy.shouldFetch(0, 1))
    }

    @Test
    fun `both populated lists suppress bootstrap`() {
        assertFalse(EmergencyBootstrapPolicy.shouldFetch(12, 3))
    }
}
