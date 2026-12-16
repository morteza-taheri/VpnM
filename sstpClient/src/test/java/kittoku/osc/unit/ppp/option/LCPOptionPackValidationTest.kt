package kittoku.osc.unit.ppp.option

import kittoku.osc.debug.ParsingDataUnitException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assert.assertThrows
import java.nio.ByteBuffer

class LCPOptionPackValidationTest {
    private fun parse(bytes: ByteArray): LCPOptionPack {
        return LCPOptionPack(bytes.size).also { it.read(ByteBuffer.wrap(bytes)) }
    }

    @Test
    fun acceptsEmptyOptionList() {
        assertTrue(parse(byteArrayOf()).allOptions.isEmpty())
    }

    @Test
    fun rejectsOptionHeadersWithZeroOrOneLength() {
        assertThrows(ParsingDataUnitException::class.java) { parse(byteArrayOf(99, 0)) }
        assertThrows(ParsingDataUnitException::class.java) { parse(byteArrayOf(99, 1)) }
    }

    @Test
    fun rejectsOptionLengthThatExceedsRemainingFrame() {
        assertThrows(ParsingDataUnitException::class.java) { parse(byteArrayOf(99, 4, 1)) }
    }

    @Test
    fun rejectsTruncatedOptionHeaderAndOptionList() {
        assertThrows(ParsingDataUnitException::class.java) { parse(byteArrayOf(99)) }
        assertThrows(ParsingDataUnitException::class.java) { LCPOptionPack(1).read(ByteBuffer.wrap(byteArrayOf(99, 2))) }
    }

    @Test
    fun rejectsMruWithIncorrectDeclaredLength() {
        assertThrows(ParsingDataUnitException::class.java) { parse(byteArrayOf(1, 3, 0)) }
        assertThrows(ParsingDataUnitException::class.java) { parse(byteArrayOf(1, 5, 0, 1, 2)) }
    }

    @Test
    fun rejectsAuthOptionWithoutProtocolField() {
        assertThrows(ParsingDataUnitException::class.java) { parse(byteArrayOf(3, 3, 0)) }
    }

    @Test
    fun acceptsValidChapAndUnknownOptions() {
        val parsed = parse(byteArrayOf(3, 5, 0xC2.toByte(), 0x23, 0x81.toByte(), 99, 2))
        assertEquals(0xC223, parsed.authOption?.protocol?.toInt()?.and(0xFFFF))
        assertEquals(1, parsed.authOption?.holder?.size)
        assertEquals(1, parsed.unknownOptions.size)
        assertEquals(99.toByte(), parsed.unknownOptions.single().type)
    }

    @Test
    fun clearsPreviouslyParsedSensitiveOptionWhenLaterOptionIsMalformed() {
        val pack = LCPOptionPack(8)
        val malformedTail = byteArrayOf(
            3, 5, 0xC2.toByte(), 0x23, 0x81.toByte(),
            99, 1, 0
        )

        assertThrows(ParsingDataUnitException::class.java) {
            pack.read(ByteBuffer.wrap(malformedTail))
        }

        assertTrue(pack.authOption!!.holder.isEmpty())
    }

    @Test
    fun rejectsDuplicateKnownLcpOptions() {
        val duplicateMru = byteArrayOf(1, 4, 0x05, 0xDC.toByte(), 1, 4, 0x05, 0xDC.toByte())
        assertThrows(ParsingDataUnitException::class.java) {
            LCPOptionPack(duplicateMru.size).read(ByteBuffer.wrap(duplicateMru))
        }
    }

    @Test
    fun clearsFirstKnownOptionWhenDuplicateAuthOptionFollows() {
        val pack = LCPOptionPack(10)
        val duplicateAuth = byteArrayOf(
            3, 5, 0xC2.toByte(), 0x23, 0x81.toByte(),
            3, 5, 0xC2.toByte(), 0x23, 0x82.toByte()
        )

        assertThrows(ParsingDataUnitException::class.java) {
            pack.read(ByteBuffer.wrap(duplicateAuth))
        }

        assertTrue(pack.authOption!!.holder.isEmpty())
    }

    @Test
    fun preservesOriginalOrderOfRepeatedUnknownOptionsInReject() {
        val bytes = byteArrayOf(
            99, 2,
            1, 4, 0x05, 0xDC.toByte(),
            100, 2,
            99, 2
        )
        val parsed = parse(bytes)
        val reject = LCPOptionPack().also {
            it.unknownOptions = parsed.unknownOptions
            it.order = parsed.order.toMutableMap()
        }
        val output = ByteBuffer.allocate(reject.length)
        reject.write(output)

        assertArrayEquals(
            byteArrayOf(99, 2, 100, 2, 99, 2),
            output.array()
        )
    }
}
