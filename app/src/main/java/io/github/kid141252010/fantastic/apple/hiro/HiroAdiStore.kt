// SPDX-License-Identifier: AGPL-3.0-only
// Adapted from Hiro d2c8a1ac40df9522bea47c8dadd5cf040bdd86cf:
// auth/{adi_core,adi_arithmetic,adi_store,adi_state,backend,parameters}.py.
// Modified 2026-12-09: pure Kotlin PROFILE_STORE-only implementation.
package io.github.kid141252010.fantastic.apple.hiro

import java.nio.ByteBuffer
import java.security.MessageDigest

internal fun ByteArray.u(i: Int): Int = this[i].toInt() and 255
internal fun hiroCheck(ok: Boolean, diagnostic: String = "apple_profile_provision_failed") {
    if (!ok) throw HiroError(diagnostic)
}
internal fun hiroXor(a: ByteArray, b: ByteArray): ByteArray {
    hiroCheck(a.size == b.size)
    return ByteArray(a.size) { (a.u(it) xor b.u(it)).toByte() }
}
internal fun hiroLinear(basis: ByteArray, value: Int): Int {
    var out = 0
    for (bit in 0..7) if (value and (1 shl bit) != 0) out = out xor basis.u(bit)
    return out
}
internal class HiroReader(val data: ByteArray) {
    var cursor = 0
    fun bytes(size: Int): ByteArray {
        hiroCheck(size >= 0 && size <= data.size - cursor)
        val value = data.copyOfRange(cursor, cursor + size)
        cursor += size
        return value
    }
    fun byte(): Int { hiroCheck(cursor < data.size); return data.u(cursor++) }
    fun word(): Int = (byte() shl 24) or (byte() shl 16) or (byte() shl 8) or byte()
}
internal data class HiroMatrixColumn(val source: Int, val rowMask: Int, val map: ByteArray)
internal data class HiroMatrixCodec(val offset: Int, val basis: ByteArray, val columns: List<HiroMatrixColumn>)
internal fun hiroMatrices(encoded: ByteArray, codecs: List<HiroMatrixCodec>): List<ByteArray> {
    hiroCheck(encoded.size == 64)
    return codecs.map { codec ->
        codec.basis.copyOf().also { basis ->
            for (column in codec.columns) {
                val image = hiroLinear(column.map, encoded.u(column.source))
                for (bit in 0..7) if (column.rowMask and (1 shl bit) != 0) {
                    basis[bit] = (basis.u(bit) xor image).toByte()
                }
            }
        }
    }
}
internal object HiroAesSchedule {
    fun multiply(left: Int, right: Int): Int {
        var a = left and 255
        var b = right and 255
        var out = 0
        while (b != 0) {
            if (b and 1 != 0) out = out xor a
            a = ((a shl 1) xor (if (a and 128 != 0) 0x1b else 0)) and 255
            b = b ushr 1
        }
        return out
    }
    fun expand(key: ByteArray): List<ByteArray> {
        hiroCheck(key.size == 16)
        val rounds = mutableListOf(key.copyOf())
        var constant = 1
        repeat(10) {
            val previous = rounds.last()
            val transformed = intArrayOf(HiroAuthTables.sbox.u(previous.u(13)) xor constant,
                HiroAuthTables.sbox.u(previous.u(14)), HiroAuthTables.sbox.u(previous.u(15)),
                HiroAuthTables.sbox.u(previous.u(12)))
            val current = ByteArray(16)
            for (i in 0..15) current[i] = (previous.u(i) xor if (i < 4) transformed[i] else current.u(i - 4)).toByte()
            rounds.add(current)
            constant = multiply(constant, 2)
        }
        return rounds
    }
    fun reverse(current: ByteArray, rounds: Int = 10): ByteArray {
        hiroCheck(current.size == 16 && rounds in 1..10)
        var key = current.copyOf()
        for (round in rounds downTo 1) {
            val previous = ByteArray(16)
            for (i in 4..15) previous[i] = (key.u(i) xor key.u(i - 4)).toByte()
            val transformed = intArrayOf(HiroAuthTables.sbox.u(previous.u(13)) xor HiroAuthTables.rcon.u(round),
                HiroAuthTables.sbox.u(previous.u(14)), HiroAuthTables.sbox.u(previous.u(15)),
                HiroAuthTables.sbox.u(previous.u(12)))
            for (i in 0..3) previous[i] = (key.u(i) xor transformed[i]).toByte()
            key.fill(0)
            key = previous
        }
        return key
    }
}
internal class HiroAdiState(
    val profileData: ByteArray,
    val secondary: ByteArray,
    val encryptedSeed: ByteArray,
    val extraData: ByteArray = ByteArray(8),
    val option: Int? = null,
) {
    init { hiroCheck(profileData.size == 60 && secondary.size == 272 && encryptedSeed.size == 32 && extraData.size == 8) }
    fun clear() { profileData.fill(0); secondary.fill(0); encryptedSeed.fill(0); extraData.fill(0) }
    fun seed(): ByteArray = HiroCrypto.aesCbcDecrypt(
        HiroAuthTables.state.copyOfRange(92, 108), HiroAuthTables.state.copyOfRange(108, 124), encryptedSeed)
}
internal object HiroAdiStore {
    fun decodeSecondary(ciphertext: ByteArray): ByteArray {
        hiroCheck(ciphertext.size == 272)
        val p = HiroAuthTables.store
        val key = p.copyOfRange(0, 16)
        var previous = p.copyOfRange(16, 32)
        val out = ByteArray(272)
        for (offset in ciphertext.indices step 16) {
            val block = ciphertext.copyOfRange(offset, offset + 16)
            val plain = HiroCrypto.aesEcbDecrypt(key, block)
            for (i in 0..15) {
                val v = plain.u(i) xor previous.u(i) xor p.u(32 + i)
                out[offset + (i xor 3)] = hiroLinear(p.copyOfRange(48 + 8 * (i % 4), 56 + 8 * (i % 4)), v).toByte()
            }
            previous = block
            plain.fill(0)
        }
        key.fill(0)
        return out
    }
    fun deviceKey(ciphertext: ByteArray): ByteArray {
        val secondary = decodeSecondary(ciphertext)
        try {
            val maps = hiroMatrices(secondary.copyOfRange(208, 272), HiroAuthTables.storeCodecs)
            val wordMask = byteArrayOf(0x7e, 0x20, 0xb9.toByte(), 0x8b.toByte())
            var state = 0xc84575c4.toInt()
            for (i in wordMask.indices) {
                state = state xor (state shl 13); state = state xor (state ushr 17); state = state xor (state shl 5)
                wordMask[i] = (wordMask.u(i) xor (state and 255)).toByte()
            }
            val last = ByteArray(16)
            for (i in 0..15) {
                val pos = 160 + i
                val encoded = secondary.u(pos) xor secondary.u(176 + pos % 32) xor wordMask.u(i % 4) xor HiroAuthTables.encodedOffsets.u(i)
                val intermediate = hiroLinear(maps[i % 4], encoded)
                last[i xor 3] = (hiroLinear(HiroAuthTables.keyOutputMaps.copyOfRange(8 * (i % 4), 8 * (i % 4) + 8), intermediate) xor HiroAuthTables.decodedOffsets.u(i)).toByte()
            }
            return HiroAesSchedule.reverse(last).also { last.fill(0) }
        } finally { secondary.fill(0) }
    }
    private fun rotate(x: Int, n: Int) = Integer.rotateRight(x, n)
    fun arithmeticHash(message: ByteArray): ByteArray {
        var state = HiroAuthTables.arithmeticInitial.copyOf()
        val padded = ByteArray(((message.size.toLong() + 9 + 63) / 64 * 64).toInt())
        message.copyInto(padded)
        padded[message.size] = 0x80.toByte()
        ByteBuffer.wrap(padded, padded.size - 8, 8).putLong(message.size.toLong() * 8)
        for (offset in padded.indices step 64) {
            val words = IntArray(64)
            val input = ByteBuffer.wrap(padded, offset, 64)
            for (i in 0..15) words[i] = input.int
            for (i in 16..63) {
                val f = words[i - 15]; val t = words[i - 2]
                val first = rotate(f, 7) + rotate(f, 18) - (f ushr 3)
                val second = rotate(t, 17) - rotate(t, 19) - (t ushr 10)
                words[i] = words[i - 7] - words[i - 16] + (first xor second)
            }
            val initial = state.copyOf()
            for (i in 0..63) {
                val a=state[0]; val b=state[1]; val c=state[2]; val d=state[3]
                val e=state[4]; val f=state[5]; val g=state[6]; val h=state[7]
                val first = h + rotate(e,25) + (rotate(e,6) xor rotate(e,11)) + 2*g + e + (f xor e) + words[i] + HiroAuthTables.arithmeticRounds[i]
                val second = c-a-(a xor c)+2*b+rotate(a,2)-rotate(a,13)-rotate(a,22)
                state = intArrayOf(first+second,a,b,c,d+first,e,f,g)
            }
            state = intArrayOf(state[0]-initial[0],state[1]-initial[1],state[2]-initial[2],state[3]+initial[3],state[4]-initial[4],state[5]+initial[5],state[6] xor initial[6],state[7] xor initial[7])
        }
        padded.fill(0)
        return ByteBuffer.allocate(32).also { b -> state.forEach { b.putInt(it) } }.array()
    }
    fun otp(seed: ByteArray, counter: Long, deviceKey: ByteArray): ByteArray {
        hiroCheck(seed.size == 32 && deviceKey.size == 16 && counter in 0..0xffffffffL)
        val digest = arithmeticHash(seed)
        val expanded = ByteArray(64) { i -> (digest.u((5*i+7)%32) xor ((digest.u((5*i*i+9)%32)+42) and 255)).toByte() }
        val counterMessage = ByteArray(55)
        val moduli = intArrayOf(0xbfd6e222.toInt(),0xab5d4239.toInt(),0x854d91da.toInt(),0xbdb8f5ee.toInt())
        var state = 0x3c0d2741
        for (i in moduli.indices) {
            state=state xor (state shl 13); state=state xor (state ushr 17); state=state xor (state shl 5)
            val modulus = (moduli[i] xor state).toLong() and 0xffffffffL
            val remainder = counter % modulus
            counterMessage[i*2]=(remainder ushr 8).toByte(); counterMessage[i*2+1]=remainder.toByte()
        }
        var rolling=0x6b532d89
        for (i in 0 until seed.size*3) {
            val destination=(i+7)%55
            val mixed=(((rolling xor 0x1a) and 255)+seed.u((i*2+1)%seed.size)) and 255
            counterMessage[destination]=(counterMessage.u(destination) xor mixed).toByte()
            rolling=rolling xor (counterMessage.u(destination)*0x5d809044)
        }
        val hashes=listOf(digest,arithmeticHash(expanded),arithmeticHash(counterMessage))
        var mac=ByteArray(16)
        try {
            for (hash in hashes) for (offset in hash.indices step 16) {
                val next=HiroCrypto.aesEcbEncrypt(deviceKey,ByteArray(16) { (mac.u(it) xor hash.u(offset+it)).toByte() })
                mac.fill(0); mac=next
            }
            return mac
        } finally { hashes.forEach { it.fill(0) }; expanded.fill(0); counterMessage.fill(0) }
    }
}
