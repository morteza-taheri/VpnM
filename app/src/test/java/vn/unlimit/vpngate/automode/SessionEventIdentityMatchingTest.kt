package vn.unlimit.vpngate.automode

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import vn.unlimit.routing.SessionEventIdentity

class SessionEventIdentityMatchingTest {
    @Test
    fun `same exact session identity matches`() {
        val connected = SessionEventIdentity("softether", "owner-A", 7L)
        val event = SessionEventIdentity("softether", "owner-A", 7L)

        assertTrue(matchesSessionEventIdentity(connected, event))
    }

    @Test
    fun `replacement owner on same engine does not match`() {
        val connected = SessionEventIdentity("softether", "owner-B", 8L)
        val lateEvent = SessionEventIdentity("softether", "owner-A", 7L)

        assertFalse(matchesSessionEventIdentity(connected, lateEvent))
    }

    @Test
    fun `missing identity fails closed`() {
        val connected = SessionEventIdentity("softether", "owner-A", 7L)

        assertFalse(matchesSessionEventIdentity(connected, null))
        assertFalse(matchesSessionEventIdentity(null, connected))
        assertFalse(matchesSessionEventIdentity(null, null))
    }

    @Test
    fun `same owner token with older generation is rejected`() {
        val expected = SessionEventIdentity("sstp", "reused-owner", 53L)
        val late = SessionEventIdentity("sstp", "reused-owner", 52L)

        assertFalse(matchesExactSessionIdentity(late, expected))
        assertTrue(matchesExactSessionIdentity(expected, expected))
    }

    @Test
    fun `OpenVPN replacement session does not match late terminal event`() {
        val connected = SessionEventIdentity("openvpn", "owner-B", 22L)
        val lateEvent = SessionEventIdentity("openvpn", "owner-A", 21L)

        assertFalse(matchesSessionEventIdentity(connected, lateEvent))
    }

    @Test
    fun `late OpenVPN owner is rejected by strict attempt binding`() {
        val late = SessionEventIdentity("openvpn", "owner-A", 31L)

        assertFalse(matchesExpectedSessionOwner(late, "openvpn", "owner-B", true))
        assertTrue(matchesExpectedSessionOwner(
            SessionEventIdentity("openvpn", "owner-B", 32L),
            "openvpn",
            "owner-B",
            true,
        ))
    }

    @Test
    fun `strict attempt binding rejects missing identity or missing receipt`() {
        val current = SessionEventIdentity("softether", "owner-B", 32L)

        assertFalse(matchesExpectedSessionOwner(null, "softether", "owner-B", true))
        assertFalse(matchesExpectedSessionOwner(current, "softether", null, true))
        assertFalse(matchesExpectedSessionOwner(current, null, "owner-B", true))
    }

    @Test
    fun `generation change with reused owner token does not match`() {
        val connected = SessionEventIdentity("softether", "reused-owner", 9L)
        val staleEvent = SessionEventIdentity("softether", "reused-owner", 8L)

        assertFalse(matchesSessionEventIdentity(connected, staleEvent))
    }
}
