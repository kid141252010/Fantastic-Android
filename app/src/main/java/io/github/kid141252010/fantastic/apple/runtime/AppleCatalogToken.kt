package io.github.kid141252010.fantastic.apple.runtime

import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Cadence-compatible MusicKit developer token read from Apple's public web player.
 *
 * The on-device StoreServices path produces the same token, but its libcurl fetch can
 * fail independently of the account session. Catalogue access needs only this public
 * token, so keep a small verified fallback in the app process.
 *
 * Method adapted from dstdoll/cadence `DevToken.kt` at 5830ab0 (MIT; see assets/licenses/cadence.txt).
 */
internal object AppleCatalogToken {
    private const val PAGE = "https://music.apple.com/us/browse"
    private const val ORIGIN = "https://music.apple.com"
    private const val WEB_PLAYER_KID = "WebPlayKid"
    private const val RENEW_BEFORE_EXPIRY_S = 24 * 60 * 60L
    private const val MAX_DOCUMENT_BYTES = 8 * 1024 * 1024
    private const val DESKTOP_UA =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"

    private val SCRIPT = Regex("""src="(/assets/index[^"]+\.js)"""")
    private val JWT = Regex("""eyJ[A-Za-z0-9_-]{10,}\.eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{20,}""")
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    @Volatile private var cachedToken: Pair<String, Long>? = null

    /** The cached token while it still has more than a day left; no network. */
    fun cached(nowSeconds: Long = System.currentTimeMillis() / 1000): String? =
        cachedToken?.takeIf { (token, expiry) -> expiry - nowSeconds > RENEW_BEFORE_EXPIRY_S }?.first

    /** Blocking network: call off the main thread. */
    @Synchronized
    fun ensure(): String? {
        cached()?.let { return it }
        val token = runCatching { fetch() }.getOrNull() ?: return null
        val expiry = expiry(token) ?: return null
        cachedToken = token to expiry
        return token
    }

    private fun fetch(): String? {
        val page = get(PAGE, "text/html") ?: return null
        val script = SCRIPT.find(page)?.groupValues?.get(1) ?: return null
        val js = get(ORIGIN + script, "*/*") ?: return null
        return JWT.findAll(js).map { it.value }.firstOrNull(::isWebPlayerToken)
    }

    private fun get(url: String, accept: String): String? {
        val request = Request.Builder().url(url)
            .header("User-Agent", DESKTOP_UA)
            .header("Accept", accept)
            .build()
        return client.newCall(request).execute().use { response ->
            val finalHost = response.request.url.host
            if (finalHost != "music.apple.com") throw IOException("unexpected_apple_origin")
            if (response.code != 200) return null
            val length = response.body?.contentLength() ?: -1L
            if (length > MAX_DOCUMENT_BYTES) throw IOException("apple_document_too_large")
            val bytes = response.body?.bytes() ?: return null
            if (bytes.size > MAX_DOCUMENT_BYTES) throw IOException("apple_document_too_large")
            bytes.toString(Charsets.UTF_8)
        }
    }

    private fun isWebPlayerToken(token: String): Boolean {
        val header = jsonPart(token, 0) ?: return false
        val body = jsonPart(token, 1) ?: return false
        if (header.optString("alg") != "ES256" || header.optString("kid") != WEB_PLAYER_KID) return false
        if (body.optString("iss").isBlank()) return false
        val expiry = body.optLong("exp", 0)
        val issued = body.optLong("iat", 0)
        val now = System.currentTimeMillis() / 1000
        if (expiry <= now + 60 || issued <= 0 || issued > now + 300) return false
        val audience = body.optString("aud")
        if (audience.isNotEmpty() && audience != "https://amp-api.music.apple.com" && audience != "music") return false
        return token.split('.').getOrNull(2)?.isNotEmpty() == true
    }

    private fun expiry(token: String): Long? = jsonPart(token, 1)?.optLong("exp", 0)?.takeIf { it > 0 }

    private fun jsonPart(token: String, index: Int): JSONObject? = runCatching {
        val part = token.split('.')[index]
        val padded = part + "=".repeat((4 - part.length % 4) % 4)
        val decoded = Base64.getUrlDecoder().decode(padded).toString(Charsets.UTF_8)
        JSONObject(decoded)
    }.getOrNull()
}
