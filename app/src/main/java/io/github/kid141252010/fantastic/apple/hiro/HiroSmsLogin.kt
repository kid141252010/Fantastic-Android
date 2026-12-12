// SPDX-License-Identifier: AGPL-3.0-only
// Adapted from Hiro gsa.py, pet_login.py and windows_session.py (WorldObservationLog, 44e657c).
package io.github.kid141252010.fantastic.apple.hiro

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.CancellationException
import org.json.JSONObject

internal sealed interface HiroPrompt {
    object Device : HiroPrompt
    class Fallback(val failed: Boolean) : HiroPrompt
    class Phones(val labels: List<String>, val sentToFirst: Boolean) : HiroPrompt
    class Sms(val label: String) : HiroPrompt
}

internal class HiroAnswer(val button: Int, val code: String)
internal class HiroSmsCredential(val dsid: String, val token: String)

/** Exists only while a user-selected SMS challenge owns the login actor. */
internal class HiroSmsLogin(
    private val http: HiroHttp,
    private val device: HiroDeviceProfile,
    private val stage: (String, Int) -> Unit,
) {
    private class Phone(val id: Int, val label: String)
    private val cookies = HiroCookieJar()
    private val failure = "apple_sms_session_failed"

    private fun identityHeaders() = mapOf(
        "X-Apple-I-MD" to device.otpHeader(),
        "X-Apple-I-MD-M" to device.machineIdHeader(),
        "X-Apple-I-MD-LU" to HiroCrypto.b64(device.deviceId.toByteArray()),
        "X-Apple-I-MD-RINFO" to "17106176",
        "X-Mme-Device-Id" to device.deviceId,
        "X-MMe-Client-Info" to "<Pixel 8> <Android;14;UQ1A.240205.004> <com.apple.android.music/4.9.6>",
        "X-Apple-I-Client-Time" to Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(),
        "X-Apple-I-TimeZone" to "UTC",
        "X-Apple-Locale" to storeLanguage(device.storefront).replace('-', '_'),
    )

    private fun request(
        url: String,
        method: String = "GET",
        token: String? = null,
        payload: JSONObject? = null,
        fields: Map<String, Any>? = null,
    ): HiroHttpResponse {
        val target = HiroUrls.requireApple(url)
        require(target.host.endsWith(".apple.com"))
        require(method != "PUT" || (token != null && target.encodedPath.endsWith("/verify/phone")))
        val identity = identityHeaders()
        val headers = identity.toMutableMap()
        headers["User-Agent"] = HIRO_STORE_AGENT
        headers["X-Apple-Client-App-Name"] = "Music"
        headers["Accept"] = if (token == null) "*/*" else "application/json"
        headers["Content-Type"] = if (token == null) "text/x-xml-plist" else "application/json"
        if (token != null) headers["X-Apple-Identity-Token"] = token
        cookies.headerFor(url).takeIf { it.isNotEmpty() }?.let { headers["Cookie"] = it }
        val body = if (fields == null) payload?.toString()?.toByteArray() ?: byteArrayOf() else {
            val data = identity + mapOf(
                "bootstrap" to true, "icscrec" to true, "loc" to identity.getValue("X-Apple-Locale"),
                "pbe" to false, "prkgen" to true, "svct" to "iCloud",
            )
            HiroPlist.encode(mapOf("Header" to mapOf("Version" to "1.0.1"), "Request" to fields + ("cpd" to data)))
        }
        val response = try {
            http.request(url, body, headers, method, maxBytes = 1_048_576)
        } finally { body.fill(0) }
        if (response.status !in 200..201) {
            response.body.fill(0)
            throw HiroError(failure, response.status)
        }
        cookies.updateFromHeaders(url, response.headers)
        return response
    }

    private fun HiroHttpResponse.document() = try { HiroPlist.decode(body) } finally { body.fill(0) }

    private fun session(service: String, username: String, password: String): Map<String, Any?> {
        fun post(fields: Map<String, Any>): Map<String, Any?> {
            val reply = request(service, "POST", fields = fields).document()["Response"].hiroMap() ?: throw HiroError(failure)
            val error = reply["Status"].hiroMap()?.get("ec")
            if (error != null && error.hiroString() != "0") {
                error.hiroString().toIntOrNull()?.let { stage("hiro_sms_error", it) }
                throw HiroError(failure)
            }
            return reply
        }
        val srp = HiroSmsSrp()
        stage("hiro_sms_init", 1)
        val initial = post(mapOf("A2k" to srp.publicValue, "o" to "init", "ps" to listOf("s2k", "s2k_fo"), "u" to username))
        val challenge = initial["c"].hiroString()
        require(challenge.isNotEmpty())
        stage("hiro_sms_init", 2)
        return srp.complete(username, password, initial) { proof ->
            stage("hiro_sms_proof", 1)
            post(mapOf("M1" to proof, "c" to challenge, "o" to "complete", "u" to username))
        }.also { stage("hiro_sms_proof", 2) }
    }

    private fun phones(document: Map<String, Any?>): List<Phone> {
        val container = document["phoneNumberVerification"].hiroMap() ?: document
        val list = container["trustedPhoneNumbers"].hiroList()
        require(list.size in 1..32)
        return list.mapIndexed { index, entry ->
            val phone = requireNotNull(entry.hiroMap())
            val id = phone["id"].hiroString().toInt()
            require(id > 0)
            val suffix = phone["numberWithDialCode"].hiroString().filter { it in '0'..'9' }.takeLast(2)
            require(suffix.isNotEmpty())
            Phone(id, "${index + 1} · •••• $suffix")
        }.also { numbers -> require(numbers.distinctBy { it.id }.size == numbers.size) }
    }

    fun authenticate(username: String, password: String, prompt: (HiroPrompt) -> HiroAnswer): HiroSmsCredential? {
        try {
            stage("hiro_sms_session", 1)
            stage("hiro_sms_lookup", 1)
            val lookup = request("https://gsa.apple.com/grandslam/GsService2/lookup")
            stage("hiro_sms_lookup", 2)
            stage("hiro_sms_decode", 1)
            val document = lookup.document()
            stage("hiro_sms_decode", 2)
            val urls = document["urls"].hiroMap()
            val service = urls?.get("gsService").hiroString()
            val endpoint = urls?.get("secondaryAuth").hiroString().trimEnd('/')
            if (service.isBlank() || endpoint.isBlank()) {
                val missing = when {
                    urls == null -> 1
                    service.isBlank() && endpoint.isBlank() -> 2
                    service.isBlank() -> 3
                    else -> 4
                }
                stage("hiro_sms_missing_endpoint", missing)
                throw HiroError(failure)
            }
            val first = session(service, username, password)
            val account = first["adsid"].hiroString()
            val auth = first["GsIdmsToken"].hiroString()
            require(account.isNotEmpty() && auth.isNotEmpty())
            val token = "$account:$auth".toByteArray().let { try { HiroCrypto.b64(it) } finally { it.fill(0) } }
            stage("hiro_sms_session", 2)
            stage("hiro_sms_phones", 1)
            val config = request(endpoint, token = token)
            val numbers = phones(config.document())
            stage("hiro_sms_phones", 2)
            // A 201 means Apple already sent a message. Never duplicate it.
            val alreadySent = config.status == 201
            val phone = if (alreadySent && numbers.size == 1) numbers.first() else {
                val selection = prompt(HiroPrompt.Phones(numbers.map { it.label }, alreadySent))
                numbers.getOrNull(selection.button) ?: return null
            }
            fun payload() = JSONObject().put("phoneNumber", JSONObject().put("id", phone.id)).put("mode", "sms")
            stage("hiro_sms_send", 1)
            if (!alreadySent || phone.id != numbers.first().id) {
                request("$endpoint/verify/phone", "PUT", token, payload()).body.fill(0)
            }
            stage("hiro_sms_send", 2)
            val answer = prompt(HiroPrompt.Sms(phone.label))
            if (answer.button != 0) return null
            require(answer.code.length == 6 && answer.code.all { it in '0'..'9' })
            stage("hiro_sms_verify", 1)
            val verified = request("$endpoint/verify/phone/securitycode", "POST", token,
                payload().put("securityCode", JSONObject().put("code", answer.code)))
            verified.body.fill(0)
            require(verified.status == 200 && verified.header("x-apple-pe-token").isNotBlank())
            stage("hiro_sms_verify", 2)
            stage("hiro_sms_confirm", 1)
            val confirmed = session(service, username, password)
            require(confirmed["adsid"].hiroString() == account)
            val dsid = confirmed["DsPrsId"].hiroString()
            val entry = confirmed["t"].hiroMap()?.get("com.apple.gs.idms.pet").hiroMap()
            val pet = entry?.get("token").hiroString().ifEmpty { entry?.get("pet").hiroMap()?.get("token").hiroString() }
            require(dsid.isNotEmpty() && dsid.all { it in '0'..'9' } && pet.isNotEmpty())
            stage("hiro_sms_confirm", 2)
            return HiroSmsCredential(dsid, pet)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: HiroError) {
            when {
                error.networkFailure != null -> stage(error.networkFailure.stage, 1)
                error.diagnostic == "apple_plist_invalid" -> stage("hiro_sms_invalid_response", 1)
                error.diagnostic.startsWith("apple_http_") -> stage("hiro_sms_invalid_request", 1)
            }
            throw error
        } catch (error: IllegalStateException) {
            if (error.message == "runtime_session_changed") throw error
            throw HiroError(failure)
        } catch (_: Exception) {
            throw HiroError(failure)
        } finally {
            cookies.clear()
        }
    }
}
