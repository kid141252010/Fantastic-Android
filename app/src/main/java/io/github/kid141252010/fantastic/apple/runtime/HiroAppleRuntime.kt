/* SPDX-License-Identifier: AGPL-3.0-only
 * Hiro Android/store runtime adaptation for Fantastic-Android, 2026-12-09.
 * Upstream copyright and source pins: assets/licenses/hiro-source.json.
 */
package io.github.kid141252010.fantastic.apple.runtime

import android.content.Context
import io.github.kid141252010.fantastic.apple.hiro.*
import java.nio.ByteBuffer
import org.json.JSONObject

internal data class HiroRuntimeBinding(val epoch: Long, val generation: Long, val revision: Long, val accountKey: String)

/** All protocol/account/key mutation is confined to AppleRuntimeService's process actor. */
internal class HiroAppleRuntime(context: Context) : AutoCloseable {
    private var fence: () -> Unit = { throw HiroError("apple_login_cancelled") }
    private val rawHttp = HiroOkHttp { fence() }
    private val http = object : HiroHttp {
        override fun request(url: String, body: ByteArray, headers: Map<String, String>, method: String, maxBytes: Int): HiroHttpResponse {
            fence()
            val reply = rawHttp.request(url, body, headers, method, maxBytes)
            try { fence(); return reply } catch (failure: Throwable) { reply.body.fill(0); throw failure }
        }
        override fun cancel() = rawHttp.cancel()
    }
    private val certificate = HiroFpsCertificate(context, http)
    private var profile: HiroDeviceProfile? = null
    private var client: HiroStoreClient? = null
    private var session: HiroStoreSession? = null
    private var tokens: HiroTokenState? = null
    var entitlement: Boolean? = null
        private set
    private data class AuthorizationKey(val binding: HiroRuntimeBinding, val adamId: Long, val download: Boolean)
    private val authorizations = LinkedHashMap<AuthorizationKey, HiroAuthorization>()
    private data class KeyIdentity(val authorization: AuthorizationKey, val adamId: Long, val keyUri: String)
    private val keys = LinkedHashMap<KeyIdentity, ContentKey>()

    fun <T> operation(check: () -> Unit, action: () -> T): T {
        fence = check
        return try { check(); action().also { check() } } finally { fence = { throw HiroError("apple_login_cancelled") } }
    }
    fun cancel() = rawHttp.cancel()
    fun login(username: String, password: String, verification: () -> String, stage: (String, Int) -> Unit): AppleHiroPersistedSession {
        fence()
        val identity = HiroIdentity.fromUsername(username)
        val reusable = profile?.takeIf { it.androidId == identity.androidId && it.guid == identity.wrapperGuid }
        if (reusable != null) profile = null
        close()
        stage("hiro_provision", 1)
        val device = reusable ?: HiroProvisioning.provisionStore(http, identity, stage)
        profile = device
        fence()
        stage("hiro_provision", 2)
        val store = HiroStoreClient(http, device)
        client = store
        val bag = store.loadBag()
        stage("hiro_sap", 1)
        store.sap = HiroSap.open(http, device, bag)
        stage("hiro_sap", 2)
        stage("hiro_store_login", 1)
        val authenticated = store.login(username, password) { fence(); verification().also { fence() } }
        fence()
        session = authenticated
        stage("hiro_store_login", 2)
        return AppleHiroPersistedSession.authenticated(device, authenticated)
    }
    fun restore(stored: AppleHiroPersistedSession): AppleSessionValidation {
        close()
        profile = stored.profile
        session = stored.storeSession
        tokens = stored.tokens
        val store = HiroStoreClient(http, stored.profile)
        client = store
        return try {
            val bag = store.loadBag()
            store.sap = HiroSap.open(http, stored.profile, bag)
            val result = AppleSessionValidator.validate(store, stored.storeSession)
            entitlement = result.second
            result.first
        } catch (failure: HiroError) {
            if (failure.diagnostic == "apple_login_cancelled") throw failure
            AppleSessionValidation.Deferred
        }
    }
    fun acquireTokens(stage: (String, Int) -> Unit = { _, _ -> }): AppleHiroPersistedSession {
        val store = client ?: throw HiroError("apple_auth_account_missing")
        val account = session ?: throw HiroError("apple_auth_account_missing")
        stage("hiro_amp", 1)
        tokens = HiroAmpTokens.acquire(store, account)
        fence()
        stage("hiro_amp", 2)
        return persisted().validated(System.currentTimeMillis())
    }
    fun ensureTokens(): AppleHiroPersistedSession {
        val token = tokens
        return if (token == null || !HiroAmpTokens.isFresh(token)) acquireTokens() else persisted()
    }
    fun persisted(): AppleHiroPersistedSession = AppleHiroPersistedSession.authenticated(
        profile ?: throw HiroError("apple_auth_account_missing"), session ?: throw HiroError("apple_auth_account_missing"), tokens)
    fun transport(): JSONObject {
        val stored = ensureTokens()
        val token = stored.tokens ?: throw HiroError("apple_amp_token_failed")
        return JSONObject().put("accountId", stored.accountKey).put("storefront", stored.storefront)
            .put("developerToken", token.apiToken).put("musicUserToken", token.musicUserToken)
            .put("musicTokenStage", 1).put("catalogTokenStage", 2)
            .put("pageHttp", 0).put("scriptHttp", 0).put("redirect", 0).put("bytes", 0).put("candidates", 0)
    }
    fun manifest(adamId: Long, download: Boolean, binding: HiroRuntimeBinding): String {
        fence()
        val key = AuthorizationKey(binding, adamId, download)
        val store = client ?: throw HiroError("apple_auth_account_missing")
        val account = session ?: throw HiroError("apple_auth_account_missing")
        val token = ensureTokens().tokens ?: throw HiroError("apple_amp_token_failed")
        val authorization = if (download) HiroSubPlayback.download(store, account, token, adamId)
            else HiroSubPlayback.webPlayback(store, account, token, adamId)
        try {
            fence()
            // Repeated RPCs follow an app memo invalidation, so refresh a stale grant atomically.
            if (authorizations.containsKey(key)) evictAuthorization(key)
            // Keep contexts alive until explicitly invalidated, not just until an RPC binding closes.
            if (authorizations.size >= 64) {
                val eldest = authorizations.keys.first()
                evictAuthorization(eldest)
            }
            authorizations[key] = authorization
            return authorization.manifestUrl
        } catch (failure: Throwable) { authorization.clear(); throw failure }
    }
    fun decrypt(buffer: ByteBuffer, byteCount: Int, offsets: IntArray, sizes: IntArray,
        adamIds: Array<out String>, keyUris: Array<out String>, metadata: ByteArray,
        authorizationAdamId: Long, download: Boolean, allowInlineCkc: Boolean, binding: HiroRuntimeBinding) {
        val samples = try { HiroSampleMetadataCodec.decode(metadata, sizes) } finally { metadata.fill(0) }
        try {
        HiroSampleMetadataCodec.validateSegment(buffer, byteCount, offsets, sizes, samples)
        val authorizationKey = AuthorizationKey(binding, authorizationAdamId, download)
        val authorization = authorizations[authorizationKey] ?: run {
            // A retained replay/export track may outlive the bounded authorization memo.
            // Reacquire only its exact fenced track and playback/download authorization.
            manifest(authorizationAdamId, download, binding)
            authorizations.getValue(authorizationKey)
        }
        val store = client ?: throw HiroError("apple_auth_account_missing")
        val account = session ?: throw HiroError("apple_auth_account_missing")
        val token = ensureTokens().tokens ?: throw HiroError("apple_amp_token_failed")
        HiroSubPlayback.renew(store, account, authorization)
        val contentKeys = offsets.indices.map { index ->
            val requestedAdamId = adamIds[index].toLongOrNull() ?: throw HiroError("apple_fps_metadata_invalid")
            // Hiro binds every CKC (including the generic prefetch URI) to the actual catalog asset ID.
            val adamId = if (requestedAdamId == 0L) authorizationAdamId else requestedAdamId
            if (adamId != authorizationAdamId) throw HiroError("apple_fps_metadata_invalid")
            val identity = KeyIdentity(authorizationKey, adamId, keyUris[index])
            keys[identity]?.takeIf { it.expiresAt == null || it.expiresAt > System.currentTimeMillis() } ?: run {
                keys.remove(identity)?.clear()
                HiroSpc.buildSpc(certificate.certificate(), keyUris[index], adamId).use { spc ->
                    val bytes = HiroSubPlayback.acquireCkc(store, account, token, authorization, spc.bytes,
                        keyUris[index], adamId, allowInlineCkc)
                    try {
                        HiroCkc.parseCkc(bytes).use { message ->
                            val key = HiroCkc.unwrapCkc(message, spc.materials)
                            var cached = false
                            try {
                                fence()
                                keys[identity] = key
                                cached = true
                                key
                            } finally {
                                if (!cached) key.clear()
                            }
                        }
                    } finally { bytes.fill(0) }
                }
            }
        }
        // No metadata, missing key/IV or bounds failure may partially publish a segment.
        fence()
        HiroCbcs.validateSegment(buffer, byteCount, offsets, sizes, contentKeys, samples)
        for (i in offsets.indices) { fence(); HiroCbcs.decryptSample(buffer, offsets[i], sizes[i], contentKeys[i], samples[i]) }
        fence()
        while (keys.size > 256) keys.remove(keys.keys.first())?.clear()
        } finally { samples.forEach { it.clear() } }
    }
    private fun evictAuthorization(identity: AuthorizationKey) {
        authorizations.remove(identity)?.clear()
        val entries = keys.entries.iterator()
        while (entries.hasNext()) { val item = entries.next(); if (item.key.authorization == identity) { item.value.clear(); entries.remove() } }
    }
    override fun close() {
        keys.values.forEach(ContentKey::clear); keys.clear()
        authorizations.values.forEach(HiroAuthorization::clear); authorizations.clear()
        client?.sap?.close(); client = null
        session?.clear(); session = null; tokens = null; entitlement = null
        profile?.clear()
        profile = null
    }
}
