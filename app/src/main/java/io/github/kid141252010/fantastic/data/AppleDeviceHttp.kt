package io.github.kid141252010.fantastic.data

import android.util.Base64
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeClient
import io.github.kid141252010.fantastic.apple.runtime.AppleDeviceSession
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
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

/** Account-authorized Apple HTTPS only; no server transport or CDN credentials. */
internal class AppleDeviceHttp(
    private val runtime: AppleRuntimeClient,
    private val expectedAccount: String? = null,
    private val expectedSession: AppleDeviceSession? = null,
) {
    internal data class Reply(val code: Int, val body: String, val retryAfter: String?)

    /** Read-only preflight for subscriber endpoints; performs no network call beyond the runtime transport. */
    suspend fun requireAccountToken() {
        if (runtime.transport().musicUserToken.isBlank()) throw AppleAccountTokenMissingException()
    }

    suspend fun request(url: HttpUrl, body: String? = null, expectedAccount: String? = this.expectedAccount): Reply {
        val catalog = url.host in CATALOG_HOSTS && url.encodedPath.startsWith("/v1/")
        val subscriber = catalog && url.encodedPath.startsWith("/v1/me/")
        val playback = url.host in PLAYBACK_HOSTS && url.encodedPath in PLAYBACK_PATHS
        require(url.scheme == "https" && url.username.isEmpty() && url.password.isEmpty() &&
            url.port == 443 && (catalog || playback)) { BackendText.appleCatalogPathInvalid }
        val consumer = "http:${java.util.UUID.randomUUID()}"
        runtime.retainLease(consumer)
        try {
            val identity = runtime.transport(expectedSession)
            if (expectedAccount != null && identity.accountId != expectedAccount) throw IOException(BackendText.appleCacheSourceMismatch)
            runtime.requireCurrent(identity)
            if ((playback || subscriber) && identity.musicUserToken.isBlank()) {
                throw AppleAccountTokenMissingException()
            }
            val builder = Request.Builder().url(url)
                .header("Authorization", "Bearer ${identity.developerToken}")
                .header("Origin", "https://music.apple.com")
                .header("Accept", "application/json")
                .header("User-Agent", "Music/5.7 Android/10")
            if (identity.musicUserToken.isNotBlank()) {
                // Cadence sends both spellings on catalogue calls: `media-user-token` is the one
                // the web wrapper reads and `Music-User-Token` is the MusicKit spelling. Playback
                // licensing goes to MZPlay, which takes `X-Apple-Music-User-Token` instead.
                if (playback) {
                    builder.header("X-Apple-Music-User-Token", identity.musicUserToken)
                } else {
                    builder.header("media-user-token", identity.musicUserToken)
                    builder.header("Music-User-Token", identity.musicUserToken)
                }
            }
            if (body != null) builder.post(body.toRequestBody(JSON_TYPE))
            val reply = execute(builder.build())
            runtime.requireCurrent(identity)
            if (expectedAccount != null && identity.accountId != expectedAccount) throw IOException(BackendText.appleCacheSourceMismatch)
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
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                if (!continuation.isCancelled) continuation.resumeWithException(error)
            }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val reply = response.use { Reply(it.code, it.body?.string().orEmpty(), it.header("Retry-After")) }
                    if (!continuation.isCancelled) continuation.resume(reply)
                } catch (error: IOException) {
                    if (!continuation.isCancelled) continuation.resumeWithException(error)
                }
            }
        })
    }

    private companion object {
        val client = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).build()
        val CATALOG_HOSTS = setOf("api.music.apple.com")
        val PLAYBACK_HOSTS = setOf("play.music.apple.com", "play.itunes.apple.com")
        val PLAYBACK_PATHS = setOf("/WebObjects/MZPlay.woa/wa/webPlayback", "/WebObjects/MZPlay.woa/wa/acquireWebPlaybackLicense")
        val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
        val LICENSE_URL = HttpUrl.Builder().scheme("https").host("play.itunes.apple.com")
            .addPathSegments("WebObjects/MZPlay.woa/wa/acquireWebPlaybackLicense").build()
    }
}
