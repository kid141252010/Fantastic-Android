/* SPDX-License-Identifier: AGPL-3.0-only
 * Adapted from Hiro (WorldObservationLog), hiro/live.py and hiro/tokens.py,
 * commit d2c8a1ac40df9522bea47c8dadd5cf040bdd86cf.
 * Modified 2026-12-09: service-side Kotlin signed API-token and web fallback exchange.
 */
package io.github.kid141252010.fantastic.apple.hiro

import java.util.Base64
import org.json.JSONObject

internal class HiroTokenState(
    val apiToken: String,
    val apiTokenExpiresAtMs: Long?,
    val musicUserToken: String,
    val musicUserTokenAcquiredAtMs: Long,
) {
    /** Caller encrypts this object; never write it as plaintext. */
    fun toJson(): JSONObject = JSONObject().put("apiToken", apiToken)
        .put("apiTokenExpiresAtMs", apiTokenExpiresAtMs ?: JSONObject.NULL)
        .put("musicUserToken", musicUserToken).put("musicUserTokenAcquiredAtMs", musicUserTokenAcquiredAtMs)

    companion object {
        fun fromJson(json: JSONObject): HiroTokenState {
            try {
                return HiroTokenState(json.getString("apiToken"), if (json.isNull("apiTokenExpiresAtMs")) null else json.getLong("apiTokenExpiresAtMs"),
                    json.getString("musicUserToken"), json.getLong("musicUserTokenAcquiredAtMs")).also {
                    if (it.apiToken.isEmpty() || it.musicUserToken.isEmpty() || it.musicUserTokenAcquiredAtMs <= 0) throw HiroError("apple_session_unreadable")
                }
            } catch (failure: HiroError) { throw failure }
            catch (_: Exception) { throw HiroError("apple_session_unreadable") }
        }
    }
}

internal object HiroAmpTokens {
    private const val API_TOKEN = "https://sf-api-token-service.itunes.apple.com/apiToken"
    private const val MUSIC_TOKEN = "https://play.itunes.apple.com/WebObjects/MZPlay.woa/wa/createMusicToken"
    private const val WEB = "https://music.apple.com"
    private const val BUNDLE_VERSION = "Music/6.0 Android/14 model/Pixel 8 build/1447 (dt:66)"
    private val SCRIPT = Regex("""/assets/index~[^\"' ]+\.js""")
    private val JWT = Regex("""eyJ[A-Za-z0-9_-]+\.eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+""")
    private val DEFAULT_HEADERS = listOf("x-apple-store-front", "x-apple-client-application", "x-request-timestamp", "x-apple-amd-m", "x-dsid")

    fun acquire(client: HiroStoreClient, session: HiroStoreSession): HiroTokenState {
        val now = System.currentTimeMillis()
        try {
            val bag = client.loadBag()
            val developer = try { exchangeApiToken(client, session, bag) }
            catch (failure: HiroError) {
                if (failure.diagnostic in setOf("apple_login_cancelled", "apple_store_session_rejected")) throw failure
                scrapeDeveloperToken(client.http)
            }
            val endpoint = (bag["createMusicToken"] as? String) ?: MUSIC_TOKEN
            HiroUrls.requireApple(endpoint)
            val body = JSONObject().put("guid", session.guid).put("assertion", developer).put("tcc-acceptance-date", now.toString())
                .toString().toByteArray(Charsets.UTF_8)
            val response = try {
                client.request(session, endpoint, body, "POST", mapOf(
                    "Content-Type" to "application/json; charset=UTF-8", "Accept" to "application/json",
                    "X-Apple-Requesting-Bundle-Id" to "com.apple.android.music", "X-Apple-Requesting-Bundle-Version" to BUNDLE_VERSION,
                ), sign = false)
            } finally { body.fill(0) }
            if (response.status != 200) { response.body.fill(0); throw HiroError("apple_amp_token_failed", response.status) }
            val document = response.useBody { HiroPlist.decode(it) }
            val media = (document["token"] as? String)?.takeIf { it.isNotEmpty() }
                ?: document.entries.firstNotNullOfOrNull { (key, value) -> (value as? String)?.takeIf { key.endsWith("_token") && it.isNotEmpty() } }
                ?: throw HiroError("apple_amp_token_failed")
            return HiroTokenState(developer, expiry(developer), media, now)
        } catch (failure: HiroError) {
            if (failure.diagnostic in setOf("apple_login_cancelled", "apple_store_session_rejected")) throw failure
            throw HiroError("apple_amp_token_failed", failure.httpStatus)
        }
    }

    private fun exchangeApiToken(client: HiroStoreClient, session: HiroStoreSession, bag: Map<String, Any?>): String {
        val base = (bag["sf-api-token-service-url"] as? String) ?: API_TOKEN
        val url = HiroUrls.requireApple(base).newBuilder().setQueryParameter("clientId", "musicAndroid").setQueryParameter("version", "1").build()
        val default = DEFAULT_HEADERS to listOf("clientId")
        val entry = bag["signed-actions"].hiroMap()?.get("apiToken").hiroMap()?.get(url.pathSegments.lastOrNull { it.isNotEmpty() } ?: "apiToken").hiroMap()
        val spec = if (entry == null) default else entry["headers"].hiroList().map { it.hiroString() } to entry["fields"].hiroList().map { it.hiroString() }
        // These are exactly the signing inputs Hiro supplies; absent optional headers are omitted.
        val signHeaders = mapOf("x-apple-store-front" to session.storefront, "x-apple-amd-m" to client.profile.machineIdHeader(), "x-dsid" to session.dsid)
        val payload = buildString {
            for (name in spec.first) signHeaders[name.lowercase(java.util.Locale.ROOT)]?.let { append(it.trim()) }
            for (name in spec.second) url.queryParameter(name)?.let { append(it) }
        }.toByteArray(Charsets.UTF_8)
        val response = try { client.request(session, url.toString(), headers = mapOf("Accept" to "*/*"), signData = payload) }
        finally { payload.fill(0) }
        if (response.status != 200) { response.body.fill(0); throw HiroError("apple_amp_token_failed", response.status) }
        return response.useBody { (HiroPlist.decode(it)["token"] as? String)?.takeIf { token -> token.isNotEmpty() } }
            ?: throw HiroError("apple_amp_token_failed")
    }

    /** Hiro's fallback discovers the current first-party bundle, not a hardcoded JWT or cached app token. */
    private fun scrapeDeveloperToken(http: HiroHttp): String {
        val page = get(http, WEB, 8_388_608)
        val asset = page.useBody { SCRIPT.find(it.toString(Charsets.UTF_8))?.value ?: throw HiroError("apple_amp_token_failed") }
        val url = HiroUrls.redirect(WEB, asset)
        val bundle = get(http, url, 16_777_216)
        return bundle.useBody { JWT.find(it.toString(Charsets.UTF_8))?.value?.takeIf { token -> token.length <= 65_536 } }
            ?: throw HiroError("apple_amp_token_failed")
    }

    private fun get(http: HiroHttp, source: String, maxBytes: Int): HiroHttpResponse {
        var url = source
        for (hop in 0..3) {
            val response = http.request(url, headers = mapOf("User-Agent" to HIRO_STORE_AGENT, "Accept" to "*/*"), maxBytes = maxBytes)
            if (response.status in HiroOkHttp.REDIRECTS) {
                if (hop == 3) { response.body.fill(0); throw HiroError("apple_amp_token_failed") }
                url = try { HiroUrls.redirect(url, response.header("Location")) } finally { response.body.fill(0) }
            } else {
                if (response.status != 200) { response.body.fill(0); throw HiroError("apple_amp_token_failed", response.status) }
                return response
            }
        }
        throw HiroError("apple_amp_token_failed")
    }

    fun isFresh(tokens: HiroTokenState, nowMs: Long = System.currentTimeMillis()): Boolean =
        tokens.apiToken.isNotBlank() && (tokens.apiTokenExpiresAtMs?.let { it > nowMs + 300_000 } ?: true)

    private fun expiry(token: String): Long? {
        if (token.count { it == '.' } != 2) return null
        return try {
            val payload = token.substringAfter('.').substringBefore('.')
            val exp = JSONObject(Base64.getUrlDecoder().decode(payload).toString(Charsets.UTF_8)).opt("exp")
            (exp as? Number)?.toDouble()?.takeIf { it.isFinite() && it > 0 && it < Long.MAX_VALUE / 1000.0 }?.times(1000)?.toLong()
        } catch (_: Exception) { null }
    }
}
