/* SPDX-License-Identifier: AGPL-3.0-only
 * Adapted from Hiro (WorldObservationLog), hiro/auth/store.py and session.py,
 * commit d2c8a1ac40df9522bea47c8dadd5cf040bdd86cf.
 * Modified 2026-12-09: Android/store-only Kotlin login, session and signed requests.
 */
package io.github.kid141252010.fantastic.apple.hiro

import io.github.kid141252010.fantastic.BuildConfig
import org.json.JSONObject

/** Debug-only branch probe: numeric codes, enum kinds and booleans only; never credentials, tokens, cookies, URLs or bodies. */
private fun probeCode(value: String): String =
    if (value.isEmpty()) "none" else if (value.matches(Regex("-?\\d+"))) value else "nonnum"

internal const val HIRO_STORE_AGENT = "Music/6.0 Android/14 model/Pixel 8 build/1447 (dt:66)"

internal class HiroStoreSession(
    val guid: String,
    val userAgent: String,
    val machineId: String,
    var storefront: String,
    val cookies: HiroCookieJar,
    val account: MutableMap<String, Any?>,
) {
    val dsid: String get() = account["dsPersonId"].hiroString()
    val passwordToken: String get() = account["passwordToken"].hiroString()

    /** Sensitive representation, for the caller's Keystore-encrypted envelope only. */
    fun toJson(): JSONObject = JSONObject().put("guid", guid).put("userAgent", userAgent)
        .put("machineId", machineId).put("storefront", storefront).put("cookies", cookies.toJson())
        .put("account", JSONObject(persistableAccount(account)))

    fun clear() { cookies.clear(); account.clear() }

    companion object {
        fun fromJson(json: JSONObject): HiroStoreSession {
            try {
                val account = persistableAccount(HiroPlist.jsonMap(json.getJSONObject("account")))
                val result = HiroStoreSession(json.getString("guid"), json.getString("userAgent"), json.getString("machineId"),
                    json.getString("storefront"), HiroCookieJar.fromJson(json.getJSONArray("cookies")), account)
                if (result.dsid.isEmpty() || result.passwordToken.isEmpty() || result.guid.length != 111 || result.machineId.isEmpty() || result.storefront.isEmpty()) throw HiroError("apple_session_unreadable")
                return result
            } catch (failure: HiroError) { throw failure }
            catch (_: Exception) { throw HiroError("apple_session_unreadable") }
        }
    }
}

/** Only the credentials and subscription fields consumed by this port survive login. */
private fun persistableAccount(source: Map<String, Any?>): MutableMap<String, Any?> {
    val output = linkedMapOf<String, Any?>()
    for (key in listOf("dsPersonId", "passwordToken")) {
        val value = source[key].hiroString()
        if (value.isNotEmpty()) output[key] = value
    }
    val nested = source["account"].hiroMap()
    for (key in listOf("subscriptionStatus", "accountFlags")) {
        val raw = (source[key] ?: nested?.get(key)).hiroMap() ?: continue
        output[key] = if (key == "accountFlags") raw.filter { it.key in ACCOUNT_FLAGS && it.value is Boolean }
            else cleanSubscription(raw)
    }
    return output
}

private val ACCOUNT_FLAGS = setOf("isDisabledAccount", "isRestrictedAccount", "isInBadCredit", "isInRestrictedRegion", "isManagedAccount", "underThirteen", "hasAgreedToTerms", "isInFamily", "hasSubscriptionFamilySharingEnabled")
private val SUBSCRIPTION_FIELDS = setOf("status", "reason", "expirationDate", "isAutoRenewEnabled", "isInFreeTrial", "isInFreePeriod", "isFamilySubscription", "isPurchaser", "isActive", "isSubscribed", "active", "subscribed")
private fun cleanSubscription(raw: Map<String, Any?>): Map<String, Any?> = linkedMapOf<String, Any?>().apply {
    raw.forEach { (key, value) ->
        if (key in SUBSCRIPTION_FIELDS && (value is Boolean || value is Number || value is String && value.length <= 64 && '@' !in value)) put(key, value)
    }
    raw["music"].hiroMap()?.let { put("music", cleanSubscription(it)) }
}

internal class HiroStoreClient(val http: HiroHttp, val profile: HiroDeviceProfile) {
    var sap: HiroSapSession? = null
    /** Debug-only in-memory sink for the diagnostics page; never set in release builds. */
    var probe: (String) -> Unit = {}
    private fun storeLoginProbe(message: String) {
        if (!BuildConfig.DEBUG) return
        android.util.Log.d("AppleLoginProbe", message)
        probe(message)
    }
    private var bag: Map<String, Any?>? = null
    private var storefront = "143441"
    internal fun cachedBagEndpoint(name: String): String? = bag?.get(name) as? String

    fun loadBag(): Map<String, Any?> {
        bag?.let { return it }
        var url = "https://init.itunes.apple.com/bag.xml?ix=6"
        for (hop in 0..3) {
            val response = http.request(url, headers = mapOf("User-Agent" to HIRO_STORE_AGENT))
            if (response.status in HiroOkHttp.REDIRECTS) {
                if (hop == 3) throw HiroError("apple_store_bag_failed")
                url = HiroUrls.redirect(url, response.header("Location"))
                continue
            }
            if (response.status != 200) throw HiroError("apple_store_bag_failed", response.status)
            val document = HiroPlist.decode(response.body)
            val loaded = document["urlBag"].hiroMap() ?: document
            storefront = loaded["storeFrontId"].hiroString().let { id -> if (id.isEmpty()) "143441" else id + loaded["storefront-header-suffix"].hiroString() }
            bag = loaded
            return loaded
        }
        throw HiroError("apple_store_bag_failed")
    }

    private fun baseHeaders(): MutableMap<String, String> = linkedMapOf(
        "User-Agent" to HIRO_STORE_AGENT, "Content-Type" to "application/x-apple-plist", "Accept-Language" to "en-US",
        "X-Apple-Store-Front" to storefront, "X-Apple-AMD-M" to profile.machineIdHeader(), "X-Apple-AMD" to profile.otpHeader(),
    )

    fun login(username: String, password: String, verification: () -> String): HiroStoreSession {
        if (username.isEmpty() || password.isEmpty()) throw HiroError("apple_store_login_failed")
        val signer = sap ?: throw HiroError("apple_sap_failed")
        var url = loadBag()["authenticateAccount"] as? String ?: throw HiroError("apple_store_login_failed")
        HiroUrls.requireApple(url)
        val jar = HiroCookieJar()
        var code = ""
        var retried = false
        var verificationRequested = false
        var redirects = 0
        while (true) {
            val attempt = if (code.isEmpty() && !retried) "1" else "2"
            val body = HiroPlist.encode(linkedMapOf("attempt" to attempt,
                "appleId" to username, "password" to password + code, "rmp" to "0", "createSession" to "true", "why" to "signIn", "guid" to profile.guid))
            val headers = baseHeaders()
            jar.headerFor(url).takeIf { it.isNotEmpty() }?.let { headers["Cookie"] = it }
            headers["X-Apple-ActionSignature"] = HiroCrypto.b64(signer.sign(body))
            val response = try { http.request(url, body, headers, "POST") } finally { body.fill(0) }
            jar.updateFromHeaders(url, response.headers)
            storeLoginProbe("store_login response attempt=$attempt status=${response.status} redirects=$redirects")
            if (response.status == 302 || response.status == 307) {
                if (++redirects > 3) { storeLoginProbe("store_login fail site=redirect_limit"); throw HiroError("apple_store_login_failed") }
                url = HiroUrls.redirect(url, response.header("Location"))
                continue
            }
            if (response.status != 200) { storeLoginProbe("store_login fail site=http_status status=${response.status}"); throw HiroError("apple_store_login_failed", response.status) }
            val result = try { HiroPlist.decode(response.body) } catch (_: HiroError) { storeLoginProbe("store_login fail site=decode"); throw HiroError("apple_store_login_failed") }
            val action = result["action"].hiroMap()
            val allowed = result["m-allowed"] == true
            val acceptedAction = action?.get("kind") == "SetUserAndReset" || result["action"] == null || action?.isEmpty() == true
            storeLoginProbe("store_login result attempt=$attempt allowed=$allowed acceptedAction=$acceptedAction" +
                " actionKind=${action?.get("kind").hiroString().filter { it.isLetterOrDigit() }.take(40).ifEmpty { "none" }}" +
                " hasDsid=${result["dsPersonId"].hiroString().isNotEmpty()} hasToken=${result["passwordToken"].hiroString().isNotEmpty()}" +
                " failureType=${probeCode(result["failureType"].hiroString())} errorCode=${probeCode(result["errorCode"].hiroString())}")
            if (allowed && acceptedAction && result["dsPersonId"].hiroString().isNotEmpty() && result["passwordToken"].hiroString().isNotEmpty()) {
                storeLoginProbe("store_login success attempt=$attempt")
                jar.mergeBodyCookies(url, result["cookies"])
                val sf = response.header("x-set-apple-store-front").ifEmpty { response.header("x-apple-store-front") }.ifEmpty { storefront }
                return HiroStoreSession(profile.guid, HIRO_STORE_AGENT, profile.machineIdHeader(), sf, jar, persistableAccount(result))
            }
            val failure = result["failureType"].hiroString()
            val challenge = result["errorCode"].hiroString() == "-22947" ||
                failure.isEmpty() && result["customerMessage"] == "MZFinance.BadLogin.Configurator_message"
            if (challenge) {
                storeLoginProbe("store_login challenge attempt=$attempt rechallenge=$verificationRequested")
                if (verificationRequested) { storeLoginProbe("store_login fail site=rechallenge"); throw HiroError("apple_store_login_failed") }
                verificationRequested = true
                code = verification().filterNot { it.isWhitespace() }
                if (code.length != 6 || code.any { it !in '0'..'9' }) { storeLoginProbe("store_login fail site=code_format"); throw HiroError("apple_auth_action_unsupported") }
                storeLoginProbe("store_login code_accepted")
                continue
            }
            if (failure == "-5000" && !retried && code.isEmpty()) { storeLoginProbe("store_login retry_5000"); retried = true; continue }
            storeLoginProbe("store_login fail site=unaccepted attempt=$attempt")
            throw HiroError("apple_store_login_failed")
        }
    }

    fun request(session: HiroStoreSession, url: String, body: ByteArray = byteArrayOf(), method: String = "GET", headers: Map<String, String> = emptyMap(), signData: ByteArray? = null, sign: Boolean = true, followRedirects: Boolean = true): HiroHttpResponse {
        var target = if ("://" in url) url else loadBag()[url] as? String ?: throw HiroError("apple_store_request_failed")
        var verb = method.uppercase(java.util.Locale.ROOT)
        var payload = body
        var signaturePayload = signData
        for (hop in 0..3) {
            HiroUrls.requireApple(target)
            if (session.dsid.isEmpty() || session.passwordToken.isEmpty()) throw HiroError("apple_store_request_failed")
            val final = baseHeaders()
            if (verb == "GET" && headers.keys.none { it.equals("Content-Type", true) }) final.remove("Content-Type")
            for ((name, value) in headers) {
                if (name.lowercase(java.util.Locale.ROOT) !in SERVICE_HEADERS) {
                    final.keys.firstOrNull { it.equals(name, true) }?.let { final.remove(it) }
                    final[name] = value
                }
            }
            final["User-Agent"] = session.userAgent
            final["X-Dsid"] = session.dsid
            final["X-Token"] = session.passwordToken
            final["X-Apple-Store-Front"] = session.storefront
            session.cookies.headerFor(target).takeIf { it.isNotEmpty() }?.let { final["Cookie"] = it }
            if (sign) final["X-Apple-ActionSignature"] = HiroCrypto.b64((sap ?: throw HiroError("apple_sap_failed")).sign(signaturePayload ?: payload))
            val response = http.request(target, payload, final, verb)
            session.cookies.updateFromHeaders(target, response.headers)
            if (response.status == 401 || response.status == 403) throw HiroError("apple_store_session_rejected", response.status)
            if (response.status !in HiroOkHttp.REDIRECTS || !followRedirects) return response
            if (hop == 3) throw HiroError("apple_http_redirect_invalid")
            target = HiroUrls.redirect(target, response.header("Location"))
            if (response.status == 303 || (response.status in setOf(301, 302) && verb == "POST")) {
                verb = "GET"
                payload = byteArrayOf()
                signaturePayload = null
            }
        }
        throw HiroError("apple_store_request_failed")
    }

    private companion object {
        val SERVICE_HEADERS = setOf("x-token", "x-dsid", "cookie", "x-apple-actionsignature", "x-apple-amd", "x-apple-amd-m", "x-apple-store-front", "user-agent", "host")
    }
}

/** Authentication and entitlement are deliberately different: inactive subscriptions do not log out. */
internal class HiroSubscriptionPrecheck(val status: Int, val active: Boolean?, val restricted: Boolean = false)

internal fun precheckSubscription(client: HiroStoreClient, session: HiroStoreSession): Int = precheckSubscriptionDetails(client, session).status

internal fun precheckSubscriptionDetails(client: HiroStoreClient, session: HiroStoreSession): HiroSubscriptionPrecheck {
    subscriptionState(session.account)?.let { return it }
    for (endpoint in listOf("getSubscriptionStatusSrv", "account-flags")) {
        // SAP restore/login loads the bag first; do not spend the two-probe budget loading one here.
        val target = client.cachedBagEndpoint(endpoint) ?: continue
        val response = try { client.request(session, target, headers = mapOf("Accept" to "application/json, text/xml, */*"), followRedirects = false) }
        catch (failure: HiroError) {
            if (failure.diagnostic == "apple_login_cancelled") throw failure
            if (failure.diagnostic == "apple_store_session_rejected") return HiroSubscriptionPrecheck(failure.httpStatus, null)
            continue
        }
        if (response.status != 200) continue
        val document = try { HiroPlist.decode(response.body) } catch (_: HiroError) { continue }
        // A body-level rejection is not invented HTTP 401/403, nor a positive authentication proof.
        if (document["failureType"].hiroString().isNotEmpty() || document["errorCode"].hiroString() !in setOf("", "0") ||
            document["status"].let { it is Number && it.toLong() != 0L }) continue
        subscriptionState(document)?.let { result ->
            persistableAccount(document).filterKeys { it in setOf("subscriptionStatus", "accountFlags") }.forEach { (key, value) -> session.account[key] = value }
            if (document["subscriptionStatus"] == null && document["music"].hiroMap() != null) session.account["subscriptionStatus"] = cleanSubscription(document)
            return result
        }
        if (endpoint == "account-flags" && document["accountFlags"].hiroMap() != null) {
            session.account["accountFlags"] = document["accountFlags"].hiroMap()!!.filter { it.key in ACCOUNT_FLAGS && it.value is Boolean }
            return HiroSubscriptionPrecheck(200, null)
        }
    }
    return HiroSubscriptionPrecheck(0, null)
}

private fun subscriptionState(doc: Map<String, Any?>): HiroSubscriptionPrecheck? {
    val account = doc["account"].hiroMap()
    val flags = (doc["accountFlags"] ?: account?.get("accountFlags")).hiroMap()
    if (listOf("isDisabledAccount", "isRestrictedAccount", "isInBadCredit", "isInRestrictedRegion").any { flags?.get(it) == true }) return HiroSubscriptionPrecheck(200, false, true)
    val root = (doc["subscriptionStatus"] ?: account?.get("subscriptionStatus")).hiroMap() ?: doc
    val music = root["music"].hiroMap() ?: root
    val expiry = (music["expirationDate"] ?: root["expirationDate"]).hiroString().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
    val expired = expiry?.let { (if (it > 1e11) it else it * 1000) <= System.currentTimeMillis() } ?: false
    when ((music["status"] as? String)?.trim()?.lowercase(java.util.Locale.ROOT)) {
        "enabled", "active", "subscribed", "trial", "in_trial", "grace_period" -> return HiroSubscriptionPrecheck(200, !expired)
        "expired", "lapsed", "billing_retry_expired", "disabled", "inactive", "none", "not_subscribed", "notsubscribed", "unsubscribed", "canceled", "cancelled", "revoked", "suspended" -> return HiroSubscriptionPrecheck(200, false)
    }
    for (key in listOf("isSubscribed", "isActive", "active", "subscribed")) (music[key] as? Boolean)?.let { return HiroSubscriptionPrecheck(200, it && !expired) }
    return if (expired) HiroSubscriptionPrecheck(200, false) else null
}
