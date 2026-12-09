/* SPDX-License-Identifier: AGPL-3.0-only
 * Hiro identity.py, WorldObservationLog; Kotone GUID adaptation retains MIT notice in HiroGuidF1.kt.
 * Modified for Fantastic-Android: Kotlin port, 2026-12-09.
 */
package io.github.kid141252010.fantastic.apple.hiro

internal class HiroIdentity private constructor(
    val androidId: String,
    val wrapperGuid: String,
    val deviceId: String,
    val storeGuid: String,
    val hardwareHash: ByteArray,
) {
    override fun toString(): String = "HiroIdentity(redacted)"
    companion object {
        fun fromUsername(username: String): HiroIdentity {
            require(username.isNotEmpty())
            // Deliberately Hiro's offset, not the conventional FNV-1a offset.
            var hash = 1469598103934665603L
            for (byte in username.toByteArray(Charsets.UTF_8)) hash = (hash xor (byte.toLong() and 255)) * 1099511628211L
            return fromAndroidId(java.lang.Long.toUnsignedString(hash, 16).padStart(16, '0'))
        }
        fun fromAndroidId(androidId: String): HiroIdentity {
            require(androidId.matches(Regex("[0-9a-f]{16}")))
            val zero = "00000000000000"
            val f1 = HiroCrypto.hex(HiroGuidF1.digest(androidId).copyOf(18))
            val f4 = HiroCrypto.hex(HiroCrypto.sha1(androidId.toByteArray(Charsets.UTF_8))).takeLast(14)
            val guid = listOf(f1, zero, zero, f4, zero, zero).joinToString(".")
            check(guid.length == 111)
            val device = HiroCrypto.hex(HiroCrypto.sha1(("hiro:device-id:v1:" + androidId).toByteArray())).take(32)
            val deviceId = "${device.take(8)}-${device.substring(8, 12)}-${device.substring(12, 16)}-${device.substring(16, 20)}-${device.substring(20)}"
            val storeGuid = HiroCrypto.hex(HiroCrypto.sha1(("hiro:store-guid:v1:" + androidId).toByteArray())).take(12).uppercase(java.util.Locale.ROOT)
            val hardware = HiroCrypto.sha1(("hiro:hardware:v1:" + androidId).toByteArray())
            return HiroIdentity(androidId, guid, deviceId, storeGuid, hardware)
        }
    }
}
