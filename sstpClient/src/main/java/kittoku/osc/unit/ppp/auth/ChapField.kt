package kittoku.osc.unit.ppp.auth

import kittoku.osc.debug.ParsingDataUnitException
import kittoku.osc.extension.toIntAsUByte
import kittoku.osc.unit.DataUnit
import java.nio.ByteBuffer


internal class ChapValueNameFiled : DataUnit() {
    internal var value = ByteArray(0)
    internal var name = ByteArray(0)
    internal var givenLength = 0 // must be given before reading
    override val length: Int
        get() = 1 + value.size + name.size

    override fun read(buffer: ByteBuffer) {
        if (givenLength < 1 || buffer.remaining() != givenLength) {
            throw ParsingDataUnitException()
        }

        val valueLength = buffer.get().toIntAsUByte()
        if (valueLength > givenLength - 1) {
            throw ParsingDataUnitException()
        }
        value = ByteArray(valueLength)
        buffer.get(value)

        val nameLength = givenLength - 1 - valueLength
        name = ByteArray(nameLength)
        buffer.get(name)
    }

    override fun write(buffer: ByteBuffer) {
        buffer.put(value.size.toByte())
        buffer.put(value)
        buffer.put(name)
    }
}

internal class ChapMessageField : DataUnit() {
    internal var message = ByteArray(0)
    internal var givenLength = 0 // must be given before reading
    override val length: Int
        get() = message.size

    override fun read(buffer: ByteBuffer) {
        if (givenLength < 0 || buffer.remaining() != givenLength) {
            throw ParsingDataUnitException()
        }
        message = ByteArray(givenLength)
        buffer.get(message)
    }

    override fun write(buffer: ByteBuffer) {
        buffer.put(message)
    }
}
