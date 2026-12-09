/* SPDX-License-Identifier: AGPL-3.0-only
 * Bounded binary property-list reader compatible with Python plistlib.
 * Modified for Fantastic-Android: Kotlin/JDK implementation, 2026-12-10.
 */
package io.github.kid141252010.fantastic.apple.hiro

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Date

/** Binary plist object table reader. No external references or entity processing. */
internal class HiroBinaryPlist private constructor(private val data: ByteArray) {
    private val objectLimit: Int
    private val objectCount: Int
    private val topObject: Int
    private val referenceSize: Int
    private val offsets: IntArray
    private val values: Array<Any?>
    private val resolved: BooleanArray
    private val active: BooleanArray
    private var budget = MAX_OBJECTS

    init {
        invalidIf(data.size < HEADER.size + TRAILER_SIZE || !data.copyOfRange(0, HEADER.size).contentEquals(HEADER))
        val trailer = data.size - TRAILER_SIZE
        val offsetSize = unsignedByte(trailer + 6, data.size)
        referenceSize = unsignedByte(trailer + 7, data.size)
        val count = unsignedLong(trailer + 8, 8, data.size)
        val root = unsignedLong(trailer + 16, 8, data.size)
        val offsetTable = unsignedLong(trailer + 24, 8, data.size)
        invalidIf(offsetSize !in 1..8 || referenceSize !in 1..8 || count !in 1..MAX_OBJECTS.toLong() ||
            root !in 0 until count || offsetTable < HEADER.size || offsetTable > trailer.toLong())
        objectCount = count.toInt()
        topObject = root.toInt()
        objectLimit = offsetTable.toInt()
        val tableBytes = count * offsetSize
        invalidIf(tableBytes > trailer - offsetTable)
        offsets = IntArray(objectCount) { index ->
            val raw = unsignedLong(objectLimit + index * offsetSize, offsetSize, objectLimit)
            invalidIf(raw < HEADER.size || raw >= objectLimit.toLong())
            raw.toInt()
        }
        values = arrayOfNulls(objectCount)
        resolved = BooleanArray(objectCount)
        active = BooleanArray(objectCount)
    }

    fun decode(): Map<String, Any?> = readObject(topObject, 0).hiroMap()
        ?: throw HiroError("apple_plist_invalid")

    private fun readObject(index: Int, depth: Int): Any? {
        invalidIf(index !in 0 until objectCount || depth > MAX_DEPTH || active[index])
        if (resolved[index]) return values[index]
        invalidIf(--budget < 0)
        active[index] = true
        try {
            val offset = offsets[index]
            val marker = unsignedByte(offset)
            val type = marker ushr 4
            val info = marker and 0x0f
            var position = offset + 1
            val value: Any? = when (type) {
                0 -> when (info) {
                    0x0 -> null
                    0x8 -> false
                    0x9 -> true
                    0x0f -> null
                    else -> invalid()
                }
                1 -> {
                    val width = intWidth(info)
                    val end = checkedEnd(position, width)
                    val integer = BigInteger(data.copyOfRange(position, end))
                    if (width <= Long.SIZE_BYTES) integer.toLong() else integer
                }
                2 -> {
                    val width = intWidth(info)
                    val end = checkedEnd(position, width)
                    when (width) {
                        Float.SIZE_BYTES -> ByteBuffer.wrap(data, position, width).order(ByteOrder.BIG_ENDIAN).float.toDouble()
                        Double.SIZE_BYTES -> ByteBuffer.wrap(data, position, width).order(ByteOrder.BIG_ENDIAN).double
                        else -> invalid()
                    }.also { invalidIf(!it.isFinite()) }
                }
                3 -> {
                    invalidIf(info != 3)
                    val end = checkedEnd(position, Double.SIZE_BYTES)
                    val seconds = ByteBuffer.wrap(data, position, Double.SIZE_BYTES).order(ByteOrder.BIG_ENDIAN).double
                    val millis = seconds * 1000.0 + APPLE_EPOCH_MILLIS
                    invalidIf(!millis.isFinite() || millis < Long.MIN_VALUE.toDouble() || millis > Long.MAX_VALUE.toDouble())
                    Date(millis.toLong())
                }
                4 -> {
                    val (length, start) = readLength(info, position)
                    val end = checkedEnd(start, length)
                    data.copyOfRange(start, end)
                }
                5 -> readString(info, position, StandardCharsets.US_ASCII, 1)
                6 -> readString(info, position, StandardCharsets.UTF_16BE, 2)
                7 -> readString(info, position, StandardCharsets.UTF_8, 1)
                8 -> {
                    val width = info + 1
                    val end = checkedEnd(position, width)
                    val integer = BigInteger(1, data.copyOfRange(position, end))
                    if (integer.bitLength() < Long.SIZE_BITS) integer.toLong() else integer
                }
                10 -> {
                    val (length, start) = readLength(info, position)
                    invalidIf(length > MAX_OBJECTS)
                    checkedEnd(start, length * referenceSize)
                    ArrayList<Any?>(length).apply {
                        repeat(length) { n -> add(readObject(readReference(start + n * referenceSize), depth + 1)) }
                    }
                }
                13 -> {
                    val (length, start) = readLength(info, position)
                    invalidIf(length > MAX_OBJECTS)
                    val refsBytes = length * referenceSize
                    val valuesStart = checkedEnd(start, refsBytes)
                    checkedEnd(valuesStart, refsBytes)
                    val result = linkedMapOf<String, Any?>()
                    repeat(length) { n ->
                        val key = readObject(readReference(start + n * referenceSize), depth + 1) as? String ?: invalid()
                        invalidIf(result.containsKey(key))
                        val valueRef = readReference(valuesStart + n * referenceSize)
                        result[key] = readObject(valueRef, depth + 1)
                    }
                    result
                }
                else -> invalid()
            }
            values[index] = value
            resolved[index] = true
            return value
        } finally {
            active[index] = false
        }
    }

    private fun readString(info: Int, position: Int, charset: Charset, bytesPerUnit: Int): String {
        val (length, start) = readLength(info, position)
        invalidIf(length > MAX_BYTES / bytesPerUnit)
        val byteLength = length * bytesPerUnit
        val end = checkedEnd(start, byteLength)
        return try {
            charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(data, start, end - start)).toString()
        } catch (_: Exception) {
            invalid()
        }
    }

    private fun readLength(info: Int, position: Int): Pair<Int, Int> {
        if (info < 0x0f) return info to position
        val marker = unsignedByte(position)
        invalidIf(marker ushr 4 != 1)
        val width = intWidth(marker and 0x0f)
        val end = checkedEnd(position + 1, width)
        invalidIf(width > 16)
        val length = BigInteger(1, data.copyOfRange(position + 1, end))
        invalidIf(length > BigInteger.valueOf(MAX_BYTES.toLong()))
        return length.toInt() to end
    }

    private fun readReference(position: Int): Int {
        val reference = unsignedLong(position, referenceSize)
        invalidIf(reference >= objectCount.toLong())
        return reference.toInt()
    }

    private fun unsignedByte(position: Int, limit: Int = objectLimit): Int {
        invalidIf(position < 0 || position >= limit || position >= data.size)
        return data[position].toInt() and 0xff
    }

    private fun unsignedLong(position: Int, width: Int, limit: Int = objectLimit): Long {
        invalidIf(width !in 1..8 || position < HEADER.size || position > limit - width || position > data.size - width)
        invalidIf(width == 8 && (data[position].toInt() and 0x80) != 0)
        var value = 0L
        for (index in 0 until width) value = (value shl 8) or (data[position + index].toInt() and 0xff).toLong()
        return value
    }

    private fun checkedEnd(start: Int, length: Int): Int {
        invalidIf(start < HEADER.size || length < 0 || start > objectLimit - length)
        return start + length
    }

    private fun intWidth(info: Int): Int {
        invalidIf(info !in 0..4)
        return 1 shl info
    }

    private fun invalidIf(condition: Boolean) {
        if (condition) invalid()
    }

    private fun invalid(): Nothing = throw HiroError("apple_plist_invalid")

    companion object {
        private val HEADER = "bplist00".toByteArray(Charsets.US_ASCII)
        private const val TRAILER_SIZE = 32
        private const val MAX_OBJECTS = 65_536
        private const val MAX_BYTES = 16_777_216
        private const val MAX_DEPTH = 64
        private const val APPLE_EPOCH_MILLIS = 978_307_200_000.0

        fun isBinary(data: ByteArray): Boolean = data.size >= HEADER.size &&
            data.copyOfRange(0, HEADER.size).contentEquals(HEADER)

        fun decode(data: ByteArray): Map<String, Any?> = HiroBinaryPlist(data).decode()
    }
}
