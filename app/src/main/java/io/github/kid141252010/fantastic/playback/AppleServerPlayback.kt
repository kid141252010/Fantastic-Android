package io.github.kid141252010.fantastic.playback

import android.util.Base64
import android.os.SystemClock
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.data.BackendText
import io.github.kid141252010.fantastic.data.FantasticServerConfig
import io.github.kid141252010.fantastic.data.SourceStatus
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

/** App-owned server templates. No account credentials, templates or license replies reach disk. */
internal class AppleServerPlayback(private val app: FantasticApp) {
    private data class TemplateKey(val config: FantasticServerConfig, val song: String, val uri: String)
    private data class Template(val handle: Long, val expiresAt: Long)
    private data class Reply(val body: ByteArray, val maxAgeSeconds: Int?)
    private val http = app.api.client.newBuilder().followRedirects(false).followSslRedirects(false)
        .callTimeout(30, TimeUnit.SECONDS).build()
    private val templates = LinkedHashMap<TemplateKey, Template>(8, 0.75f, true)
    private val lock = Any()
    private val replayLock = Any()
    private val loading = Mutex()
    val replayCache = AppleReplayCache<AppleResolvedTrack>()

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            app.prefs.serverState.collect {
                synchronized(replayLock) {
                    val current = app.prefs.serverState.value
                    replayCache.updateSession(AppleReplaySession(current.generation, 0L, current.baseUrl))
                }
                synchronized(lock) { discardStaleTemplates() }
            }
        }
    }

    fun requireCurrent(config: FantasticServerConfig) {
        if (app.prefs.serverState.value != config) throw IOException(BackendText.appleCacheSourceMismatch)
    }

    fun selectSession(config: FantasticServerConfig): AppleReplaySession = synchronized(replayLock) {
        requireCurrent(config)
        val session = AppleReplaySession(config.generation, 0L, config.baseUrl)
        replayCache.updateSession(session)
        requireCurrent(config)
        session
    }

    private fun endpoint(config: FantasticServerConfig, path: String): HttpUrl {
        requireCurrent(config)
        val base = SourceStatus.normalizeBaseUrl(config.baseUrl) ?: throw IOException(BackendText.serverInvalid)
        return (base.trimEnd('/') + path).toHttpUrl()
    }

    suspend fun manifest(config: FantasticServerConfig, adamId: String): ApplePlaybackManifest {
        require(adamId.isNotEmpty() && adamId.all { it in '0'..'9' })
        val data = data(request(config, Request.Builder().url(endpoint(config, "/parse/song/$adamId")).build()))
        val master = data.optString("masterUrl").takeIf(String::isNotBlank)
            ?: throw IOException(BackendText.appleQualitiesUnavailable)
        val url = mediaUrl(master)
        if (url.encodedPath.endsWith(".m3u8", ignoreCase = true)) return ApplePlaybackManifest(url.toString())
        // Only a successful non-master response permits AAC-LC webplayback. HTTP/business failures propagate.
        val fallback = data(request(config, Request.Builder().url(endpoint(config, "/mv/webplayback/$adamId")).build()))
        val media = fallback.optString("m3u8").takeIf(String::isNotBlank)
            ?: throw IOException(BackendText.appleQualitiesUnavailable)
        return ApplePlaybackManifest(mediaUrl(media).toString(), directMedia = true)
    }

    suspend fun license(config: FantasticServerConfig, adamId: String, uri: String, challenge: ByteArray): ByteArray {
        require(adamId.isNotEmpty() && adamId.all { it in '0'..'9' } && uri.startsWith("data:") && uri.length <= 65_536)
        val body = JSONObject().put("adamId", adamId).put("uri", uri)
            .put("challenge", Base64.encodeToString(challenge, Base64.NO_WRAP)).toString()
        val result = data(request(config, Request.Builder().url(endpoint(config, "/mv/license"))
            .post(body.toRequestBody("application/json".toMediaType())).build()))
        val encoded = result.optString("license").takeIf(String::isNotBlank) ?: throw IOException(BackendText.licenseRejected)
        return try { Base64.decode(encoded, Base64.DEFAULT) }
        catch (error: IllegalArgumentException) { throw IOException(BackendText.licenseRejected, error) }
    }

    suspend fun decrypt(config: FantasticServerConfig, bytes: ByteArray, samples: List<AppleEncryptedSample>,
        adamId: String, uri: String): ByteArray {
        val key = TemplateKey(config, adamId, uri)
        // Single-flight loading and handle use share one owner. Configuration invalidation cannot free an active JNI handle.
        return loading.withLock {
            requireCurrent(config)
            val cached = synchronized(lock) {
                discardStaleTemplates()
                templates[key]
            }
            if (cached == null) {
                val reply = if (adamId == "0" && uri == PREFETCH_URI) {
                    Reply(withContext(Dispatchers.IO) { app.assets.open("apple/prefetch-template.json").use { it.readBytes() } }, null)
                } else {
                    require(uri.startsWith("skd://") && uri != PREFETCH_URI)
                    val url = endpoint(config, "/key").newBuilder().addQueryParameter("adamId", adamId)
                        .addQueryParameter("uri", uri).build()
                    request(config, Request.Builder().url(url).build())
                }
                try {
                    withContext(Dispatchers.Default) {
                        synchronized(lock) {
                            requireCurrent(config)
                            val handle = try { Temari.open(reply.body) }
                            catch (error: LinkageError) { throw IOException(BackendText.audioFormatInvalid, error) }
                            if (handle == 0L) throw IOException(BackendText.appleSegmentFormatInvalid)
                            val ttl = reply.maxAgeSeconds?.toLong()?.times(1_000L) ?: 3_600_000L
                            templates[key] = Template(handle, SystemClock.elapsedRealtime() + ttl)
                            while (templates.size > MAX_TEMPLATES) {
                                val oldest = templates.entries.iterator()
                                val entry = oldest.next()
                                oldest.remove()
                                Temari.close(entry.value.handle)
                            }
                        }
                    }
                } finally { reply.body.fill(0) }
            }
            withContext(Dispatchers.Default) {
                val context = currentCoroutineContext()
                synchronized(lock) {
                    requireCurrent(config)
                    val template = templates[key] ?: throw IOException(BackendText.appleCacheSourceMismatch)
                    for (sample in samples) {
                        context.ensureActive()
                        requireCurrent(config)
                        // The existing JNI ABI accepts a single sample array, not an offset into the fragment.
                        val input = bytes.copyOfRange(sample.start, sample.end)
                        val plain = try { Temari.decrypt(template.handle, input) } finally { input.fill(0) }
                        try {
                            if (plain == null || plain.size != sample.size) {
                                templates.remove(key)?.let { Temari.close(it.handle) }
                                throw IOException(BackendText.appleSegmentFormatInvalid)
                            }
                            plain.copyInto(bytes, sample.start)
                        } finally { plain?.fill(0) }
                    }
                    requireCurrent(config)
                    bytes
                }
            }
        }
    }

    private fun discardStaleTemplates() {
        val current = app.prefs.serverState.value
        val now = SystemClock.elapsedRealtime()
        val iterator = templates.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key.config != current || entry.value.expiresAt <= now) {
                iterator.remove()
                Temari.close(entry.value.handle)
            }
        }
    }

    private fun data(reply: Reply): JSONObject {
        val body = try { JSONObject(reply.body.toString(Charsets.UTF_8)) }
        catch (_: org.json.JSONException) { throw IOException(BackendText.stateJsonObject) }
        val code = body.opt("code") as? Number ?: throw IOException(BackendText.wrapperStatusInvalid)
        if (code.toLong() != 0L) throw IOException("${BackendText.wrapperRequestFailed} (code=${code.toLong()})")
        return body.optJSONObject("data") ?: throw IOException(BackendText.wrapperStatusInvalid)
    }

    private suspend fun request(config: FantasticServerConfig, request: Request): Reply {
        requireCurrent(config)
        val result = suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(IOException(BackendText.wrapperRequestFailed))
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val reply = response.use {
                            if (!it.isSuccessful) throw IOException("${BackendText.wrapperRequestFailed} (HTTP ${it.code})")
                            val body = it.body ?: throw IOException(BackendText.audioResponseEmpty)
                            if (body.contentLength() > MAX_REPLY_BYTES) throw IOException(BackendText.downloadFileTooLarge)
                            val source = body.source()
                            if (source.request(MAX_REPLY_BYTES + 1L)) throw IOException(BackendText.downloadFileTooLarge)
                            Reply(source.readByteArray(), it.cacheControl.maxAgeSeconds.takeIf { seconds -> seconds >= 0 })
                        }
                        if (continuation.isActive) continuation.resume(reply)
                    } catch (error: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
                }
            })
        }
        requireCurrent(config)
        return result
    }

    private fun mediaUrl(value: String): HttpUrl {
        val url = value.toHttpUrlOrNull() ?: throw IOException(BackendText.appleMediaUriInvalid)
        if (url.scheme != "https" || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            !(url.host == "apple.com" || url.host.endsWith(".apple.com") || url.host.endsWith(".mzstatic.com"))) {
            throw IOException(BackendText.appleMediaUriInvalid)
        }
        return url
    }

    private companion object {
        const val PREFETCH_URI = "skd://itunes.apple.com/P000000000/s1/e1"
        const val MAX_TEMPLATES = 8
        const val MAX_REPLY_BYTES = 16_777_216L
    }
}
