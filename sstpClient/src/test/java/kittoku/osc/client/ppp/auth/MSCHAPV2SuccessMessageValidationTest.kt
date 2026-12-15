package kittoku.osc.client.ppp.auth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MSCHAPV2SuccessMessageValidationTest {
    private val expected = ("S=" + "A".repeat(40)).toByteArray(Charsets.US_ASCII)

    @Test
    fun acceptsExactAuthenticatorResponseAndOptionalRfcMessage() {
        assertTrue(isValidMSCHAPV2SuccessMessage(expected, expected))
        val lowercaseHex = ("S=" + "a".repeat(40)).toByteArray(Charsets.US_ASCII)
        assertTrue(isValidMSCHAPV2SuccessMessage(lowercaseHex, expected))
        val mixedCaseHex = "S=" + "aB".repeat(20)
        assertTrue(
            isValidMSCHAPV2SuccessMessage(
                mixedCaseHex.toByteArray(Charsets.US_ASCII),
                ("S=" + "AB".repeat(20)).toByteArray(Charsets.US_ASCII)
            )
        )
        assertTrue(
            isValidMSCHAPV2SuccessMessage(
                (String(expected, Charsets.US_ASCII) + " M=Authentication succeeded").toByteArray(Charsets.US_ASCII),
                expected
            )
        )
    }

    @Test
    fun rejectsWrongResponseAndMalformedTrailingText() {
        assertFalse(isValidMSCHAPV2SuccessMessage("S=${"B".repeat(40)}".toByteArray(), expected))
        assertFalse(isValidMSCHAPV2SuccessMessage(("S=" + "G".repeat(40)).toByteArray(), expected))
        assertFalse(isValidMSCHAPV2SuccessMessage((String(expected) + "garbage").toByteArray(), expected))
        assertFalse(isValidMSCHAPV2SuccessMessage((String(expected) + " M=").toByteArray(), expected))
        assertFalse(isValidMSCHAPV2SuccessMessage(expected.copyOfRange(0, 41), expected))
    }
}
