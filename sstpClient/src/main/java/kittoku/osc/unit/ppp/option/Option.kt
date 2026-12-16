package kittoku.osc.unit.ppp.option

import kittoku.osc.debug.ParsingDataUnitException
import kittoku.osc.extension.toIntAsUByte
import kittoku.osc.unit.DataUnit
import java.nio.ByteBuffer


internal abstract class Option : DataUnit() {
    internal abstract val type: Byte

    internal open fun clearPayloadData() = Unit

    protected val headerSize = 2
    protected var givenLength = 0
    internal val declaredLength: Int
        get() = givenLength

    protected open fun readHeader(buffer: ByteBuffer) {
        if (buffer.remaining() < headerSize) {
            throw ParsingDataUnitException()
        }

        if (type != buffer.get()) {
            throw ParsingDataUnitException()
        }

        givenLength = buffer.get().toIntAsUByte()
        if (givenLength < headerSize || givenLength - headerSize > buffer.remaining()) {
            throw ParsingDataUnitException()
        }
    }

    protected open fun writeHeader(buffer: ByteBuffer) {
        buffer.put(type)
        buffer.put(length.toByte())
    }
}

internal class UnknownOption(unknownType: Byte) : Option() {
    override val type = unknownType
    override val length: Int
        get() = headerSize + holder.size

    internal var holder = ByteArray(0)
    internal var orderIndex: Int = Int.MAX_VALUE

    override fun read(buffer: ByteBuffer) {
        readHeader(buffer)

        val holderSize = givenLength - headerSize
        holder = ByteArray(holderSize).also { if (holderSize > 0) buffer.get(it) }
    }

    override fun write(buffer: ByteBuffer) {
        writeHeader(buffer)
        buffer.put(holder)
    }

    override fun clearPayloadData() {
        holder.fill(0)
        holder = ByteArray(0)
    }
}

internal abstract class OptionPack(private val givenLength: Int) : DataUnit() {
    internal abstract val knownOptions: List<Option>

    internal fun clearPayloadData() {
        allOptions.forEach { it.clearPayloadData() }
        unknownOptions = emptyList()
        order.clear()
    }
    internal var unknownOptions = listOf<UnknownOption>()
    internal val allOptions: List<Option>
        get() = knownOptions + unknownOptions

    internal var order: MutableMap<Byte, Int> = mutableMapOf()

    override val length: Int
        get() = allOptions.fold(0) { sum, option -> sum + option.length }

    protected abstract fun retrieveOption(buffer: ByteBuffer): Option

    private fun ensureValidOrder() {
        var nextIndex = order.values.maxOrNull() ?: 0

        allOptions.forEach {
            if (!order.containsKey(it.type)) {
                order[it.type] = nextIndex
                nextIndex++
            }
        }
    }

    override fun read(buffer: ByteBuffer) {
        if (givenLength < 0 || givenLength > buffer.remaining()) {
            throw ParsingDataUnitException()
        }

        var remaining = givenLength
        val currentOrder = mutableMapOf<Byte, Int>()
        val currentUnknownOptions = mutableListOf<UnknownOption>()
        var i = 0

        try {
            while (remaining > 0) {
                if (remaining < 2 || buffer.remaining() < 2) {
                    throw ParsingDataUnitException()
                }

                val optionStart = buffer.position()
                val nextType = buffer.get(optionStart)
                // Reject a duplicate known option before retrieveOption can
                // replace the pack's reference to the first parsed instance.
                if (currentOrder.containsKey(nextType) && knownOptions.any { it.type == nextType }) {
                    throw ParsingDataUnitException()
                }
                val option = retrieveOption(buffer)
                val consumed = buffer.position() - optionStart

                // Every known option type is singular within one Configure packet.
                // Silently replacing a previously parsed option makes negotiation
                // depend on wire order and can hide contradictory peer settings.
                if (option !is UnknownOption && currentOrder.containsKey(option.type)) {
                    throw ParsingDataUnitException()
                }

                // Every option must consume exactly its declared length. This also
                // prevents zero-progress loops and fixed-size option overreads.
                if (consumed <= 0 || consumed != option.declaredLength || consumed != option.length || consumed > remaining) {
                    throw ParsingDataUnitException()
                }

                currentOrder[option.type] = i
                remaining -= consumed

                if (option is UnknownOption) {
                    option.orderIndex = i
                    currentUnknownOptions.add(option)
                }
                i++
            }
        } catch (failure: Throwable) {
            // Known options are attached to their pack during retrieval;
            // unknown options remain local until the whole list validates.
            (knownOptions + currentUnknownOptions).forEach { it.clearPayloadData() }
            currentUnknownOptions.clear()
            order = mutableMapOf()
            unknownOptions = emptyList()
            throw failure
        }

        order = currentOrder
        unknownOptions = currentUnknownOptions.toList()
    }

    override fun write(buffer: ByteBuffer) {
        ensureValidOrder()
        allOptions.sortedBy { option ->
            if (option is UnknownOption) option.orderIndex else order[option.type] ?: Int.MAX_VALUE
        }.forEach { it.write(buffer) }
    }
}
