package kittoku.osc.unit.sstp

import kittoku.osc.debug.ParsingDataUnitException
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Random

/** Deterministic mutation smoke-fuzzing for SSTP control packet headers. */
class SstpControlParserDeterministicFuzzTest {
    @Test
    fun mutatedEchoControlPacketsNeverEscapeTheirInputBounds() {
        val random = Random(0x4354524cL)
        val seed = byteArrayOf(
            0x10, 0x01, 0x00, 0x08,
            0x00, 0x08,
            0x00, 0x00
        )
        repeat(12_000) {
            val bytes = seed.copyOf()
            repeat(1 + random.nextInt(5)) {
                val index = random.nextInt(bytes.size)
                bytes[index] = random.nextInt(256).toByte()
            }
            val input = ByteBuffer.wrap(bytes)
            try {
                SstpEchoRequest().read(input)
            } catch (_: ParsingDataUnitException) {
                // Expected for malformed peer input.
            }
            assertTrue("parser moved beyond input limit", input.position() in 0..input.limit())
        }
    }

    @Test
    fun arbitraryControlInputsDoNotCauseUncheckedParserFailures() {
        val random = Random(0x53535450L)
        repeat(8_000) {
            val bytes = ByteArray(random.nextInt(257)).also(random::nextBytes)
            val input = ByteBuffer.wrap(bytes)
            try {
                SstpEchoRequest().read(input)
            } catch (_: ParsingDataUnitException) {
                // Expected protocol rejection.
            }
            assertTrue(input.position() in 0..input.limit())
        }
    }
}
