package kittoku.osc.client.ppp.auth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MSCHAPV2ChallengeValidationTest {
    @Test
    fun acceptsOnlyTheRfcRequiredSixteenByteServerChallenge() {
        assertTrue(isValidMSCHAPV2ServerChallenge(ByteArray(16)))
        assertFalse(isValidMSCHAPV2ServerChallenge(ByteArray(0)))
        assertFalse(isValidMSCHAPV2ServerChallenge(ByteArray(15)))
        assertFalse(isValidMSCHAPV2ServerChallenge(ByteArray(17)))
    }
}
