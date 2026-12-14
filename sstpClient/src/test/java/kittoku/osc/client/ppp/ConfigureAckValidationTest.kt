package kittoku.osc.client.ppp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigureAckValidationTest {
    private fun options(vararg values: Int): ByteArray = values.map { it.toByte() }.toByteArray()

    @Test
    fun acceptsExactOptionEcho() {
        assertTrue(areConfigureAckOptionsIdentical(options(3, 6, 10, 0, 0, 1), options(3, 6, 10, 0, 0, 1)))
    }

    @Test
    fun rejectsChangedOptionValues() {
        assertFalse(areConfigureAckOptionsIdentical(options(3, 6, 10, 0, 0, 1), options(3, 6, 10, 0, 0, 2)))
    }

    @Test
    fun rejectsMissingOrAdditionalOptions() {
        assertFalse(areConfigureAckOptionsIdentical(options(3, 6, 10, 0, 0, 1), options(3, 6, 10, 0, 0, 1, 129, 6, 8, 8, 8, 8)))
        assertFalse(areConfigureAckOptionsIdentical(options(3, 6), options(3, 6, 0)))
    }
}
