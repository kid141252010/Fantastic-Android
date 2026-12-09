/* SPDX-License-Identifier: AGPL-3.0-only
 * Adapted from Hiro (WorldObservationLog), hiro/sbsync.py and hiro/subplayback.py,
 * commit d2c8a1ac40df9522bea47c8dadd5cf040bdd86cf.
 * Modified 2026-12-09: byte-exact Kotlin 708-byte Android/store sbsync generator.
 */
package io.github.kid141252010.fantastic.apple.hiro

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object HiroSbsync {
    const val SYNC_TYPE_TRACK = 302
    const val SYNC_TYPE_LEASE = 308
    private val HEADER = HiroCrypto.unhex("04020001")
    private val MASK = HiroCrypto.unhex("298b81fbf2218cfdf4dafd4f09990ea5c67a26c1")
    private val MASTER = HiroCrypto.unhex("7a957c7bca06e4622d6ceaaac939c690")
    private val INNER_IV = HiroCrypto.unhex("26ec5af12f71ab6ad2943eae684dd8c3")
    private val TAGS = arrayOf("0fce6514f2ff4860", "8e338ed8f25c1ca1", "5fcac2ce0b03ac4a", "31aec49c4e24b122",
        "991cf04adddb793e", "191244a82046603d", "7cec558d741cf3f5", "2c23cac3ac541d05", "9c89d589224c9b38",
        "5581caa1d0a845b3", "8ae076c3bcdfd5d8", "38ed5984ca76529d", "c48273000e5f4895", "bdc367843cf56853").map { HiroCrypto.unhex(it) }
    private val PADDED = intArrayOf(16, 16, 16, 16, 16, 16, 64, 16, 64, 32, 112, 16, 32, 16)

    fun build(profile: HiroDeviceProfile, dsid: String, syncType: Int): ByteArray = generate(dsid, syncType, profile.profileData, profile.guid)

    fun generate(dsid: String, syncType: Int, profileData: ByteArray, wrapperGuid: String): ByteArray {
        if (profileData.size != 60 || syncType !in setOf(SYNC_TYPE_TRACK, SYNC_TYPE_LEASE)) throw HiroError("apple_download_authorization_rejected")
        val first = wrapperGuid.substringBefore('.')
        if (first.length != 36 || first.any { it.digitToIntOrNull(16) == null }) throw HiroError("apple_download_authorization_rejected")
        val account = try { BigInteger(dsid) } catch (_: NumberFormatException) { throw HiroError("apple_download_authorization_rejected") }
        if (account.signum() < 0 || account.bitLength() > 64) throw HiroError("apple_download_authorization_rejected")
        val dsid64 = account.toLong()
        val machineId = HiroCrypto.unhex(first)
        val context = HiroCrypto.random(12)
        val hashInput = ByteBuffer.allocate(42).order(ByteOrder.BIG_ENDIAN).put(HEADER).put(machineId).putLong(dsid64).put(context).array()
        val hash = HiroCrypto.sha1(hashInput)
        val macKey = ByteArray(20) { (hash[it].toInt() xor MASK[it].toInt()).toByte() }
        val aesKey = HiroCrypto.aesEcbEncrypt(MASTER, hash.copyOfRange(0, 16))
        val now = System.currentTimeMillis() / 1000
        val values = arrayOf(
            intBytes(syncType), longBytes(dsid64), intBytes(0x42), intBytes(0), HiroCrypto.unhex("01490000"), longBytes(now),
            profileData, HiroCrypto.random(4), HiroCrypto.random(48), ByteBuffer.allocate(16).putLong(0).putLong(now).array(),
            HiroCrypto.random(103), longBytes(now + 30L * 86_400), HiroCrypto.unhex("00000001000000000000000000000000"), HiroCrypto.unhex("000000010000000005000002"),
        )
        val plain = ByteBuffer.allocate(672).order(ByteOrder.BIG_ENDIAN)
        for (index in values.indices) {
            val value = values[index]
            plain.put(TAGS[index]).putInt(PADDED[index]).putInt(value.size).put(value)
            plain.put(HiroCrypto.random(PADDED[index] - value.size))
        }
        try {
            val ciphertext = HiroCrypto.aesCbcEncrypt(aesKey, INNER_IV, plain.array())
            val body = ByteBuffer.allocate(688).put(HEADER).put(context).put(ciphertext).array()
            return ByteBuffer.allocate(708).put(body).put(HiroCrypto.hmacSha1(macKey, body)).array()
        } finally {
            hashInput.fill(0); hash.fill(0); macKey.fill(0); aesKey.fill(0); plain.array().fill(0)
            values.forEach { if (it !== profileData) it.fill(0) }
        }
    }

    private fun intBytes(value: Int): ByteArray = ByteBuffer.allocate(4).putInt(value).array()
    private fun longBytes(value: Long): ByteArray = ByteBuffer.allocate(8).putLong(value).array()
}
