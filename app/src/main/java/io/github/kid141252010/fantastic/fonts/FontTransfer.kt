package io.github.kid141252010.fantastic.fonts

import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrl

internal class FontFailure(val detail: FontMessage) : IOException(detail.problem.name)

/** A credential-free client; redirect and transfer policy never affect the music client. */
internal class FontHttp {
    private val client = OkHttpClient.Builder()
        .dispatcher(okhttp3.Dispatcher().apply { maxRequests = 1; maxRequestsPerHost = 1 })
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
    @Volatile private var active: Call? = null
    fun cancel() { active?.cancel() }

    fun open(url: String, hosts: Set<String>, range: String? = null, validator: String? = null): Response {
        var target = url.toHttpUrl()
        repeat(6) { redirects ->
            if (target.scheme != "https" || target.host !in hosts || target.username.isNotEmpty() || target.password.isNotEmpty()) {
                throw FontFailure(FontMessage(FontProblem.Integrity, "redirect"))
            }
            val request = Request.Builder().url(target).header("Accept-Encoding", "identity")
            if (range != null) request.header("Range", range)
            if (validator != null) request.header("If-Range", validator)
            val call = client.newCall(request.build())
            active = call
            val response = call.execute()
            if (response.code !in listOf(301, 302, 303, 307, 308)) return response
            val next = response.header("Location")?.let { target.resolve(it) }
            response.close()
            if (next == null || redirects == 5) throw FontFailure(FontMessage(FontProblem.Http, "redirect", target.host))
            target = next
        }
        throw FontFailure(FontMessage(FontProblem.Http, "redirect"))
    }

    fun small(url: String, route: FontRoute, limit: Long): ByteArray {
        val source = url.toHttpUrl()
        val target = routed(url, route)
        return open(target, setOf(source.host, target.toHttpUrl().host)).use { response ->
            requireSuccess(response)
            val body = response.body ?: throw FontFailure(FontMessage(FontProblem.Http, "body", response.request.url.host))
            if (body.contentLength() > limit) throw FontFailure(FontMessage(FontProblem.Integrity, "catalog-size"))
            body.byteStream().use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer); if (count < 0) break
                    if (output.size().toLong() + count > limit) throw FontFailure(FontMessage(FontProblem.Integrity, "catalog-size"))
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
        }
    }

    companion object {
        fun routed(url: String, route: FontRoute): String = when (route) {
            FontRoute.Direct -> url
            FontRoute.GhProxy -> "https://gh-proxy.com/$url"
            FontRoute.GhFast -> "https://ghfast.top/$url"
            FontRoute.GhProxyOrg -> "https://gh-proxy.org/$url"
        }
        fun requireSuccess(response: Response) {
            if (response.isSuccessful) return
            val retry = response.header("Retry-After")?.let { value ->
                value.toLongOrNull() ?: runCatching {
                    val date = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US).parse(value)
                    ((date!!.time - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
                }.getOrDefault(0)
            } ?: 0
            throw FontFailure(FontMessage(if (response.code == 429 || response.code == 503 && retry > 0) FontProblem.RateLimited else FontProblem.Http,
                "http", response.request.url.host, response.code, retry))
        }
    }
}

@Serializable private data class FontResume(val route: FontRoute, val source: String, val validator: String = "")

/** The only font transfer is the unchanged, full PingFang TTC. */
internal class FontTransfer(
    private val staging: File,
    private val objects: File,
    private val http: FontHttp,
    private val policy: () -> FontMessage?,
    private val verifying: () -> Unit,
    private val progress: (Long, Long) -> Unit,
) {
    suspend fun acquire(spec: FontFileSpec, route: FontRoute): File {
        val destination = File(objects, spec.sha256 + ".font")
        if (destination.isFile && destination.length() == spec.size) return destination
        val partial = File(staging, spec.sha256 + ".part")
        val resume = AtomicFile(File(staging, spec.sha256 + ".resume"))
        val saved = try { Json.decodeFromString<FontResume>(resume.openRead().bufferedReader().use { it.readText() }) }
            catch (_: IOException) { null } catch (_: IllegalArgumentException) { null }
        var validator = saved?.validator.orEmpty()
        if (saved?.route != route || saved?.source != spec.transport.url || partial.length() > spec.size) { partial.delete(); validator = "" }
        if (partial.length() > 0 && validator.isEmpty() && partial.length() != spec.size) partial.delete()
        var restartAllowed = true
        while (partial.length() < spec.size) {
            currentCoroutineContext().ensureActive()
            policy()?.let { throw FontFailure(it) }
            val offset = partial.length()
            val url = FontHttp.routed(spec.transport.url, route)
            val hosts = spec.transport.redirectHosts.toSet() + spec.transport.url.toHttpUrl().host + url.toHttpUrl().host
            http.open(url, hosts, if (offset > 0) "bytes=$offset-${spec.size - 1}" else null,
                validator.takeIf { offset > 0 && it.isNotEmpty() }).use { response ->
                if (response.code == 416) {
                    if (!restartAllowed) throw FontFailure(FontMessage(FontProblem.Range, "416", response.request.url.host, 416))
                    restartAllowed = false; partial.delete(); validator = ""; return@use
                }
                FontHttp.requireSuccess(response)
                val append = response.code == 206 && offset > 0
                if (response.code == 206) {
                    val match = Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(response.header("Content-Range").orEmpty())
                    if (match == null || match.groupValues[1].toLong() != offset || match.groupValues[2].toLong() != spec.size - 1 ||
                        match.groupValues[3].toLong() != spec.size) throw FontFailure(FontMessage(FontProblem.Range, "content-range", response.request.url.host, 206))
                } else if (response.code == 200) partial.delete()
                else throw FontFailure(FontMessage(FontProblem.Range, "status", response.request.url.host, response.code))
                val body = response.body ?: throw FontFailure(FontMessage(FontProblem.Http, "body", response.request.url.host))
                val start = if (append) offset else 0L
                val expected = spec.size - start
                if (body.contentLength() >= 0 && body.contentLength() != expected) throw FontFailure(FontMessage(FontProblem.Range, "length", response.request.url.host))
                validator = response.header("ETag")?.takeUnless { it.startsWith("W/") } ?: response.header("Last-Modified").orEmpty()
                writeAtomic(resume, Json.encodeToString(FontResume(route, spec.transport.url, validator)).toByteArray())
                val started = android.os.SystemClock.elapsedRealtime()
                var lastEvent = started
                var received = 0L
                java.io.FileOutputStream(partial, append).use { output ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive(); policy()?.let { throw FontFailure(it) }
                            val count = input.read(buffer); if (count < 0) break
                            if (received + count > expected) throw FontFailure(FontMessage(FontProblem.Integrity, "overflow", response.request.url.host))
                            output.write(buffer, 0, count); received += count
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (now - lastEvent >= 150) {
                                progress(start + received, received * 1000 / (now - started).coerceAtLeast(1)); lastEvent = now
                            }
                            if (now - started >= 20_000 && (start + received) * 4 < spec.size && received * 1000 / (now - started) < 128 * 1024) {
                                throw FontFailure(FontMessage(FontProblem.Network, "slow", response.request.url.host))
                            }
                        }
                        if (received != expected) throw FontFailure(FontMessage(FontProblem.Network, "short-response", response.request.url.host))
                    }
                    output.fd.sync()
                }
                progress(start + received, 0)
            }
        }
        verifying()
        if (hashFile(partial) != spec.sha256) {
            partial.delete(); resume.delete(); throw FontFailure(FontMessage(FontProblem.Integrity, "font-hash"))
        }
        try { return install(partial, spec, objects) }
        finally { if (destination.isFile) { partial.delete(); resume.delete() } }
    }

    companion object {
        suspend fun install(source: File, spec: FontFileSpec, objects: File): File {
            currentCoroutineContext().ensureActive()
            if (source.length() != spec.size) throw FontFailure(FontMessage(FontProblem.Integrity, "font-size"))
            val destination = File(objects, spec.sha256 + ".font")
            if (!destination.exists() && !source.renameTo(destination)) throw IOException("font-install")
            return destination
        }

        fun hashFile(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
        fun writeAtomic(file: AtomicFile, bytes: ByteArray) {
            val output = file.startWrite()
            try { output.write(bytes); file.finishWrite(output) }
            catch (error: Exception) { file.failWrite(output); throw error }
        }
    }
}
