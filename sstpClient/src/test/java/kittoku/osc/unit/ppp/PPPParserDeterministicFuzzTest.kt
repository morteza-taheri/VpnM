package kittoku.osc.unit.ppp

import kittoku.osc.debug.ParsingDataUnitException
import kittoku.osc.unit.sstp.SstpEchoRequest
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Random

/** Deterministic, dependency-free mutation smoke-fuzzing for untrusted PPP DATA frames. */
class PPPParserDeterministicFuzzTest {
    @Test
    fun mutatedLcpFramesNeverEscapeTheirInputBounds() {
        val random = Random(0x53535450L)
        val seed = byteArrayOf(
            0x10, 0x00, 0x00, 0x0c,
            0xff.toByte(), 0x03,
            0xc0.toByte(), 0x21,
            0x01, 0x07,
            0x00, 0x04
        )
        repeat(12_000) {
            val bytes = seed.copyOf()
            repeat(1 + random.nextInt(5)) {
                val index = random.nextInt(bytes.size)
                bytes[index] = random.nextInt(256).toByte()
            }
            val input = ByteBuffer.wrap(bytes)
            try {
                LCPConfigureRequest().read(input)
            } catch (_: ParsingDataUnitException) {
                // Expected for malformed peer input.
            }
            assertTrue("parser moved beyond input limit", input.position() in 0..input.limit())
        }
    }

    @Test
    fun arbitraryShortAndMediumInputsDoNotCauseUncheckedParserFailures() {
        val random = Random(0x50505050L)
        repeat(8_000) {
            val bytes = ByteArray(random.nextInt(257)).also(random::nextBytes)
            val input = ByteBuffer.wrap(bytes)
            try {
                LCPConfigureRequest().read(input)
            } catch (_: ParsingDataUnitException) {
                // Expected protocol rejection.
            }
            assertTrue(input.position() in 0..input.limit())
        }
    }
}

/** The same deterministic mutation strategy applied to SSTP control headers. */
class SstpControlParserMutationSmokeTest {
    @Test
    fun mutatedAndArbitraryControlInputsStayWithinBufferBounds() {
        val random = Random(0x4354524cL)
        val seed = byteArrayOf(0x10, 0x01, 0x00, 0x08, 0x00, 0x08, 0x00, 0x00)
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
                // Expected malformed control packet.
            }
            assertTrue("control parser moved beyond input limit", input.position() in 0..input.limit())
        }
        repeat(8_000) {
            val bytes = ByteArray(random.nextInt(257)).also(random::nextBytes)
            val input = ByteBuffer.wrap(bytes)
            try {
                SstpEchoRequest().read(input)
            } catch (_: ParsingDataUnitException) {
                // Expected malformed control packet.
            }
            assertTrue(input.position() in 0..input.limit())
        }
    }
}
