// SPDX-License-Identifier: AGPL-3.0-only
// Adapted from Hiro d2c8a1ac, media.py:149-196. Kotlin modification 2026-12-09.
package io.github.kid141252010.fantastic.apple.hiro

import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/** CBCS only: key acquisition, MP4 scanning and shared-memory publication belong to callers. */
internal object HiroCbcs {
    /** Call once for all samples/keys before any segment write or decryption. */
    fun validateSegment(
        buffer: ByteBuffer,
        byteCount: Int,
        offsets: IntArray,
        sizes: IntArray,
        keys: List<ContentKey>,
        samples: List<HiroSampleMetadata>,
    ) {
        HiroSampleMetadataCodec.validateSegment(buffer, byteCount, offsets, sizes, samples)
        if (keys.size != samples.size) fail()
        samples.forEachIndexed { index, sample -> validateKey(keys[index], sample) }
    }

    fun decryptSample(buffer: ByteBuffer, offset: Int, size: Int, key: ContentKey, sample: HiroSampleMetadata) {
        // Also validate standalone invocations without requiring a segment-relative sampleIndex of zero.
        if (sample.sampleIndex < 0 || buffer.isReadOnly || offset < 0 || size < 0 ||
            offset.toLong() + size > buffer.limit().toLong() ||
            sample.cryptBlocks !in 0..15 || sample.skipBlocks !in 0..15 || sample.subsamples.size > 65535
        ) fail()
        var consumed = 0L
        sample.subsamples.forEach {
            if (it.clearBytes < 0 || it.encryptedBytes < 0) fail()
            consumed += it.clearBytes.toLong() + it.encryptedBytes
            if (consumed > size.toLong()) fail()
        }
        validateKey(key, sample)
        val rawIv = sample.iv ?: key.defaultIv
        val iv = rawIv.copyOf(16) // 8-byte sample IVs have a zero-filled low half.
        val chain = ByteArray(16)
        val encrypted = ByteArray(16)
        val plain = ByteArray(16)
        val cipher = try {
            Cipher.getInstance("AES/ECB/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key.key, "AES"))
            }
        } catch (_: GeneralSecurityException) {
            iv.fill(0)
            fail()
        }
        try {
            fun region(start: Int, length: Int) {
                iv.copyInto(chain) // Reset for EACH protected subsample, not just each sample.
                val blocks = length / 16
                var block = 0
                while (block < blocks) {
                    val crypt = if (sample.cryptBlocks == 0 || sample.skipBlocks == 0) {
                        blocks - block
                    } else {
                        minOf(sample.cryptBlocks, blocks - block)
                    }
                    repeat(crypt) {
                        val at = start + block * 16
                        repeat(16) { j -> encrypted[j] = buffer.get(at + j) }
                        cipher.doFinal(encrypted, 0, 16, plain, 0)
                        repeat(16) { j -> buffer.put(at + j, (plain[j].toInt() xor chain[j].toInt()).toByte()) }
                        encrypted.copyInto(chain) // Skipped plaintext blocks do not advance CBC state.
                        block++
                    }
                    if (sample.cryptBlocks != 0 && sample.skipBlocks != 0) {
                        block += minOf(sample.skipBlocks, blocks - block)
                    }
                }
                // Partial final AES blocks and skipped pattern blocks remain unchanged.
            }
            if (sample.subsamples.isEmpty()) {
                region(offset, size)
            } else {
                var cursor = offset
                sample.subsamples.forEach {
                    cursor += it.clearBytes
                    region(cursor, it.encryptedBytes)
                    cursor += it.encryptedBytes
                }
            }
        } catch (_: GeneralSecurityException) {
            fail()
        } finally {
            iv.fill(0)
            chain.fill(0)
            encrypted.fill(0)
            plain.fill(0)
        }
    }

    private fun validateKey(key: ContentKey, sample: HiroSampleMetadata) {
        if (key.isCleared || key.key.size != 16 || (sample.iv ?: key.defaultIv).size !in intArrayOf(8, 16) ||
            key.expiresAt?.let { it <= System.currentTimeMillis() } == true
        ) fail()
    }

    private fun fail(): Nothing = throw HiroError("apple_cbc_error")
}
