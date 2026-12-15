package kittoku.osc.client.ppp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigClientResponseOptionValidationTest {
    private val requestOptions = byteArrayOf(
        0x03, 0x06, 10, 0, 0, 1,
        0x81.toByte(), 0x06, 8, 8, 8, 8
    )

    @Test
    fun acceptsNakOnlyForRequestedOptionTypes() {
        assertTrue(areConfigureNakOptionsSubset(requestOptions, byteArrayOf(0x03, 0x06, 10, 0, 0, 2)))
        assertTrue(areConfigureNakOptionsSubset(requestOptions, byteArrayOf(0x81.toByte(), 0x06, 1, 1, 1, 1)))
        assertFalse(areConfigureNakOptionsSubset(requestOptions, byteArrayOf(0x82.toByte(), 0x06, 1, 1, 1, 1)))
    }

    @Test
    fun rejectsEmptyMalformedTruncatedReorderedAndDuplicatedNakOptions() {
        assertFalse(areConfigureNakOptionsSubset(requestOptions, byteArrayOf()))
        assertFalse(areConfigureNakOptionsSubset(requestOptions, byteArrayOf(0x03, 0x01)))
        assertFalse(areConfigureNakOptionsSubset(requestOptions, byteArrayOf(0x03, 0x08, 10, 0, 0, 2)))
        assertFalse(areConfigureNakOptionsSubset(byteArrayOf(0x03), byteArrayOf(0x03, 0x02)))
        assertFalse(areConfigureNakOptionsSubset(requestOptions, byteArrayOf(
            0x81.toByte(), 0x06, 1, 1, 1, 1,
            0x03, 0x06, 10, 0, 0, 2
        )))
        assertFalse(areConfigureNakOptionsSubset(requestOptions, byteArrayOf(
            0x03, 0x06, 10, 0, 0, 2,
            0x03, 0x06, 10, 0, 0, 3
        )))
    }

    @Test
    fun permitsRepeatedNakTypesOnlyWhenRequestContainsMatchingInstances() {
        val repeatedRequest = byteArrayOf(
            0x80.toByte(), 0x04, 0x00, 0x01,
            0x80.toByte(), 0x04, 0x00, 0x02
        )
        val repeatedNak = byteArrayOf(
            0x80.toByte(), 0x04, 0x00, 0x03,
            0x80.toByte(), 0x04, 0x00, 0x04
        )
        assertTrue(areConfigureNakOptionsSubset(repeatedRequest, repeatedNak))
        assertFalse(areConfigureNakOptionsSubset(repeatedRequest, repeatedNak + byteArrayOf(
            0x80.toByte(), 0x04, 0x00, 0x05
        )))
    }

    @Test
    fun configureRejectMustEchoAnOrderedOneToOneSubset() {
        assertTrue(areConfigureRejectOptionsSubset(requestOptions, byteArrayOf(0x03, 0x06, 10, 0, 0, 1)))
        assertTrue(areConfigureRejectOptionsSubset(requestOptions, requestOptions))
        assertFalse(areConfigureRejectOptionsSubset(requestOptions, byteArrayOf(0x03, 0x06, 10, 0, 0, 2)))
        assertFalse(areConfigureRejectOptionsSubset(requestOptions, byteArrayOf(0x82.toByte(), 0x06, 1, 1, 1, 1)))
        assertFalse(areConfigureRejectOptionsSubset(requestOptions, byteArrayOf())
        )
        assertFalse(areConfigureRejectOptionsSubset(requestOptions, byteArrayOf(
            0x81.toByte(), 0x06, 8, 8, 8, 8,
            0x03, 0x06, 10, 0, 0, 1
        )))
        assertFalse(areConfigureRejectOptionsSubset(requestOptions, byteArrayOf(
            0x03, 0x06, 10, 0, 0, 1,
            0x03, 0x06, 10, 0, 0, 1
        )))
    }

    @Test
    fun rejectsMalformedConfigureRejectOptions() {
        assertFalse(areConfigureRejectOptionsSubset(requestOptions, byteArrayOf(0x03, 0x01)))
        assertFalse(areConfigureRejectOptionsSubset(requestOptions, byteArrayOf(0x03, 0x08, 10, 0, 0, 1)))
    }
}
