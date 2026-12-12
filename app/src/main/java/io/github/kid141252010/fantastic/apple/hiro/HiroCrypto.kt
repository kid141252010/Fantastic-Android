/* SPDX-License-Identifier: AGPL-3.0-only
 * Hiro protocol primitives, WorldObservationLog.
 * Modified for Fantastic-Android: Kotlin/JCA port, 2026-12-09.
 */
package io.github.kid141252010.fantastic.apple.hiro

import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

/** Only fixed local diagnostics cross the service boundary. */
internal enum class HiroNetworkFailure(val stage: String) {
    Certificate("hiro_sms_certificate"),
    Tls("hiro_sms_tls"),
    Dns("hiro_sms_dns"),
    Timeout("hiro_sms_timeout"),
    Connect("hiro_sms_connect"),
    Io("hiro_sms_io"),
}

internal class HiroError(
    val diagnostic: String,
    val httpStatus: Int = 0,
    val networkFailure: HiroNetworkFailure? = null,
) : java.io.IOException(diagnostic)

internal object HiroCrypto {
    private val random = SecureRandom()
    fun random(size: Int): ByteArray {
        require(size in 0..1048576)
        return ByteArray(size).also(random::nextBytes)
    }
    fun sha1(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(data)
    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
    fun hmacSha1(key: ByteArray, data: ByteArray): ByteArray = hmac("HmacSHA1", key, data)
    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray = hmac("HmacSHA256", key, data)
    private fun hmac(algorithm: String, key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance(algorithm).run {
        init(SecretKeySpec(key, algorithm)); doFinal(data)
    }
    fun aesEcbEncrypt(key: ByteArray, data: ByteArray): ByteArray = aes(key, null, data, Cipher.ENCRYPT_MODE)
    fun aesEcbDecrypt(key: ByteArray, data: ByteArray): ByteArray = aes(key, null, data, Cipher.DECRYPT_MODE)
    fun aesCbcEncrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray = aes(key, iv, data, Cipher.ENCRYPT_MODE)
    fun aesCbcDecrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray = aes(key, iv, data, Cipher.DECRYPT_MODE)
    private fun aes(key: ByteArray, iv: ByteArray?, data: ByteArray, mode: Int): ByteArray {
        require(key.size == 16 && data.size % 16 == 0 && (iv == null || iv.size == 16))
        return Cipher.getInstance(if (iv == null) "AES/ECB/NoPadding" else "AES/CBC/NoPadding").run {
            if (iv == null) init(mode, SecretKeySpec(key, "AES"))
            else init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            doFinal(data)
        }
    }
    /** RFC 4493 AES-CMAC; no provider-specific CMAC extension is required. */
    fun cmac(key: ByteArray, data: ByteArray): ByteArray {
        require(key.size == 16)
        fun doubled(input: ByteArray): ByteArray {
            val out = ByteArray(16)
            var carry = 0
            for (i in 15 downTo 0) {
                val value = input[i].toInt() and 255
                out[i] = ((value shl 1) or carry).toByte()
                carry = value ushr 7
            }
            if (carry != 0) out[15] = (out[15].toInt() xor 0x87).toByte()
            return out
        }
        val l = aesEcbEncrypt(key, ByteArray(16))
        val k1 = doubled(l)
        val k2 = doubled(k1)
        val blocks = maxOf(1, (data.size + 15) / 16)
        var chain = ByteArray(16)
        val block = ByteArray(16)
        try {
            for (i in 0 until blocks) {
                block.fill(0)
                val start = i * 16
                val count = minOf(16, data.size - start).coerceAtLeast(0)
                if (count > 0) data.copyInto(block, 0, start, start + count)
                if (i == blocks - 1) {
                    val complete = data.isNotEmpty() && count == 16
                    if (!complete) block[count] = 0x80.toByte()
                    val subkey = if (complete) k1 else k2
                    for (j in 0..15) block[j] = (block[j].toInt() xor subkey[j].toInt()).toByte()
                }
                for (j in 0..15) block[j] = (block[j].toInt() xor chain[j].toInt()).toByte()
                val next = aesEcbEncrypt(key, block)
                chain.fill(0)
                chain = next
            }
            return chain
        } finally {
            l.fill(0); k1.fill(0); k2.fill(0); block.fill(0)
        }
    }
    fun rsaOaepEncrypt(key: PublicKey, data: ByteArray): ByteArray = rsaOaep(key, data, "SHA-1", MGF1ParameterSpec.SHA1)
    // Kotone SPC v2/v3 explicitly uses SHA-256 for both OAEP and MGF1.
    fun rsaOaepSha256Encrypt(key: PublicKey, data: ByteArray): ByteArray = rsaOaep(key, data, "SHA-256", MGF1ParameterSpec.SHA256)
    private fun rsaOaep(key: PublicKey, data: ByteArray, digest: String, mgf: MGF1ParameterSpec): ByteArray =
        Cipher.getInstance("RSA/ECB/OAEPPadding").run {
            init(Cipher.ENCRYPT_MODE, key, OAEPParameterSpec(digest, "MGF1", mgf, PSource.PSpecified.DEFAULT), random)
            doFinal(data)
        }
    fun hex(data: ByteArray): String = buildString(data.size * 2) {
        val digits = "0123456789abcdef"
        for (byte in data) { val value = byte.toInt() and 255; append(digits[value ushr 4]); append(digits[value and 15]) }
    }
    fun unhex(text: String): ByteArray {
        require(text.length % 2 == 0)
        return ByteArray(text.length / 2) { i ->
            val a = text[i * 2].digitToIntOrNull(16) ?: throw HiroError("apple_profile_invalid")
            val b = text[i * 2 + 1].digitToIntOrNull(16) ?: throw HiroError("apple_profile_invalid")
            ((a shl 4) or b).toByte()
        }
    }
    fun b64(data: ByteArray): String = Base64.getEncoder().encodeToString(data)
    fun unb64(text: String): ByteArray = Base64.getDecoder().decode(text.filterNot(Char::isWhitespace))
}
