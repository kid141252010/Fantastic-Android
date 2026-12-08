package io.github.kid141252010.fantastic.apple.runtime

import android.content.Context
import io.github.kid141252010.fantastic.data.appleCatalogRequest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

/** One bounded, read-only request. This never runs an interactive authentication flow. */
internal class AppleSessionValidator(
    private val developerToken: () -> String?,
    private val client: OkHttpClient = http,
) {
    // Recovery runs on the service's serialized native actor, never an app/UI coroutine.
    constructor(context: Context) : this({ runBlocking { AppleDeveloperToken.ensure(context) } })

    fun validate(session: ApplePersistedSession): AppleSessionValidation {
        if (session.musicUserToken.isBlank()) return AppleSessionValidation.Unauthorized
        return try {
            val developer = developerToken()?.takeIf(String::isNotBlank) ?: return AppleSessionValidation.Deferred
            val request = appleCatalogRequest(STOREFRONT_URL, developer, session.musicUserToken).get().build()
            client.newCall(request).execute().use { response ->
                when (response.code) {
                    401 -> AppleSessionValidation.Unauthorized
                    403 -> AppleSessionValidation.Forbidden
                    in 200..299 -> {
                        val body = response.body?.string()?.takeIf(String::isNotBlank)
                            ?: return AppleSessionValidation.Deferred
                        val data = (Json.parseToJsonElement(body) as? JsonObject)?.get("data") as? JsonArray
                        if (data?.any { item ->
                            val storefront = item as? JsonObject ?: return@any false
                            (storefront["type"] as? JsonPrimitive)?.contentOrNull == "storefronts" &&
                                !(storefront["id"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()
                        } == true) AppleSessionValidation.Valid else AppleSessionValidation.Deferred
                    }
                    else -> AppleSessionValidation.Deferred
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { AppleSessionValidation.Deferred }
    }

    private companion object {
        val STOREFRONT_URL = "https://api.music.apple.com/v1/me/storefront".toHttpUrl()
        val http = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()
    }
}
