package kittoku.osc.unit.ppp.option

import kittoku.osc.debug.ParsingDataUnitException
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer

class FixedPPPOptionLengthTest {
    @Test
    fun rejectsIncorrectIpcpAddressOptionLength() {
        val bytes = byteArrayOf(3, 5, 0, 0, 0, 0)
        assertThrows(ParsingDataUnitException::class.java) {
            IpcpOptionPack(bytes.size).read(ByteBuffer.wrap(bytes))
        }
    }

    @Test
    fun rejectsIncorrectIpv6cpIdentifierOptionLength() {
        val bytes = byteArrayOf(1, 9, 0, 0, 0, 0, 0, 0, 0, 0)
        assertThrows(ParsingDataUnitException::class.java) {
            Ipv6cpOptionPack(bytes.size).read(ByteBuffer.wrap(bytes))
        }
    }

    @Test
    fun rejectsDuplicateIpv6cpIdentifierOptions() {
        val bytes = byteArrayOf(
            1, 10, 0, 0, 0, 0, 0, 0, 0, 1,
            1, 10, 0, 0, 0, 0, 0, 0, 0, 2
        )
        assertThrows(ParsingDataUnitException::class.java) {
            Ipv6cpOptionPack(bytes.size).read(ByteBuffer.wrap(bytes))
        }
    }

    @Test
    fun rejectsDuplicateIpcpAddressOptions() {
        val bytes = byteArrayOf(
            3, 6, 10, 0, 0, 1,
            3, 6, 10, 0, 0, 2
        )
        assertThrows(ParsingDataUnitException::class.java) {
            IpcpOptionPack(bytes.size).read(ByteBuffer.wrap(bytes))
        }
    }
}
