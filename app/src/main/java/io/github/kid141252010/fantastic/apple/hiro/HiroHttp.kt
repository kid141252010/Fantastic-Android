/* SPDX-License-Identifier: AGPL-3.0-only
 * Adapted from Hiro (WorldObservationLog), hiro/auth/store.py and hiro/net.py,
 * commit d2c8a1ac40df9522bea47c8dadd5cf040bdd86cf.
 * Modified 2026-12-09: bounded, cancellable Android Kotlin transport; no logging.
 */
package io.github.kid141252010.fantastic.apple.hiro

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal interface HiroHttp {
    fun request(url: String, body: ByteArray = byteArrayOf(), headers: Map<String, String> = emptyMap(), method: String = "GET", maxBytes: Int = 4_194_304): HiroHttpResponse
    fun cancel()
}

internal class HiroHttpResponse(val status: Int, val body: ByteArray, val headers: List<Pair<String, String>>, val url: String) {
    fun header(name: String): String = headers.firstOrNull { it.first.equals(name, true) }?.second.orEmpty()
}

/** Raw redirects are returned to StoreClient so cookies and signatures are rebuilt per hop. */
internal class HiroOkHttp(private val checkActive: () -> Unit) : HiroHttp {
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS).callTimeout(45, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    private val cancellation = AtomicLong()

    override fun cancel() {
        cancellation.incrementAndGet()
        calls.forEach { it.cancel() }
    }

    override fun request(url: String, body: ByteArray, headers: Map<String, String>, method: String, maxBytes: Int): HiroHttpResponse {
        if (maxBytes !in 1..16_777_216 || body.size > 4_194_304) throw HiroError("apple_http_body_invalid")
        val generation = cancellation.get()
        val target = HiroUrls.requireApple(url)
        val verb = method.uppercase(java.util.Locale.ROOT)
        if (verb !in setOf("GET", "HEAD", "POST", "PUT")) throw HiroError("apple_http_method_invalid")
        val call = try {
            val builder = Request.Builder().url(target)
            headers.forEach { (name, value) -> builder.header(name, value) }
            builder.method(verb, if (verb == "POST" || verb == "PUT") body.toRequestBody(null) else null)
            client.newCall(builder.build())
        } catch (_: IllegalArgumentException) {
            throw HiroError("apple_http_request_invalid")
        }
        calls.add(call)
        try {
            // Register first: cancellation either cancels this call or fails the operation fence.
            checkActive()
            if (generation != cancellation.get() || Thread.currentThread().isInterrupted) {
                call.cancel()
                throw HiroError("apple_login_cancelled")
            }
            return call.execute().use { response ->
                val pairs = (0 until response.headers.size).map { response.headers.name(it) to response.headers.value(it) }
                if (response.code in REDIRECTS) {
                    HiroUrls.redirect(target.toString(), response.header("Location").orEmpty())
                }
                val responseBody = response.body ?: throw HiroError("apple_http_body_invalid", response.code)
                val length = responseBody.contentLength()
                if (length > maxBytes) throw HiroError("apple_http_body_invalid", response.code)
                val output = ByteArrayOutputStream(if (length in 0..maxBytes.toLong()) length.toInt() else minOf(8192, maxBytes))
                responseBody.byteStream().use { input ->
                    val chunk = ByteArray(8192)
                    var count = 0
                    while (true) {
                        if (generation != cancellation.get()) throw HiroError("apple_login_cancelled")
                        val n = input.read(chunk)
                        if (n < 0) break
                        if (n > maxBytes - count) throw HiroError("apple_http_body_invalid", response.code)
                        output.write(chunk, 0, n)
                        count += n
                    }
                }
                HiroHttpResponse(response.code, output.toByteArray(), pairs, target.toString())
            }
        } catch (failure: HiroError) {
            throw failure
        } catch (failure: IOException) {
            if (call.isCanceled() || generation != cancellation.get()) throw HiroError("apple_login_cancelled")
            // Classify locally. Never forward a URL, exception message or certificate chain.
            val causes = generateSequence<Throwable>(failure) { it.cause }.take(8).toList()
            val category = when {
                causes.any { it is java.security.cert.CertificateException ||
                    it is java.security.cert.CertPathValidatorException ||
                    it is javax.net.ssl.SSLPeerUnverifiedException } -> HiroNetworkFailure.Certificate
                causes.any { it is java.net.UnknownHostException } -> HiroNetworkFailure.Dns
                causes.any { it is java.io.InterruptedIOException } -> HiroNetworkFailure.Timeout
                causes.any { it is javax.net.ssl.SSLException } -> HiroNetworkFailure.Tls
                causes.any { it is java.net.ConnectException } -> HiroNetworkFailure.Connect
                else -> HiroNetworkFailure.Io
            }
            throw HiroError("apple_http_failed", networkFailure = category)
        } finally {
            calls.remove(call)
        }
    }

    companion object {
        internal val REDIRECTS = setOf(301, 302, 303, 307, 308)
    }
}

internal object HiroUrls {
    fun requireApple(value: String): HttpUrl {
        val uri = try { URI(value) } catch (_: Exception) { throw HiroError("apple_http_url_invalid") }
        val host = uri.host?.lowercase(java.util.Locale.ROOT) ?: throw HiroError("apple_http_url_invalid")
        if (uri.scheme != "https" || uri.rawUserInfo != null || uri.fragment != null || uri.port !in setOf(-1, 443) ||
            !isAppleHost(host) || '\\' in value || value.any { it <= ' ' || it == '\u007f' }) throw HiroError("apple_http_url_invalid")
        val url = value.toHttpUrlOrNull() ?: throw HiroError("apple_http_url_invalid")
        if (url.host != host || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty()) throw HiroError("apple_http_url_invalid")
        return url
    }

    fun isAppleHost(host: String): Boolean = host == "apple.com" || host.endsWith(".apple.com") || host == "mzstatic.com" || host.endsWith(".mzstatic.com")

    fun redirect(base: String, location: String): String {
        if (location.isEmpty()) throw HiroError("apple_http_redirect_invalid")
        val resolved = requireApple(base).resolve(location) ?: throw HiroError("apple_http_redirect_invalid")
        // Validate the un-normalized reference too: HttpUrl would otherwise erase userinfo/ports.
        val raw = try { URI(base).resolve(location).toString() } catch (_: Exception) { throw HiroError("apple_http_redirect_invalid") }
        requireApple(raw)
        return requireApple(resolved.toString()).toString()
    }
}
