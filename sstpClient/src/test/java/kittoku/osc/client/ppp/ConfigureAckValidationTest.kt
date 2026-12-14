package kittoku.osc.client.ppp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigureAckValidationTest {
    @Test
    fun acceptsExactOptionEcho() {
        assertTrue(areConfigureAckOptionsIdentical(byteArrayOf(3, 6, 10, 0, 0, 1), byteArrayOf(3, 6, 10, 0, 0, 1)))
    }

    @Test
    fun rejectsChangedOptionValues() {
        assertFalse(areConfigureAckOptionsIdentical(byteArrayOf(3, 6, 10, 0, 0, 1), byteArrayOf(3, 6, 10, 0, 0, 2)))
    }

    @Test
    fun rejectsMissingOrAdditionalOptions() {
        assertFalse(areConfigureAckOptionsIdentical(byteArrayOf(3, 6, 10, 0, 0, 1), byteArrayOf(3, 6, 10, 0, 0, 1, 129, 6, 8, 8, 8, 8)))
        assertFalse(areConfigureAckOptionsIdentical(byteArrayOf(3, 6), byteArrayOf(3, 6, 0)))
    }
}
