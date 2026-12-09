// SPDX-License-Identifier: AGPL-3.0-only
// Hiro d2c8a1ac ckc.py; Kotone ed1618b6 ckc.py.
// Kotone Copyright (c) 2026 WorldObservationLog, MIT (full notice in HiroSpc.kt).
// Modified 2026-12-09: Kotlin/JCA, bounded framing, stable errors, zeroized transient plaintext.
package io.github.kid141252010.fantastic.apple.hiro

import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest

internal class ContentKey(val key: ByteArray, val defaultIv: ByteArray, val expiresAt: Long?) : AutoCloseable {
    var isCleared: Boolean = false
        private set
    fun clear() {
        key.fill(0)
        isCleared = true
        defaultIv.fill(0)
    }
    override fun close() = clear()
}

internal class CkcMessage(val version: Long, val reserved: Long, val iv: ByteArray, val payload: ByteArray) : AutoCloseable {
    override fun close() {
        iv.fill(0)
        payload.fill(0)
    }
}

internal class CkcSlab(val tag: Long, val value: ByteArray, val total: Int)
internal class CkcSessionKeyVersion(val version: Long, val reserved: Long, val value: Long)
internal class CkcExtendedKey(
    val contentIv: ByteArray,
    val wrappedKey: ByteArray,
    val headerVersion: Long,
    val headerMagic: Long,
    val headerExtra: ByteArray,
    val extendedBlob: ByteArray,
) : AutoCloseable {
    override fun close() {
        arrayOf(contentIv, wrappedKey, headerExtra, extendedBlob).forEach { it.fill(0) }
    }
}
internal class CkcMetadata(
    val keyFormatTag: Long?,
    val sessionKeyVersion: CkcSessionKeyVersion?,
    val hdcpLevel: Long?,
    val securityLevelRequired: Long?,
    val extendedKey: CkcExtendedKey?,
) : AutoCloseable {
    override fun close() { extendedKey?.close() }
}

internal object HiroCkc {
    private val r1Tag = 0xea74c4645d5efee9uL.toLong()
    private const val KEY_TAG = 0x58b38165af0e3d5aL
    private const val EXTENDED_TAG = 0x657f8b8da628ef83L
    private const val VERSION_TAG = 0x42ca089e8e9fa924L
    private const val HDCP_TAG = 0x2e52f1530d8ddb4aL
    private const val SECURITY_TAG = 0x644cb1dac0313250L
    private const val MAX_BYTES = 4 * 1024 * 1024

    fun parseCkc(bytes: ByteArray): CkcMessage {
        if (bytes.size !in 28..MAX_BYTES) invalid()
        val input = ByteBuffer.wrap(bytes)
        val version = uint(input.int)
        val reserved = uint(input.int)
        val iv = ByteArray(16).also { input.get(it) }
        val length = uint(input.int)
        if (length % 16L != 0L || 28L + length != bytes.size.toLong()) invalid()
        return CkcMessage(version, reserved, iv, bytes.copyOfRange(28, bytes.size))
    }

    fun parseSlabs(bytes: ByteArray): List<CkcSlab> {
        if (bytes.size > MAX_BYTES) invalid()
        val input = ByteBuffer.wrap(bytes)
        val result = ArrayList<CkcSlab>()
        try {
            while (input.hasRemaining()) {
                if (input.remaining() < 16) invalid()
                val tag = input.long
                val total = uint(input.int)
                val length = uint(input.int)
                if (total % 16L != 0L || length > total || total > input.remaining().toLong()) invalid()
                val value = ByteArray(length.toInt()).also { input.get(it) }
                result.add(CkcSlab(tag, value, total.toInt()))
                input.position(input.position() + (total - length).toInt())
            }
            return result
        } catch (error: HiroError) {
            result.forEach { it.value.fill(0) }
            throw error
        }
    }

    fun parseSessionKeyVersion(bytes: ByteArray): CkcSessionKeyVersion {
        if (bytes.size != 16) invalid()
        val input = ByteBuffer.wrap(bytes)
        return CkcSessionKeyVersion(uint(input.int), uint(input.int), input.long)
    }

    fun parseExtendedKey(bytes: ByteArray): CkcExtendedKey {
        if (bytes.size < 72 || bytes.size > MAX_BYTES) invalid()
        val input = ByteBuffer.wrap(bytes)
        val primaryLength = uint(input.int)
        val extendedLength = uint(input.int)
        if (primaryLength != 32L || 72L + extendedLength != bytes.size.toLong()) invalid()
        val iv = ByteArray(16).also { input.get(it) }
        val key = ByteArray(16).also { input.get(it) }
        val version = uint(input.int)
        val magic = uint(input.int)
        val extra = ByteArray(24).also { input.get(it) }
        val blob = ByteArray(extendedLength.toInt()).also { input.get(it) }
        return CkcExtendedKey(iv, key, version, magic, extra, blob)
    }

    fun inspectSlabs(slabs: List<CkcSlab>): CkcMetadata {
        val tags = slabs.associateBy { it.tag } // Kotone resolves duplicates to the last slab.
        val format = when {
            KEY_TAG in tags -> KEY_TAG
            EXTENDED_TAG in tags -> EXTENDED_TAG
            else -> null
        }
        val version = tags[VERSION_TAG]?.let { parseSessionKeyVersion(it.value) }
        val hdcp = tags[HDCP_TAG]?.value?.takeIf { it.size == 16 }?.let { ByteBuffer.wrap(it).long }
        val security = tags[SECURITY_TAG]?.value?.takeIf { it.size == 16 }?.let { ByteBuffer.wrap(it, 8, 8).long }
        val extended = if (format == EXTENDED_TAG) parseExtendedKey(tags.getValue(EXTENDED_TAG).value) else null
        return CkcMetadata(format, version, hdcp, security, extended)
    }

    fun decryptSlabs(message: CkcMessage, materials: SpcMaterials): List<CkcSlab> {
        if (materials.isCleared || materials.r1.size != 44 || materials.antiReplaySeed.size != 16 ||
            message.iv.size != 16 || message.payload.isEmpty() || message.payload.size % 16 != 0 ||
            message.payload.size > MAX_BYTES
        ) invalid()
        val hash = HiroCrypto.sha1(materials.r1)
        val digestKey = hash.copyOf(16)
        var wrapKey: ByteArray? = null
        var plain: ByteArray? = null
        var slabs: List<CkcSlab>? = null
        try {
            wrapKey = HiroCrypto.aesEcbEncrypt(digestKey, materials.antiReplaySeed)
            plain = HiroCrypto.aesCbcDecrypt(wrapKey, message.iv, message.payload)
            val parsed = parseSlabs(plain)
            slabs = parsed
            // R1 is optional in Kotone; when supplied it MUST echo the original challenge.
            val echoedR1 = parsed.lastOrNull { it.tag == r1Tag }
            if (echoedR1 != null && !MessageDigest.isEqual(echoedR1.value, materials.r1)) {
                throw HiroError("apple_fps_ckc_r1_mismatch")
            }
            return parsed
        } catch (error: HiroError) {
            slabs?.forEach { it.value.fill(0) }
            throw error
        } catch (_: GeneralSecurityException) {
            slabs?.forEach { it.value.fill(0) }
            throw HiroError("apple_fps_ckc_crypto_failed")
        } finally {
            hash.fill(0)
            digestKey.fill(0)
            wrapKey?.fill(0)
            plain?.fill(0)
        }
    }

    fun unwrapCkc(message: CkcMessage, materials: SpcMaterials): ContentKey {
        if (materials.sk.size != 16) invalid()
        val slabs = decryptSlabs(message, materials)
        try {
            val encrypted = slabs.lastOrNull { it.tag == KEY_TAG }?.value
            if (encrypted == null) {
                // Pinned Kotone parses but explicitly rejects the extended VIDEO key format
                // for generic/audio unwrap. Do not invent a decrypt algorithm for it.
                val meta = inspectSlabs(slabs)
                try {
                    if (meta.extendedKey != null) throw HiroError("apple_fps_ckc_extended_key")
                    throw HiroError("apple_fps_ckc_key_missing")
                } finally {
                    meta.close()
                }
            }
            if (encrypted.size != 32) invalid()
            val wrapped = encrypted.copyOfRange(16, 32)
            try {
                val key = HiroCrypto.aesEcbDecrypt(materials.sk, wrapped)
                // Neither Hiro nor Kotone interprets DurationCK as a wall-clock expiry.
                // Subscription expiry is enforced by the owning runtime authorization cache.
                return ContentKey(key, encrypted.copyOfRange(0, 16), null)
            } finally {
                wrapped.fill(0)
            }
        } catch (_: GeneralSecurityException) {
            throw HiroError("apple_fps_ckc_crypto_failed")
        } finally {
            slabs.forEach { it.value.fill(0) }
        }
    }

    private fun uint(value: Int): Long = value.toLong() and 0xffffffffL
    private fun invalid(): Nothing = throw HiroError("apple_fps_ckc_invalid")
}
