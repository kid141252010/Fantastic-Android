// SPDX-License-Identifier: AGPL-3.0-only
// Kotlin adaptation of Hiro deprecated/srp.py and gsa.py (WorldObservationLog, 44e657c).
package io.github.kid141252010.fantastic.apple.hiro

import java.math.BigInteger
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** One ephemeral exchange per Apple authentication round. */
internal class HiroSmsSrp {
    private companion object {
        val modulus = BigInteger(
            "AC6BDB41324A9A9BF166DE5E1389582FAF72B6651987EE07FC3192943DB56050A37329CBB4A099ED8193E0757767A1" +
            "3DD52312AB4B03310DCD7F48A9DA04FD50E8083969EDB767B0CF6095179A163AB3661A05FBD5FAAAE82918A9962F0B" +
            "93B855F97993EC975EEAA80D740ADBF4FF747359D041D5C33EA71D281E446B14773BCA97B43A23FB801676BD207A43" +
            "6C6481F1D2B9078717461A5B9D32E688F87748544523B524B0D57D5EA77A2775D2ECFA032CFBDBF52FB37861602790" +
            "04E57AE6AF874E7303CE53299CCC041C7BC308D82A5698F3A8D0C38271AE35F8E9DBFBB694B5C803D89F7AE435DE23" +
            "6D525F54759B65E372FCD68EF20FA7111F9E4AFF73",
            16,
        )
        val generator = BigInteger.valueOf(2)
        val paddedGenerator = ByteArray(256).apply { this[lastIndex] = 2 }
    }

    private fun BigInteger.bytes(): ByteArray = toByteArray().let {
        if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it
    }

    private fun hash(vararg parts: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").apply { parts.forEach { update(it) } }.digest()

    private val secret = BigInteger(1, HiroCrypto.random(32)).also { require(it.signum() > 0) }
    val publicValue = generator.modPow(secret, modulus).bytes()

    // The password digest is binary. PBEKeySpec would reinterpret it as characters.
    private fun derive(password: String, salt: ByteArray, rounds: Int, protocol: String): ByteArray {
        require(password.length in 1..4096 && rounds in 1..1_000_000 && salt.size in 1..1024)
        require(protocol == "s2k" || protocol == "s2k_fo")
        val digest = password.toByteArray().let { try { hash(it) } finally { it.fill(0) } }
        val key = if (protocol == "s2k") digest else HiroCrypto.hex(digest).toByteArray()
        val mac = Mac.getInstance("HmacSHA256")
        try { mac.init(SecretKeySpec(key, "HmacSHA256")) } finally { key.fill(0); digest.fill(0) }
        val block = mac.doFinal(salt + byteArrayOf(0, 0, 0, 1))
        val derived = block.copyOf()
        repeat(rounds - 1) {
            mac.update(block)
            mac.doFinal(block, 0)
            for (i in derived.indices) derived[i] = (derived[i].toInt() xor block[i].toInt()).toByte()
        }
        block.fill(0)
        return derived
    }

    fun complete(
        username: String,
        password: String,
        initial: Map<String, Any?>,
        submit: (ByteArray) -> Map<String, Any?>,
    ): Map<String, Any?> {
        val salt = hiroBinary(initial, "s", "apple_sms_session_failed")
        val publicBytes = hiroBinary(initial, "B", "apple_sms_session_failed")
        require(publicBytes.size in 1..256)
        val server = BigInteger(1, publicBytes)
        require(server.signum() > 0 && server < modulus)
        val scramble = BigInteger(1, hash(publicValue, server.bytes()))
        require(scramble.signum() > 0)
        val key = derive(password, salt, initial["i"].hiroString().toInt(), initial["sp"].hiroString())
        val x = try { BigInteger(1, hash(salt, hash(byteArrayOf(58), key))) } finally { key.fill(0) }
        val k = BigInteger(1, hash(modulus.bytes(), paddedGenerator))
        val base = (server - k * generator.modPow(x, modulus)).mod(modulus)
        require(base.signum() > 0)
        val shared = base.modPow(secret + scramble * x, modulus).bytes()
        val sessionKey = try { hash(shared) } finally { shared.fill(0) }
        try {
            val mixed = hiroXor(hash(modulus.bytes()), hash(paddedGenerator))
            val proof = hash(mixed, hash(username.toByteArray()), salt, publicValue, server.bytes(), sessionKey)
            val expected = hash(publicValue, proof, sessionKey)
            val response = try { submit(proof) } finally { proof.fill(0) }
            require(MessageDigest.isEqual(expected, hiroBinary(response, "M2", "apple_sms_session_failed")))
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            val aesKey = HiroCrypto.hmacSha256(sessionKey, "extra data key:".toByteArray())
            val iv = HiroCrypto.hmacSha256(sessionKey, "extra data iv:".toByteArray())
            try {
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(iv, 0, 16))
            } finally { aesKey.fill(0); iv.fill(0) }
            val clear = cipher.doFinal(hiroBinary(response, "spd", "apple_sms_session_failed"))
            return try {
                val start = clear.indexOfFirst { it.toInt() > 32 }
                if (start >= 0 && start + 6 <= clear.size && String(clear, start, 6, Charsets.US_ASCII) == "<dict>") {
                    val xml = "<plist>".toByteArray() + clear + "</plist>".toByteArray()
                    try { HiroPlist.decode(xml) } finally { xml.fill(0) }
                } else HiroPlist.decode(clear)
            } finally { clear.fill(0) }
        } finally { sessionKey.fill(0) }
    }
}
