package kittoku.osc.client.ppp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LCPChapOptionValidationTest {
    @Test
    fun acceptsExactlyOneAlgorithmOctet() {
        assertTrue(isValidChapAlgorithmField(byteArrayOf(0x81.toByte())))
    }

    @Test
    fun rejectsMissingOrMultipleAlgorithmOctets() {
        assertFalse(isValidChapAlgorithmField(byteArrayOf()))
        assertFalse(isValidChapAlgorithmField(byteArrayOf(0x81.toByte(), 0x01)))
    }
}
