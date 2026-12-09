/* SPDX-License-Identifier: AGPL-3.0-only
 * Adapted from Hiro (WorldObservationLog), hiro/live.py and hiro/subplayback.py,
 * commit d2c8a1ac40df9522bea47c8dadd5cf040bdd86cf.
 * Modified 2026-12-09: service-owned playback authorization, leases and FPS transport.
 */
package io.github.kid141252010.fantastic.apple.hiro

import org.json.JSONObject

internal class HiroSubscriptionLease(
    val guid: String,
    var startedAtMs: Long,
    var renewedAtMs: Long,
    var durationSeconds: Long,
    var expiresAtMs: Long,
    var offlineSlotAvailable: Boolean?,
    var keybag: ByteArray?,
) {
    var active = true
        private set
    var renewCount = 0
        internal set

    fun needsRenew(nowMs: Long = System.currentTimeMillis()): Boolean = active && durationSeconds > 0 &&
        expiresAtMs > 0 && nowMs >= expiresAtMs - minOf(60_000, durationSeconds * 500)

    /** There is no remote lease-stop endpoint; this operation never sends an HTTP request. */
    fun clear() {
        active = false
        keybag?.fill(0)
        keybag = null
        startedAtMs = 0
        renewedAtMs = 0
        durationSeconds = 0
        expiresAtMs = 0
    }
}

internal class HiroAuthorization(
    val manifestUrl: String,
    val adamId: Long,
    val download: Boolean,
    var inlineCkc: ByteArray?,
    var keybag: ByteArray?,
    val lease: HiroSubscriptionLease?,
) {
    fun clear() {
        inlineCkc?.fill(0)
        inlineCkc = null
        keybag?.fill(0)
        keybag = null
        lease?.clear()
    }
}

internal object HiroSubPlayback {
    private const val DISPATCH = "https://play.itunes.apple.com/WebObjects/MZPlay.woa/wa/subPlaybackDispatch"
    private const val WEB_PLAYBACK = "https://play.music.apple.com/WebObjects/MZPlay.woa/wa/webPlayback"
    private const val FPS = "https://play.itunes.apple.com/WebObjects/MZPlay.woa/music/fps"

    fun webPlayback(client: HiroStoreClient, session: HiroStoreSession, tokens: HiroTokenState, adamId: Long): HiroAuthorization =
        protocol("apple_playback_authorization_rejected") {
            if (adamId <= 0) throw HiroError("apple_playback_authorization_rejected")
            val body = JSONObject().put("salableAdamId", adamId.toString()).toString().toByteArray(Charsets.UTF_8)
            val headers = mapOf("Authorization" to "Bearer " + tokens.apiToken, "media-user-token" to tokens.musicUserToken,
                "Content-Type" to "application/json", "Origin" to "https://music.apple.com", "User-Agent" to session.userAgent)
            val response = try { requestWeb(client.http, WEB_PLAYBACK, body, headers) } finally { body.fill(0) }
            if (response.status != 200) { response.body.fill(0); throw HiroError("apple_playback_authorization_rejected", response.status) }
            val document = response.useBody { HiroPlist.decode(it) }
            try {
                validateReply(document, "apple_playback_authorization_rejected")
                val item = document["data"].hiroList().firstOrNull().hiroMap() ?: throw HiroError("apple_playback_authorization_rejected")
                val attributes = item["attributes"].hiroMap() ?: throw HiroError("apple_playback_authorization_rejected")
                val hls = (attributes["hls"] as? String)?.takeIf { it.isNotEmpty() }
                    ?: attributes["assets"].hiroList().firstNotNullOfOrNull { raw ->
                        val asset = raw.hiroMap()
                        (asset?.get("URL") as? String)?.takeIf { asset?.get("flavor") == "28:ctrp256" && it.isNotEmpty() }
                    } ?: throw HiroError("apple_playback_authorization_rejected")
                HiroAuthorization(HiroUrls.requireApple(hls).toString(), adamId, false, null, null, null)
            } finally { HiroPlist.wipe(document) }
        }

    fun download(client: HiroStoreClient, session: HiroStoreSession, tokens: HiroTokenState, adamId: Long): HiroAuthorization =
        protocol("apple_download_authorization_rejected") {
            if (adamId <= 0 || tokens.musicUserToken.isEmpty()) throw HiroError("apple_download_authorization_rejected")
            val subscription = precheckSubscriptionDetails(client, session)
            if (subscription.status in setOf(401, 403)) throw HiroError("apple_download_authorization_rejected", subscription.status)
            if (subscription.active == false || subscription.restricted) throw HiroError("apple_download_authorization_rejected")
            // Unknown precheck does not manufacture eligibility: the mandatory lease and track grants decide it.
            val leaseDocument = leaseRequest(client, session, "lease-start", null)
            val lease = try { createLease(client.profile.guid, leaseDocument) } finally { HiroPlist.wipe(leaseDocument) }
            try {
                val packet = HiroSbsync.build(client.profile, session.dsid, HiroSbsync.SYNC_TYPE_TRACK)
                val body = try { HiroPlist.encode(linkedMapOf("guid" to client.profile.guid, "salableAdamId" to adamId.toString(),
                    "productType" to "S", "pricingParameters" to "SUBS", "price" to "0", "sbsync" to HiroCrypto.b64(packet))) }
                finally { packet.fill(0) }
                val response = try { client.request(session, DISPATCH, body, "POST", mapOf("Content-Type" to "application/x-apple-plist", "Accept" to "*/*")) }
                finally { body.fill(0) }
                if (response.status != 200) { response.body.fill(0); throw HiroError("apple_download_authorization_rejected", response.status) }
                val document = response.useBody { HiroPlist.decode(it) }
                try {
                    validateReply(document, "apple_download_authorization_rejected")
                    val item = document["songList"].hiroList().firstOrNull().hiroMap() ?: throw HiroError("apple_download_authorization_rejected")
                    validateReply(item, "apple_download_authorization_rejected")
                    val url = listOf("mp-hls-playlist-url", "hls-playlist-url").firstNotNullOfOrNull { (item[it] as? String)?.takeIf(String::isNotBlank) }
                        ?: item["assets"].hiroList().firstNotNullOfOrNull { (it.hiroMap()?.get("URL") as? String)?.takeIf(String::isNotBlank) }
                        ?: throw HiroError("apple_download_authorization_rejected")
                    HiroAuthorization(HiroUrls.requireApple(url).toString(), adamId, true,
                        decodeBinary(item["ckc"]), extractKeybag(document) ?: lease.keybag?.copyOf(), lease)
                } finally { HiroPlist.wipe(document) }
            } catch (failure: Exception) { lease.clear(); throw failure }
        }

    /** Called before key/decrypt requests; binding leases remain a separate owner-managed type. */
    fun renew(client: HiroStoreClient, session: HiroStoreSession, authorization: HiroAuthorization) {
        protocol("apple_download_authorization_rejected") {
            val lease = authorization.lease ?: run {
                if (authorization.download) throw HiroError("apple_download_authorization_rejected")
                return@protocol
            }
            if (!lease.active) throw HiroError("apple_download_authorization_rejected")
            if (!lease.needsRenew()) return@protocol
            val document = leaseRequest(client, session, "lease-renew", authorization.adamId)
            try {
                val (duration, available) = validateLease(document)
                val now = System.currentTimeMillis()
                lease.renewedAtMs = now
                lease.durationSeconds = duration
                lease.expiresAtMs = now + duration * 1000
                if (available != null) lease.offlineSlotAvailable = available
                lease.renewCount++
                extractKeybag(document)?.let { bag ->
                    lease.keybag?.fill(0)
                    lease.keybag = bag
                    authorization.keybag?.fill(0)
                    authorization.keybag = bag.copyOf()
                }
            } finally { HiroPlist.wipe(document) }
        }
    }

    fun acquireCkc(client: HiroStoreClient, session: HiroStoreSession, tokens: HiroTokenState, authorization: HiroAuthorization, spc: ByteArray, keyUri: String, adamId: Long, allowInlineCkc: Boolean): ByteArray =
        protocol("apple_fps_failed") {
            if (adamId != authorization.adamId && adamId != 0L || spc.isEmpty() || spc.size > 1_048_576 || !keyUri.startsWith("skd://") || keyUri.length > 16_384 || tokens.musicUserToken.isEmpty()) throw HiroError("apple_fps_failed")
            renew(client, session, authorization)
            if (allowInlineCkc && authorization.download && adamId == authorization.adamId) authorization.inlineCkc?.let { return@protocol it.copyOf() }
            // This is Hiro's store FPS request, not the main-process Widevine/catalog transport.
            val body = JSONObject().put("guid", session.guid).put("offline", "true").put("adamId", adamId.toString())
                .put("spc", HiroCrypto.b64(spc)).put("keyUri", keyUri).toString().toByteArray(Charsets.UTF_8)
            val response = try { client.request(session, FPS, body, "POST", mapOf("Content-Type" to "application/json")) }
            finally { body.fill(0) }
            if (response.status != 200) { response.body.fill(0); throw HiroError("apple_fps_failed", response.status) }
            val document = response.useBody { HiroPlist.decode(it) }
            try {
                validateReply(document, "apple_fps_failed")
                decodeBinary(document["ckc"]) ?: throw HiroError("apple_fps_failed")
            } finally { HiroPlist.wipe(document) }
        }

    private fun requestWeb(http: HiroHttp, initial: String, initialBody: ByteArray, headers: Map<String, String>): HiroHttpResponse {
        var url = initial
        var method = "POST"
        var body = initialBody
        for (hop in 0..3) {
            val response = http.request(url, body, headers, method)
            if (response.status !in HiroOkHttp.REDIRECTS) return response
            if (hop == 3) { response.body.fill(0); throw HiroError("apple_http_redirect_invalid") }
            url = try { HiroUrls.redirect(url, response.header("Location")) } finally { response.body.fill(0) }
            if (response.status == 303 || response.status in setOf(301, 302)) { method = "GET"; body = byteArrayOf() }
        }
        throw HiroError("apple_http_redirect_invalid")
    }

    private fun leaseRequest(client: HiroStoreClient, session: HiroStoreSession, action: String, adamId: Long?): Map<String, Any?> {
        val packet = HiroSbsync.build(client.profile, session.dsid, HiroSbsync.SYNC_TYPE_LEASE)
        try {
            val document = JSONObject().put("guid", client.profile.guid).put("action", action).put("sbsync", HiroCrypto.b64(packet))
            if (adamId != null) document.put("salableAdamId", adamId)
            val body = document.toString().toByteArray(Charsets.UTF_8)
            val response = try { client.request(session, DISPATCH, body, "POST", mapOf("Content-Type" to "application/json", "Accept" to "*/*")) }
            finally { body.fill(0) }
            if (response.status != 200) { response.body.fill(0); throw HiroError("apple_download_authorization_rejected", response.status) }
            return response.useBody { HiroPlist.decode(it) }
        } finally { packet.fill(0) }
    }

    private fun createLease(guid: String, document: Map<String, Any?>): HiroSubscriptionLease {
        val (duration, available) = validateLease(document)
        val now = System.currentTimeMillis()
        return HiroSubscriptionLease(guid, now, now, duration, now + duration * 1000, available, extractKeybag(document))
    }

    private fun validateLease(document: Map<String, Any?>): Pair<Long, Boolean?> {
        validateReply(document, "apple_download_authorization_rejected")
        val duration = (document["leaseDurationInSeconds"] as? Number)?.toDouble()
            ?.takeIf { it.isFinite() && it >= 1 && it <= (Long.MAX_VALUE - System.currentTimeMillis()) / 1000.0 }?.toLong()
            ?: throw HiroError("apple_download_authorization_rejected")
        val available = document["offlineSlotAvailable"] as? Boolean
        if (available == false) throw HiroError("apple_download_authorization_rejected")
        return duration to available
    }

    private fun validateReply(document: Map<String, Any?>, diagnostic: String) {
        if (document["m-allowed"] == false || document["failureType"].hiroString().isNotBlank() ||
            document["errorCode"].hiroString() !in setOf("", "0") || document["status"].hiroString() !in setOf("", "0")) throw HiroError(diagnostic)
    }

    private fun extractKeybag(document: Map<String, Any?>): ByteArray? {
        val item = document["songList"].hiroList().firstOrNull().hiroMap()
        for (source in listOfNotNull(document, item)) for (key in listOf("subKeyBag", "sub-key-bag", "subscription-key-bag")) {
            val decoded = when (val value = source[key]) {
                is ByteArray -> value.takeIf { it.isNotEmpty() }?.copyOf()
                is String -> {
                    val base64 = value.filter { it in "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=" }
                    if (base64.isEmpty()) null else runCatching { HiroCrypto.unb64(base64) }
                        .getOrNull()?.takeIf { it.isNotEmpty() }
                }
                else -> null
            }
            if (decoded != null) return decoded
        }
        return null
    }

    private fun decodeBinary(value: Any?): ByteArray? = when (value) {
        null -> null
        is ByteArray -> value.takeIf { it.isNotEmpty() }?.copyOf()
        is String -> if (value.isBlank()) null else try {
            HiroCrypto.unb64(value.filterNot { it.isWhitespace() }).takeIf { it.isNotEmpty() } ?: throw HiroError("apple_fps_failed")
        } catch (_: Exception) { throw HiroError("apple_fps_failed") }
        else -> throw HiroError("apple_fps_failed")
    }

    private inline fun <T> protocol(diagnostic: String, operation: () -> T): T = try { operation() }
    catch (failure: HiroError) {
        if (failure.diagnostic in setOf("apple_login_cancelled", "apple_store_session_rejected")) throw failure
        // Keep download lease denials distinct from malformed FPS responses.
        if (failure.diagnostic == "apple_download_authorization_rejected") throw failure
        throw HiroError(diagnostic, failure.httpStatus)
    } catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
    catch (_: Exception) { throw HiroError(diagnostic) }
}
