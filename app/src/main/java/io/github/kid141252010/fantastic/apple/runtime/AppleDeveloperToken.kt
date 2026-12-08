package io.github.kid141252010.fantastic.apple.runtime

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The MusicKit developer token catalogue requests carry as `Authorization: Bearer`.
 *
 * Ported from Cadence `DevToken.kt` at 5830ab0 (MIT; see assets/licenses/cadence.txt): the player
 * page names one `/assets/index~<hash>.js`, and the first JWT in that script whose header has
 * `kid=WebPlayKid` is the token. No other source exists in this app.
 *
 * Only numeric outcomes are exposed. Token contents never leave this object.
 */
internal object AppleDeveloperToken {
    const val STAGE_NONE = 0
    const val STAGE_READY = 1
    const val STAGE_PAGE_HTTP = 2
    const val STAGE_NO_SCRIPT = 3
    const val STAGE_NO_JWT = 4
    const val STAGE_DNS = 5
    const val STAGE_TLS = 6
    const val STAGE_TIMEOUT = 7
    const val STAGE_NETWORK = 8
    const val STAGE_BODY = 9
    const val STAGE_SCRIPT_HTTP = 10

    private const val PAGE = "https://music.apple.com/us/browse"
    private const val ORIGIN = "https://music.apple.com"
    private const val WEB_PLAYER_KID = "WebPlayKid"
    private const val RENEW_BEFORE_EXPIRY_S = 24 * 60 * 60L
    private const val MAX_PAGE_BYTES = 8 * 1024 * 1024
    private const val MAX_SCRIPT_BYTES = 16 * 1024 * 1024
    private const val DESKTOP_UA =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"

    private val SCRIPT = Regex("""src="(/assets/index[^"]+\.js)"""")
    private val JWT = Regex("""eyJ[A-Za-z0-9_-]{10,}\.eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{20,}""")
    private val EXP = Regex(""""exp"\s*:\s*(\d+)"""")
    private val KID = Regex(""""kid"\s*:\s*"([^"]+)"""")

    @Volatile var stage = STAGE_NONE
        private set
    @Volatile var pageHttp = 0
        private set
    @Volatile var scriptHttp = 0
        private set
    @Volatile var redirect = 0
        private set
    @Volatile var bytes = 0
        private set
    @Volatile var candidates = 0
        private set
    private val tokenMutex = Mutex()

    private val dnsExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "apple-devtoken-dns").apply { isDaemon = true }
    }
    private val dohClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = resolve(hostname)
        })
        .build()

    private fun cacheFile(context: Context): File =
        File(File(context.filesDir, "apple"), "developer-token").also { it.parentFile?.mkdirs() }

    private fun cached(context: Context, nowSeconds: Long = System.currentTimeMillis() / 1000): String? =
        runCatching {
            val file = cacheFile(context)
            if (!file.isFile) return@runCatching null
            AtomicFile(file).openRead().bufferedReader().use { it.readText().trim() }
        }.getOrNull()?.takeIf { it.isNotEmpty() && isFresh(it, nowSeconds) }

    /**
     * The stored token while more than a day remains, otherwise a freshly read one.
     * File cache work stays off the main thread; both token HTTP calls support cancellation.
     */
    suspend fun ensure(context: Context, onMissing: () -> Unit = {}): String? = tokenMutex.withLock {
        stage = STAGE_NONE
        pageHttp = 0
        scriptHttp = 0
        redirect = 0
        bytes = 0
        candidates = 0
        cached(context)?.let {
            stage = STAGE_READY
            return@withLock it
        }
        onMissing()
        val token = try {
            fetch()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return@withLock null
        runCatching {
            val file = cacheFile(context)
            val atomic = AtomicFile(file)
            val output = atomic.startWrite()
            try {
                output.write(token.toByteArray(Charsets.UTF_8))
                atomic.finishWrite(output)
            } catch (error: Exception) {
                atomic.failWrite(output)
                throw error
            }
        }
        stage = STAGE_READY
        token
    }

    /** Cadence returns whatever the script names; freshness only gates the stored copy. */
    private suspend fun fetch(): String? {
        val page = get(PAGE, "text/html", MAX_PAGE_BYTES, page = true) ?: return null
        pageHttp = page.code
        if (page.code != 200) {
            stage = STAGE_PAGE_HTTP
            return null
        }
        if (page.redirect) redirect = 1
        val script = SCRIPT.find(page.body)?.groupValues?.get(1) ?: run {
            stage = STAGE_NO_SCRIPT
            return null
        }
        val js = get(ORIGIN + script, "*/*", MAX_SCRIPT_BYTES, page = false) ?: return null
        scriptHttp = js.code
        if (js.code != 200) {
            stage = STAGE_SCRIPT_HTTP
            return null
        }
        if (js.redirect) redirect = 1
        val found = JWT.findAll(js.body).map { it.value }.toList()
        candidates = found.size
        return found.firstOrNull {
            header(it)?.let { head -> KID.find(head)?.groupValues?.get(1) } == WEB_PLAYER_KID
        } ?: run {
            stage = STAGE_NO_JWT
            null
        }
    }

    private data class Reply(
        val code: Int,
        val body: String,
        val redirect: Boolean,
    )

    private suspend fun get(url: String, accept: String, limit: Int, page: Boolean): Reply? {
        val request = Request.Builder().url(url)
            .header("User-Agent", DESKTOP_UA)
            .header("Accept", accept)
            .build()
        return try {
            val reply = suspendCancellableCoroutine<Reply> { continuation ->
                val call = client.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, error: IOException) {
                        if (!continuation.isCancelled) continuation.resumeWithException(error)
                    }
                    override fun onResponse(call: Call, response: Response) {
                        try {
                            val reply = response.use { Reply(it.code, it.body?.string().orEmpty(), it.request.url != request.url) }
                            if (!continuation.isCancelled) continuation.resume(reply)
                        } catch (error: IOException) {
                            if (!continuation.isCancelled) continuation.resumeWithException(error)
                        }
                    }
                })
            }
            currentCoroutineContext().ensureActive()
            if (reply.body.length > limit) {
                stage = STAGE_BODY
                null
            } else {
                bytes = if (page) reply.body.length else bytes + reply.body.length
                reply
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            stage = classify(error)
            null
        }
    }

    private fun classify(error: Throwable): Int = when (error) {
        is UnknownHostException -> STAGE_DNS
        is javax.net.ssl.SSLException -> STAGE_TLS
        is java.net.SocketTimeoutException, is java.io.InterruptedIOException -> STAGE_TIMEOUT
        else -> STAGE_NETWORK
    }

    private fun resolve(hostname: String): List<InetAddress> {
        val system = try {
            val future = dnsExecutor.submit<List<InetAddress>> {
                InetAddress.getAllByName(hostname).toList()
            }
            try {
                future.get(4, TimeUnit.SECONDS)
            } catch (error: Exception) {
                future.cancel(true)
                null
            }
        } catch (_: Exception) {
            null
        }
        val ipv4 = system?.filterIsInstance<Inet4Address>()?.takeIf { it.isNotEmpty() }
        if (ipv4 != null) return ipv4
        val doh = dohLookup(hostname)
        if (doh.isNotEmpty()) return doh
        return system?.takeIf { it.isNotEmpty() }
            ?: throw UnknownHostException("DNS failed for $hostname")
    }

    private fun dohLookup(hostname: String): List<InetAddress> = runCatching {
        val query = URLEncoder.encode(hostname, "UTF-8")
        val request = Request.Builder()
            .url("https://1.1.1.1/dns-query?name=$query&type=A")
            .header("Accept", "application/dns-json")
            .build()
        dohClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use emptyList()
            val body = response.body?.string().orEmpty()
            val answers = org.json.JSONObject(body).optJSONArray("Answer") ?: return@use emptyList()
            (0 until answers.length()).mapNotNull { index ->
                val answer = answers.optJSONObject(index) ?: return@mapNotNull null
                if (answer.optInt("type") != 1) return@mapNotNull null
                runCatching { InetAddress.getByName(answer.optString("data")) }.getOrNull()
            }.filterIsInstance<Inet4Address>()
        }
    }.getOrDefault(emptyList())

    private fun isFresh(token: String, nowSeconds: Long): Boolean {
        val expiry = expiry(token) ?: return false
        return expiry - nowSeconds > RENEW_BEFORE_EXPIRY_S
    }

    private fun expiry(token: String): Long? =
        part(token, 1)?.let { EXP.find(it)?.groupValues?.get(1)?.toLongOrNull() }

    private fun header(token: String): String? = part(token, 0)

    private fun part(token: String, index: Int): String? = runCatching {
        val raw = token.split('.')[index]
        val padded = raw + "=".repeat((4 - raw.length % 4) % 4)
        Base64.getUrlDecoder().decode(padded).toString(Charsets.UTF_8)
    }.getOrNull()
}
