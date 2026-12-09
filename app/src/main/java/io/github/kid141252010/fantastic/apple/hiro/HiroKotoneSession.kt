// SPDX-License-Identifier: AGPL-3.0-only
// Adapted from Hiro d2c8a1ac spc.py and Kotone ed1618b6 session_key.py/movieid.py.
// Kotone Copyright (c) 2026 WorldObservationLog, MIT; notice in HiroSpc.kt.
// Modified 2026-12-09: pure Kotlin arithmetic and JCA AES, SecureRandom-only entropy.
package io.github.kid141252010.fantastic.apple.hiro

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object HiroKotoneSession {
    private val tail = HiroCrypto.unhex("80d35ce97a0fa845e68b34e1924700bd7e430cd9aa7f583516fbe4")
    private val initial = HiroCrypto.unhex("0506899edfbe481c974f0add1b1872a5")
    private val k3 = HiroCrypto.unhex("2c272cab2d8c32fcacb3a4aa37534563")
    private val sbox = HiroCrypto.unhex(
        "fd64210eba8cbfd7ee798663162bcd7a" +
            "f525c014a580520bdcd8b7137ec12f2a" +
            "56041b4cf8542ece3ba8e8f1036bedfe" +
            "583787da93b6c9500fa1356066726adf" +
            "329442e378e55fb019d9f01517b1eaa9" +
            "71730d773192cc44e2f97c059e979dc8" +
            "c3065d435c856fbc3df3d2ab09005b51" +
            "1cb85ae48338c2d3a7268e70c718cbbd" +
            "742dbe7fef57d199e66de9d09b40a3dd" +
            "cf9069ca48d4a6b9118fb4ac7bd559b2" +
            "84556765911e3f821f1d079f458d34eb" +
            "e7c6886836755346ae89f702f4413398" +
            "c512a4a2ad0a4d10b5fb08e00195223c" +
            "af3e962923ff49f6bbfaec249a0ce120" +
            "6c61289c2c76fcd64ec48bf24f47db4b" +
            "274ade308aaa6eb35e3aa08139627d1a",
    )

    fun dfunc(r2: ByteArray): ByteArray {
        if (r2.size != 21) throw HiroError("apple_fps_spc_invalid")
        val buffer = r2 + tail
        val state = initial.copyOf()
        val hash = HiroCrypto.sha1(buffer).copyOf(16)
        try {
            repeat(47) { round ->
                repeat(16) { lane ->
                    state[lane] = sbox[(state[lane].toInt() xor buffer[round].toInt()) and 0xff]
                }
            }
            val encrypted = HiroCrypto.aesEcbEncrypt(k3, hash)
            repeat(16) { encrypted[it] = (encrypted[it].toInt() xor state[it].toInt() xor buffer[47].toInt()).toByte() }
            return encrypted
        } finally {
            buffer.fill(0)
            state.fill(0)
            hash.fill(0)
        }
    }

    /** KDGenMovieId's full twist BEFORE EVERY extracted word, not java.util.Random/standard MT use. */
    fun movieId(): Long {
        val random = HiroCrypto.random(12)
        val entropy = ByteBuffer.wrap(random).order(ByteOrder.LITTLE_ENDIAN)
        val words = ArrayList<Int>(9)
        repeat(3) { words.add(entropy.int) }
        repeat(2) {
            val now = java.time.Instant.now()
            words.add(now.epochSecond.toInt())
            words.add((now.epochSecond ushr 32).toInt())
            words.add(now.nano / 1000)
        }
        var seed = 0x811c9dc5.toInt()
        words.forEachIndexed { index, word ->
            seed = (seed xor (word + index * 0x9e3779b9.toInt())) * 0x6c078965 + 1
        }
        val mt = IntArray(624)
        mt[0] = seed
        for (i in 1 until 624) mt[i] = 0x6c078965 * (mt[i - 1] xor (mt[i - 1] ushr 30)) + i
        fun twist() {
            for (i in 0 until 624) {
                val y = (mt[i] and Int.MIN_VALUE) or (mt[(i + 1) % 624] and Int.MAX_VALUE)
                // Deliberately in place: final 397 words read already-twisted entries, as Kotone.
                mt[i] = mt[(i + 397) % 624] xor (y ushr 1) xor
                    (if (y and 1 != 0) 0x9908b0df.toInt() else 0)
            }
        }
        val result = ByteArray(8)
        var position = 7
        var mti = 0
        try {
            while (position >= 0) {
                twist()
                if (mti >= 624) mti = 0
                var word = mt[mti++]
                word = word xor (word ushr 11)
                word = word xor ((word shl 7) and 0x9d2c5680.toInt())
                word = word xor ((word shl 15) and 0xefc60000.toInt())
                word = word xor (word ushr 18)
                for (shift in intArrayOf(0, 8, 16, 24)) {
                    val byte = ((word ushr shift) and 0xff) xor 0x47
                    if (byte != 0) {
                        result[position--] = byte.toByte()
                        if (position < 0) break
                    }
                }
            }
            return ByteBuffer.wrap(result).long
        } finally {
            random.fill(0)
            mt.fill(0)
            result.fill(0)
            words.fill(0)
        }
    }
}
