package io.github.kid141252010.fantastic.apple.runtime

import io.github.kid141252010.fantastic.apple.hiro.HiroError
import io.github.kid141252010.fantastic.apple.hiro.HiroPlist
import io.github.kid141252010.fantastic.apple.hiro.HiroStoreClient
import io.github.kid141252010.fantastic.apple.hiro.HiroStoreSession
import io.github.kid141252010.fantastic.apple.hiro.hiroString
import java.util.concurrent.CancellationException

/** A cached subscription record is entitlement data, never proof that its account session is alive. */
internal object AppleSessionValidator {
    private val SESSION_EXPIRED_CODES = setOf("2002", "2019", "2034", "2042", "2059", "5000", "5002", "9006", "9610", "-5000", "401")
    private val NON_EXPIRED_SERVICE_CODES = setOf("3058", "-29004", "-22947")

    /** Validate the saved DSID/password-token session with Hiro's online account probe. */
    fun validate(client: HiroStoreClient, session: HiroStoreSession): Pair<AppleSessionValidation, Boolean?> {
        for (endpoint in listOf("account-flags", "getSubscriptionStatusSrv")) {
            val url = client.cachedBagEndpoint(endpoint) ?: continue
            val response = try {
                client.request(session, url, headers = mapOf("Accept" to "application/json, text/xml, */*"), followRedirects = false)
            } catch (failure: HiroError) {
                if (failure.diagnostic == "apple_login_cancelled") throw failure
                if (failure.diagnostic == "apple_store_session_rejected") {
                    val validation = when (failure.httpStatus) {
                        401 -> AppleSessionValidation.Unauthorized
                        403 -> AppleSessionValidation.Forbidden
                        else -> AppleSessionValidation.Deferred
                    }
                    if (validation != AppleSessionValidation.Deferred) return validation to null
                }
                continue
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                continue
            }
            if (response.status == 401 || response.status == 403) {
                response.body.fill(0)
                return (if (response.status == 401) AppleSessionValidation.Unauthorized else AppleSessionValidation.Forbidden) to null
            }
            if (response.status != 200) {
                response.body.fill(0)
                continue
            }
            val validation = response.useBody { evaluateProbeBody(it) }
            if (validation == AppleSessionValidation.Valid || validation == AppleSessionValidation.Unauthorized ||
                validation == AppleSessionValidation.Forbidden) return validation to null
        }
        return AppleSessionValidation.Deferred to null
    }

    private fun evaluateProbeBody(body: ByteArray): AppleSessionValidation {
        if (body.isEmpty()) return AppleSessionValidation.Valid
        if (body.all { byte ->
            val value = byte.toInt() and 0xff
            value == 0x20 || value == 0x09 || value == 0x0a || value == 0x0d
        }) return AppleSessionValidation.Valid
        val document = try { HiroPlist.decode(body) } catch (_: Exception) { return AppleSessionValidation.Deferred }
        try {
            val failure = document["failureType"].hiroString()
            val error = document["errorCode"].hiroString()
            val status = document["status"].hiroString()
            val codes = setOf(failure, error, status).filter(String::isNotEmpty).toSet()
            if (codes.any { it in NON_EXPIRED_SERVICE_CODES }) return AppleSessionValidation.Deferred
            if (codes.any { it in SESSION_EXPIRED_CODES }) return AppleSessionValidation.Unauthorized
            val rejected = failure.isNotEmpty() || (error.isNotEmpty() && error != "0") || (status.isNotEmpty() && status != "0")
            return if (rejected) AppleSessionValidation.Deferred else AppleSessionValidation.Valid
        } finally {
            HiroPlist.wipe(document)
        }
    }
}
