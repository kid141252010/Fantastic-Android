// SPDX-License-Identifier: AGPL-3.0-only
// Adapted from Hiro (d2c8a1ac), media.py; Kotlin modification 2026-12-09.
package io.github.kid141252010.fantastic.apple.hiro

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class HiroSubsample(val clearBytes: Int, val encryptedBytes: Int)

internal class HiroSampleMetadata(
    val sampleIndex: Int,
    val iv: ByteArray?,
    val cryptBlocks: Int,
    val skipBlocks: Int,
    val subsamples: List<HiroSubsample>,
) {
    fun clear() { iv?.fill(0) }
}

/** HSC1 is a bounded, big-endian Binder metadata envelope, never a key envelope. */
internal object HiroSampleMetadataCodec {
    private const val MAGIC = 0x48534331
    private const val MAX_BYTES = 1024 * 1024
    private const val MAX_SAMPLES = 65536

    fun validate(samples: List<HiroSampleMetadata>, sizes: IntArray) {
        if (samples.size != sizes.size || samples.size > MAX_SAMPLES) fail()
        samples.forEachIndexed { index, sample ->
            if (sample.sampleIndex != index || sizes[index] < 0 ||
                sample.iv?.size?.let { it != 8 && it != 16 } == true ||
                sample.cryptBlocks !in 0..15 || sample.skipBlocks !in 0..15 ||
                sample.subsamples.size > 65535
            ) fail()
            var consumed = 0L
            sample.subsamples.forEach { pair ->
                if (pair.clearBytes < 0 || pair.encryptedBytes < 0) fail()
                consumed += pair.clearBytes.toLong() + pair.encryptedBytes.toLong()
                if (consumed > sizes[index].toLong()) fail()
            }
            // A remainder after the final subsample is clear, exactly as Hiro.
        }
    }

    fun encode(samples: List<HiroSampleMetadata>, sizes: IntArray): ByteArray {
        validate(samples, sizes)
        var length = 8L
        samples.forEach { length += 9L + (it.iv?.size ?: 0) + 8L * it.subsamples.size }
        if (length > MAX_BYTES) fail()
        val out = ByteBuffer.allocate(length.toInt()).order(ByteOrder.BIG_ENDIAN)
        out.putInt(MAGIC).putInt(samples.size)
        samples.forEach { sample ->
            out.putInt(sample.sampleIndex).put((sample.iv?.size ?: 0).toByte())
            sample.iv?.let { out.put(it) }
            out.put(sample.cryptBlocks.toByte()).put(sample.skipBlocks.toByte())
                .putShort(sample.subsamples.size.toShort())
            sample.subsamples.forEach { out.putInt(it.clearBytes).putInt(it.encryptedBytes) }
        }
        return out.array()
    }

    fun decode(bytes: ByteArray, sizes: IntArray): List<HiroSampleMetadata> {
        if (bytes.size !in 8..MAX_BYTES) fail()
        val input = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        if (input.int != MAGIC) fail()
        val count = input.int.toLong() and 0xffffffffL
        if (count != sizes.size.toLong() || count > MAX_SAMPLES || count * 9L > input.remaining()) fail()
        val samples = ArrayList<HiroSampleMetadata>(count.toInt())
        repeat(count.toInt()) { index ->
            if (input.remaining() < 9) fail()
            val sampleIndex = input.int
            val mode = input.get().toInt() and 0xff
            if (sampleIndex != index || (mode != 0 && mode != 8 && mode != 16) || input.remaining() < mode + 4) fail()
            val iv = if (mode == 0) null else ByteArray(mode).also { input.get(it) }
            val crypt = input.get().toInt() and 0xff
            val skip = input.get().toInt() and 0xff
            val pairs = input.short.toInt() and 0xffff
            if (pairs.toLong() * 8 > input.remaining()) fail()
            val subsamples = ArrayList<HiroSubsample>(pairs)
            repeat(pairs) { subsamples.add(HiroSubsample(input.int, input.int)) }
            samples.add(HiroSampleMetadata(sampleIndex, iv, crypt, skip, subsamples))
        }
        if (input.hasRemaining()) fail()
        validate(samples, sizes)
        return samples
    }

    /** Complete segment validation, without modifying either metadata or ciphertext. */
    fun validateSegment(
        buffer: ByteBuffer,
        byteCount: Int,
        offsets: IntArray,
        sizes: IntArray,
        samples: List<HiroSampleMetadata>,
    ) {
        validate(samples, sizes)
        if (buffer.isReadOnly || byteCount < 0 || byteCount > buffer.limit() || offsets.size != sizes.size) fail()
        var previousEnd = 0L
        offsets.forEachIndexed { index, offset ->
            val end = offset.toLong() + sizes[index].toLong()
            if (offset < 0 || offset.toLong() < previousEnd || end > byteCount.toLong()) fail()
            previousEnd = end
        }
    }

    private fun fail(): Nothing = throw HiroError("apple_fps_metadata_invalid")
}
