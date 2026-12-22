package vn.unlimit.vpngate.automode

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AttemptIdentityTest {
    @Test
    fun acceptsOnlyTheExactPublishedAttemptAndProtocol() {
        assertTrue(
            AttemptIdentity.matches(
                activeAttemptKey = 41L,
                activeProtocol = AutoModeProtocol.OPENVPN_TCP,
                expectedAttemptKey = 41L,
                expectedProtocol = AutoModeProtocol.OPENVPN_TCP,
            )
        )
    }

    @Test
    fun rejectsReplacementAttemptEvenWhenProtocolIsUnchanged() {
        assertFalse(
            AttemptIdentity.matches(
                activeAttemptKey = 42L,
                activeProtocol = AutoModeProtocol.OPENVPN_TCP,
                expectedAttemptKey = 41L,
                expectedProtocol = AutoModeProtocol.OPENVPN_TCP,
            )
        )
    }

    @Test
    fun rejectsProtocolReplacementForSameAttemptKey() {
        assertFalse(
            AttemptIdentity.matches(
                activeAttemptKey = 41L,
                activeProtocol = AutoModeProtocol.OPENVPN_UDP,
                expectedAttemptKey = 41L,
                expectedProtocol = AutoModeProtocol.OPENVPN_TCP,
            )
        )
    }

    @Test
    fun rejectsMissingActiveIdentity() {
        assertFalse(
            AttemptIdentity.matches(
                activeAttemptKey = null,
                activeProtocol = AutoModeProtocol.OPENVPN_TCP,
                expectedAttemptKey = 41L,
                expectedProtocol = AutoModeProtocol.OPENVPN_TCP,
            )
        )
    }
}
