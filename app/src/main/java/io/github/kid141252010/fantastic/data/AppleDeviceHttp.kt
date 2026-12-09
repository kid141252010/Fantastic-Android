package io.github.kid141252010.fantastic.data

import android.util.Base64
import io.github.kid141252010.fantastic.BuildConfig
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeClient
import io.github.kid141252010.fantastic.apple.runtime.AppleDeviceSession
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

internal class AppleAccountTokenMissingException : IOException(BackendText.appleAccountTokenMissing)
internal class AppleCatalogTokenMissingException : IOException(BackendText.appleCatalogTokenMissing)

internal fun appleTransportToken(value: String?): String? = value?.trim()?.takeIf {
    it.isNotEmpty() && !it.equals("null", ignoreCase = true) && it.none(Char::isWhitespace)
}

internal fun appleCatalogRoute(url: HttpUrl): Int = when {
    url.encodedPath.startsWith("/v1/me/library") || url.encodedPath == "/v1/me/favorites" -> 23
    url.encodedPath == "/v1/me/storefront" -> 4
    url.encodedPath == "/v1/me/recommendations" -> 5
    url.encodedPath == "/v1/storefronts" -> 17
    url.encodedPath.startsWith("/v1/recommendations/") -> 18
    "/groupings" in url.encodedPath -> 19
    "/rooms" in url.encodedPath -> 20
    "/multirooms" in url.encodedPath -> 21
    url.encodedPath.endsWith("/suggestions") -> 3
    url.encodedPath.endsWith("/syllable-lyrics") -> 6
    url.encodedPath.endsWith("/search") -> if (url.queryParameter("groups") == "top") 1 else 2
    url.encodedPath.endsWith("/charts") -> 15
    url.encodedPath.endsWith("/genres") -> 16
    else -> when (url.pathSegments.getOrNull(3)) {
        "songs" -> 8
        "albums" -> 9
        "artists" -> 10
        "playlists" -> 11
        "music-videos" -> 12
        "uploaded-videos" -> 13
        "stations" -> 14
        else -> 22
    }
}

private fun requiresAppleAccountToken(path: String): Boolean =
    path.startsWith("/v1/me/") || appleCatalogLyricsEndpoint(path)

/** Catalogue credentials and their web origin are constructed in one place. */
internal fun appleCatalogRequest(url: HttpUrl, developerToken: String, musicUserToken: String? = null): Request.Builder {
    val token = appleTransportToken(developerToken) ?: throw AppleCatalogTokenMissingException()
    require(url.host == appleCatalogHost(url.encodedPath) &&
        if (appleCatalogWebEndpoint(url.encodedPath)) url.queryParameterValues("platform") == listOf("web")
        else "platform" !in url.queryParameterNames) { BackendText.appleCatalogPathInvalid }
    return Request.Builder().url(url)
        .header("Authorization", "Bearer $token")
        .header("Origin", "https://music.apple.com")
        .header("Referer", "https://music.apple.com/us/browse")
        .header("Accept", "application/json")
        .header("User-Agent", if (url.encodedPath.startsWith("/v1/me/")) "Music/5.7 Android/10" else
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36")
        .apply {
            if (requiresAppleAccountToken(url.encodedPath)) {
                val accountToken = appleTransportToken(musicUserToken) ?: throw AppleAccountTokenMissingException()
                val headerName = if (appleCatalogLyricsEndpoint(url.encodedPath)) "Media-User-Token" else "Music-User-Token"
                header(headerName, accountToken)
            }
        }
}

/** Extract only Apple's numeric code; response text never enters the Debug buffer. */
internal fun appleCatalogErrorCode(body: String): Int = try {
    val errors = (Json.parseToJsonElement(body) as? JsonObject)?.get("errors") as? JsonArray
    errors?.firstNotNullOfOrNull {
        ((it as? JsonObject)?.get("code") as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
    } ?: 0
} catch (_: SerializationException) {
    0
}

/** Account-authorized Apple HTTPS only; no server transport or CDN credentials. */
internal class AppleDeviceHttp(
    private val runtime: AppleRuntimeClient,
    private val expectedAccount: String? = null,
    private val expectedSession: AppleDeviceSession? = null,
) {
    internal data class Reply(val code: Int, val body: String, val retryAfter: String?)

    /** Read-only preflight for subscriber endpoints; performs no network call beyond the runtime transport. */
    suspend fun requireAccountToken() {
        if (runtime.transport(catalogRoute = 5).musicUserToken.isBlank()) {
            PlaybackDebugDiagnostics.appleCatalog(route = 5, step = PlaybackDebugDiagnostics.APPLE_STEP_TOKEN_NOT_SENT,
                session = runtime.catalogDiagnosticSession())
            throw AppleAccountTokenMissingException()
        }
    }

    suspend fun request(url: HttpUrl, body: String? = null, expectedAccount: String? = this.expectedAccount,
        method: String = if (body == null) "GET" else "POST"): Reply {
        require(method == "GET" && body == null || method == "POST") { BackendText.appleCatalogPathInvalid }
        val catalog = url.host in CATALOG_HOSTS && url.encodedPath.startsWith("/v1/")
        val subscriber = catalog && requiresAppleAccountToken(url.encodedPath)
        val route = appleCatalogRoute(url)
        val playback = url.host in PLAYBACK_HOSTS && url.encodedPath in PLAYBACK_PATHS
        require(url.scheme == "https" && url.username.isEmpty() && url.password.isEmpty() &&
            url.port == 443 && (catalog || playback)) { BackendText.appleCatalogPathInvalid }
        val consumer = "http:${java.util.UUID.randomUUID()}"
        runtime.retainLease(consumer)
        try {
            val identity = runtime.transport(expectedSession, catalogRoute = if (catalog) route else 0)
            if (expectedAccount != null && identity.accountId != expectedAccount) throw IOException(BackendText.appleCacheSourceMismatch)
            runtime.requireCurrent(identity)
            if ((playback || subscriber) && identity.musicUserToken.isBlank()) {
                if (catalog) PlaybackDebugDiagnostics.appleCatalog(route,
                    step = PlaybackDebugDiagnostics.APPLE_STEP_TOKEN_NOT_SENT, session = runtime.catalogDiagnosticSession())
                throw AppleAccountTokenMissingException()
            }
            val builder = if (catalog) {
                appleCatalogRequest(url, identity.developerToken,
                    identity.musicUserToken.takeIf { subscriber && it.isNotBlank() })
            } else {
                Request.Builder().url(url)
                    .header("Authorization", "Bearer ${identity.developerToken}")
                    .header("Origin", "https://music.apple.com")
                    .header("Accept", "application/json")
                    .header("User-Agent", "Music/5.7 Android/10")
                    .header("X-Apple-Music-User-Token", identity.musicUserToken)
            }
            if (method == "POST") builder.post(body.orEmpty().toRequestBody(JSON_TYPE))
            if (catalog) PlaybackDebugDiagnostics.appleCatalog(route, step = 4, session = runtime.catalogDiagnosticSession())
            val reply = try {
                execute(builder.build())
            } catch (error: IOException) {
                if (catalog) PlaybackDebugDiagnostics.appleCatalog(route, step = 8)
                throw error
            }
            runtime.requireCurrent(identity)
            if (expectedAccount != null && identity.accountId != expectedAccount) throw IOException(BackendText.appleCacheSourceMismatch)
            if (catalog && BuildConfig.DEBUG) {
                PlaybackDebugDiagnostics.appleCatalog(route,
                    step = if (reply.code in 200..299) 5 else PlaybackDebugDiagnostics.APPLE_STEP_REQUEST_REJECTED,
                    httpStatus = reply.code, appleCode = if (reply.code in 200..299) 0 else appleCatalogErrorCode(reply.body),
                    session = runtime.catalogDiagnosticSession())
            }
            if (url.encodedPath.startsWith("/v1/me/") && (reply.code == 401 || reply.code == 403)) {
                runtime.rejectAccountToken(identity, reply.code)
            }
            return reply
        } finally {
            runtime.releaseLease(consumer)
        }
    }

    suspend fun license(adamId: String, uri: String, challenge: ByteArray): ByteArray {
        require(adamId.isNotEmpty() && adamId.all(Char::isDigit)) { BackendText.appleTrackIdInvalid }
        val body = JSONObject().put("adamId", adamId).put("uri", uri)
            .put("challenge", Base64.encodeToString(challenge, Base64.NO_WRAP))
            .put("key-system", "com.widevine.alpha").put("isLibrary", false).put("user-initiated", true)
        val reply = request(LICENSE_URL, body.toString())
        if (reply.code !in 200..299) throw IOException(BackendText.licenseRejected)
        val response = JSONObject(reply.body)
        if (response.optJSONArray("errors")?.length()?.let { it != 0 } == true) throw IOException(BackendText.licenseRejected)
        val encoded = (response.opt("license") as? String)?.takeIf(String::isNotBlank)
            ?: throw IOException(BackendText.licenseRejected)
        return try { Base64.decode(encoded, Base64.DEFAULT) }
        catch (error: IllegalArgumentException) { throw IOException(BackendText.licenseRejected, error) }
    }

    private suspend fun execute(request: Request): Reply = suspendCancellableCoroutine { continuation ->
        val transport = if (request.method == "POST" && (request.url.encodedPath.startsWith("/v1/me/library") ||
            request.url.encodedPath == "/v1/me/favorites")) libraryWriteClient else client
        val call = transport.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                if (!continuation.isCancelled) continuation.resumeWithException(error)
            }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val reply = response.use {
                        val body = it.body
                        val text = if (body == null) "" else if (request.url.encodedPath.startsWith("/v1/me/library") ||
                            request.url.encodedPath == "/v1/me/favorites") {
                            val source = body.source()
                            source.request(MAX_LIBRARY_RESPONSE_BYTES + 1)
                            if (source.buffer.size > MAX_LIBRARY_RESPONSE_BYTES) throw IOException("Apple library response exceeds limit")
                            source.readUtf8()
                        } else body.string()
                        Reply(it.code, text, it.header("Retry-After"))
                    }
                    if (!continuation.isCancelled) continuation.resume(reply)
                } catch (error: IOException) {
                    if (!continuation.isCancelled) continuation.resumeWithException(error)
                }
            }
        })
    }

    private companion object {
        const val MAX_LIBRARY_RESPONSE_BYTES = 8L * 1024 * 1024
        val client = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).build()
        val libraryWriteClient = client.newBuilder().retryOnConnectionFailure(false).build()
        val CATALOG_HOSTS = setOf("api.music.apple.com", "amp-api.music.apple.com", "amp-api-edge.music.apple.com")
        val PLAYBACK_HOSTS = setOf("play.music.apple.com", "play.itunes.apple.com")
        val PLAYBACK_PATHS = setOf("/WebObjects/MZPlay.woa/wa/webPlayback", "/WebObjects/MZPlay.woa/wa/acquireWebPlaybackLicense")
        val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
        val LICENSE_URL = HttpUrl.Builder().scheme("https").host("play.itunes.apple.com")
            .addPathSegments("WebObjects/MZPlay.woa/wa/acquireWebPlaybackLicense").build()
    }
}
