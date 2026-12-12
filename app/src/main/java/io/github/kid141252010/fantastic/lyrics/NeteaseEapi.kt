package io.github.kid141252010.fantastic.lyrics

import java.io.ByteArrayInputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * 网易云移动端接口的请求与响应加解密。
 *
 * 独立于账号客户端：这里只做匿名歌词与检索请求，不携带任何登录凭据。
 */
internal object NeteaseEapi {
    private const val KEY = "e82ckenh8dichen8"
    private const val MAGIC = "36cd479b6b5"
    private const val MAX_DECODED_BYTES = 4 * 1024 * 1024

    fun encrypt(path: String, body: String): String {
        val digest = MessageDigest.getInstance("MD5")
            .digest("nobody${path}use${body}md5forencrypt".toByteArray(Charsets.UTF_8))
            .hex()
        val plain = "$path-$MAGIC-$body-$MAGIC-$digest"
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(KEY.toByteArray(Charsets.UTF_8), "AES"))
        return cipher.doFinal(plain.toByteArray(Charsets.UTF_8)).hex(uppercase = true)
    }

    /** 响应体解密；解密后若为 gzip 则再解压。 */
    fun decrypt(bytes: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(KEY.toByteArray(Charsets.UTF_8), "AES"))
        val decoded = try {
            cipher.doFinal(bytes)
        } catch (error: GeneralSecurityException) {
            throw DirectLyricFailure("ncm", "call", DirectLyricFailure.Kind.Decode, "响应解密失败")
        }
        if (decoded.size >= 2 && decoded[0] == 0x1f.toByte() && decoded[1] == 0x8b.toByte()) {
            return GZIPInputStream(ByteArrayInputStream(decoded)).use { stream ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_DECODED_BYTES) {
                        throw DirectLyricFailure("ncm", "call", DirectLyricFailure.Kind.Oversize, "解密结果超过大小上限")
                    }
                    output.write(buffer, 0, read)
                }
                output.toByteArray()
            }
        }
        return decoded
    }

    private fun ByteArray.hex(uppercase: Boolean = false): String {
        val alphabet = if (uppercase) "0123456789ABCDEF" else "0123456789abcdef"
        val output = CharArray(size * 2)
        for (index in indices) {
            val value = this[index].toInt() and 0xff
            output[index * 2] = alphabet[value ushr 4]
            output[index * 2 + 1] = alphabet[value and 15]
        }
        return output.concatToString()
    }
}
