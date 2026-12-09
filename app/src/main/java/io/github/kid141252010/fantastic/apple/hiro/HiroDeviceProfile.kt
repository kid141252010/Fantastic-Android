// SPDX-License-Identifier: AGPL-3.0-only
// Adapted from Hiro d2c8a1ac40df9522bea47c8dadd5cf040bdd86cf auth/profile.py and adi_state.py.
// Modified 2026-12-09: store-only Kotlin profile and encrypted-session JSON representation.
package io.github.kid141252010.fantastic.apple.hiro

import org.json.JSONObject

internal class HiroDeviceProfile(
    val androidId: String,
    val guid: String,
    val state: HiroAdiState,
    val storefront: String = "143441-1,29",
    val storeGuid: String,
    val deviceId: String,
) {
    init {
        hiroCheck(androidId.isNotEmpty() && guid.length == 111 && storeGuid.matches(Regex("[0-9A-F]{12}")) && deviceId.length == 36)
    }
    fun clear() = state.clear()
    val profileData: ByteArray get() = state.profileData
    fun machineIdHeader(): String = HiroCrypto.b64(state.profileData)
    fun otpHeader(nowMs: Long = System.currentTimeMillis()): String {
        hiroCheck(nowMs >= 0 && nowMs / 30_000 <= 0xffffffffL)
        val seed = state.seed()
        val key = HiroAdiStore.deviceKey(state.secondary)
        try {
            val mac = HiroAdiStore.otp(seed, nowMs / 30_000, key)
            return try { HiroCrypto.b64(byteArrayOf(0,0,0,4,0,0,0,16) + mac) } finally { mac.fill(0) }
        } finally { seed.fill(0); key.fill(0) }
    }
    fun toJson(): JSONObject = JSONObject()
        .put("android_id",androidId).put("guid",guid).put("storefront",storefront)
        .put("store_guid",storeGuid).put("device_id",deviceId).put("platform_name","store")
        .put("state",JSONObject().put("profile","18446744073709551615")
            .put("profile_data",HiroCrypto.hex(state.profileData)).put("secondary",HiroCrypto.hex(state.secondary))
            .put("encrypted_seed",HiroCrypto.hex(state.encryptedSeed)).put("extra_data",HiroCrypto.hex(state.extraData))
            .put("option",state.option ?: JSONObject.NULL))
    companion object {
        fun fromJson(json: JSONObject): HiroDeviceProfile {
            try {
                hiroCheck(json.optString("platform_name","store") == "store")
                val body = json.getJSONObject("state")
                hiroCheck(body.get("profile").toString() == "18446744073709551615")
                val state = HiroAdiState(HiroCrypto.unhex(body.getString("profile_data")),
                    HiroCrypto.unhex(body.getString("secondary")),HiroCrypto.unhex(body.getString("encrypted_seed")),
                    HiroCrypto.unhex(body.getString("extra_data")),if (body.isNull("option")) null else body.getInt("option"))
                val androidId = json.getString("android_id")
                val identity = HiroIdentity.fromAndroidId(androidId)
                return HiroDeviceProfile(androidId,json.getString("guid"),state,json.optString("storefront","143441-1,29"),
                    json.optString("store_guid").ifEmpty { identity.storeGuid },json.optString("device_id").ifEmpty { identity.deviceId })
            } catch (e: HiroError) { throw e } catch (_: Exception) { throw HiroError("apple_profile_provision_failed") }
        }
    }
}
