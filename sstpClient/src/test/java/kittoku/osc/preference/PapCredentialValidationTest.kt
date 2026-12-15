package kittoku.osc.preference

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PapCredentialValidationTest {
    @Test
    fun acceptsPapFieldsAtTheOneByteLengthBoundary() {
        assertTrue(isValidPapCredentials("u".repeat(255), "p".repeat(255)))
        assertTrue(isValidPapCredentials("", ""))
    }

    @Test
    fun rejectsEitherPapFieldWhenItsEncodedLengthExceeds255Bytes() {
        assertFalse(isValidPapCredentials("u".repeat(256), "p"))
        assertFalse(isValidPapCredentials("u", "p".repeat(256)))
    }

    @Test
    fun validatesEncodedAsciiLengthRatherThanKotlinCharacterCount() {
        assertTrue(isValidPapCredentials("é".repeat(255), "p"))
        assertFalse(isValidPapCredentials("é".repeat(256), "p"))
    }
}
