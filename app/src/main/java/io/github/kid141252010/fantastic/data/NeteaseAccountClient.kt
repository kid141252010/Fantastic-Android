package io.github.kid141252010.fantastic.data

import android.net.Uri
import android.os.Build
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.buffer
import okio.source
import org.bouncycastle.math.ec.rfc7748.X25519
import java.io.ByteArrayInputStream
import java.io.IOException
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Direct, unofficial NetEase account transport; never uses the configured Fantastic service.
 * Protocol reference: api-enhanced 2db6684453297ee86dec0492842f2320b08182d9,
 * module/{login_qr_key,login_qr_check,login_status,vip_info,recommend_songs,recommend_resource,
 * playlist_detail,song_detail,song_url_v1}.js and util/{option,request,crypto,config}.
 * VIP expiry comes from account-level associator/musicPackage, never profile or song flags.
 */
internal class NeteaseAccountClient(private val store: ProviderAccountStore) : ProviderWebPhoneAccountClient {
    override val provider = MusicProvider.Netease

    // A separate client prevents ambient service cookies, interceptors, redirects or public caching.
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()
    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()
    private val loginMutex = Mutex()
    private val loginStateLock = Any()
    private var pendingLogin: PendingLogin? = null
    private var pendingWebLogin: PendingWebLogin? = null
    private val xeapiMutex = Mutex()
    private var xeapiState: XeapiState? = null

    override suspend fun beginLogin(): ProviderQrChallenge = withContext(Dispatchers.IO) {
        loginOperation("qr_create") {
            loginMutex.withLock {
                val initialGeneration = store.generation(provider)
                synchronized(loginStateLock) { pendingLogin = null; pendingWebLogin = null }
                val cookies = CookieBundle().apply { seed("__remember_me", "true") }
                // QR is a browser authorization flow, not an Android device impersonation.
                val response = request(
                    "/api/login/qrcode/unikey",
                    buildJsonObject { put("type", 1); put("noCheckToken", true) },
                    cookies, Mode.Weapi,
                ).successful()
                val key = response.text("unikey")
                if (!KEY_PATTERN.matches(key)) protocolError()
                val chainId = "v1_unknown-${random.nextInt(1_000_000)}_web_login_${System.currentTimeMillis()}"
                currentCoroutineContext().ensureActive()
                if (store.generation(provider) != initialGeneration) loginExpired("qr_create")
                synchronized(loginStateLock) { pendingLogin = PendingLogin(key, chainId, cookies, initialGeneration) }
                ProviderQrChallenge(
                    provider = provider,
                    id = key,
                    qrContent = WEB.newBuilder().encodedPath("/st/platform/scanlogin")
                        .addQueryParameter("codekey", key).addQueryParameter("chainId", chainId)
                        .addQueryParameter("hdw_device", "web").addQueryParameter("hdw_appid", "web")
                        .addQueryParameter("hitExp", "1").build().toString(),
                )
            }
        }
    }

    override suspend fun pollLogin(challengeId: String): ProviderLoginPoll = withContext(Dispatchers.IO) {
        loginOperation("qr_poll") {
            loginMutex.withLock {
                if (!KEY_PATTERN.matches(challengeId)) loginInvalid("qr_poll")
                val pending = synchronized(loginStateLock) { pendingLogin?.takeIf { it.key == challengeId } }
                    ?: return@withLock ProviderLoginPoll.Expired
                if (store.generation(provider) != pending.initialGeneration) {
                    synchronized(loginStateLock) { if (pendingLogin === pending) pendingLogin = null }
                    return@withLock ProviderLoginPoll.Expired
                }
                val response = request(
                    "/api/login/qrcode/client/login",
                    buildJsonObject {
                        put("key", challengeId); put("type", 1); put("noCheckToken", true)
                        // The official browser also permits an unavailable device token; never invent one.
                        put("ydDeviceToken", "")
                    },
                    pending.cookies, Mode.Weapi, pending.chainId,
                )
                if (synchronized(loginStateLock) { pendingLogin !== pending } ||
                    store.generation(provider) != pending.initialGeneration) return@withLock ProviderLoginPoll.Expired
                when (response.code()) {
                    800 -> {
                        synchronized(loginStateLock) { if (pendingLogin === pending) pendingLogin = null }
                        ProviderLoginPoll.Expired
                    }
                    801 -> ProviderLoginPoll.Waiting
                    802 -> ProviderLoginPoll.Scanned
                    803 -> loginOperation("qr_identity") identity@ {
                        requireAuthenticationCookie(pending.cookies)
                        val identity = validateIdentity(pending.cookies)
                        val context = currentCoroutineContext()
                        synchronized(loginStateLock) {
                            context.ensureActive()
                            if (pendingLogin !== pending || store.generation(provider) != pending.initialGeneration) {
                                return@identity ProviderLoginPoll.Expired
                            }
                            val summary = store.saveIfGeneration(loginSession(identity, pending.cookies), pending.initialGeneration)
                            pendingLogin = null
                            ProviderLoginPoll.Complete(summary)
                        }
                    }
                    else -> businessError(response.code())
                }
            }
        }
    }

    override suspend fun cancelLogin(challengeId: String) {
        // Do not wait for a polling HTTP call: cancel must invalidate its eventual save immediately.
        synchronized(loginStateLock) {
            if (pendingLogin?.key == challengeId) pendingLogin = null
        }
    }

    override suspend fun beginWebPhoneLogin(): ProviderWebPhoneChallenge = loginOperation("web_create") {
        loginMutex.withLock {
            val pending = PendingWebLogin(UUID.randomUUID().toString(), store.generation(provider))
            synchronized(loginStateLock) { pendingLogin = null; pendingWebLogin = pending }
            ProviderWebPhoneChallenge(
                provider = provider,
                id = pending.id,
                url = "https://y.music.163.com/m/login?redirect_url=https%3A%2F%2Fmusic.163.com%2F&needThirdlogin=false&showQQ=false",
                navigationHosts = WEB_LOGIN_NAVIGATION_HOSTS,
                resourceHosts = WEB_LOGIN_RESOURCE_HOSTS,
                cookieOrigins = WEB_COOKIE_ORIGINS,
            )
        }
    }

    override suspend fun completeWebPhoneLogin(
        challengeId: String,
        cookiesByOrigin: Map<String, String>,
    ): ProviderAccountSummary = withContext(Dispatchers.IO) {
        loginOperation("web_identity") {
            loginMutex.withLock {
                val pending = synchronized(loginStateLock) { pendingWebLogin?.takeIf { it.id == challengeId } }
                    ?: loginExpired("web_identity")
                if (store.generation(provider) != pending.initialGeneration) loginExpired("web_identity")
                if (cookiesByOrigin.keys != WEB_COOKIE_ORIGINS.toSet()) loginInvalid("web_identity")
                val cookies = CookieBundle()
                for (origin in listOf(WEB, EAPI)) {
                    val header = cookiesByOrigin.getValue(origin.toString())
                    if (header.length > MAX_COOKIE_BYTES || header.any { it == '\r' || it == '\n' }) loginInvalid("web_identity")
                    val names = HashSet<String>()
                    for (entry in header.split(';')) {
                        val pair = entry.trim()
                        if (pair.isEmpty()) continue
                        val separator = pair.indexOf('=')
                        if (separator <= 0) loginInvalid("web_identity")
                        val name = pair.substring(0, separator).trim()
                        if (name !in WEB_SESSION_COOKIE_NAMES) continue
                        if (!names.add(name)) loginInvalid("web_identity")
                        val cookie = Cookie.parse(origin, "$pair; Path=/; Secure; HttpOnly") ?: loginInvalid("web_identity")
                        // A Cookie header contains no domain metadata. Keep each origin host-only;
                        // never broaden an exported browser cookie to a provider-wide domain.
                        if (!cookie.hostOnly || cookie.domain != origin.host || cookie.path != "/") loginInvalid("web_identity")
                        cookies.merge(listOf(StoredCookie(origin, cookie)))
                    }
                }
                requireAuthenticationCookie(cookies)
                val identity = validateIdentity(cookies)
                val context = currentCoroutineContext()
                synchronized(loginStateLock) {
                    context.ensureActive()
                    if (pendingWebLogin !== pending || store.generation(provider) != pending.initialGeneration) {
                        loginExpired("web_identity")
                    }
                    store.saveIfGeneration(loginSession(identity, cookies), pending.initialGeneration).also { pendingWebLogin = null }
                }
            }
        }
    }

    override suspend fun cancelWebPhoneLogin(challengeId: String) {
        synchronized(loginStateLock) {
            if (pendingWebLogin?.id == challengeId) pendingWebLogin = null
        }
    }

    private fun loginSession(identity: Identity, cookies: CookieBundle): ProviderAccountSession {
        // Local random transport IDs are not hardware identifiers or anti-abuse attestations.
        cookies.seed("os", "android")
        cookies.seed("osver", Build.VERSION.RELEASE)
        cookies.seed("appver", ANDROID_APP_VERSION)
        cookies.seed("channel", "netease")
        cookies.seed("deviceId", UUID.randomUUID().toString().replace("-", ""))
        return ProviderAccountSession(
            provider = provider,
            accountId = identity.id,
            displayName = identity.name,
            credentials = mapOf(COOKIE_KEY to cookies.encode()),
            membership = MembershipState.Unknown,
        )
    }

    private suspend fun <T> loginOperation(step: String, block: suspend () -> T): T = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (error: ProviderLoginException) {
        // Preserve a more precise identity-stage failure when nesting login operations.
        throw if (error.step != "request") error else ProviderLoginException(
            provider, step, error.failure, error.httpStatus, error.businessCode,
        )
    } catch (_: Exception) {
        throw ProviderLoginException(provider, step, ProviderLoginFailure.Protocol)
    }

    private fun loginExpired(step: String): Nothing = throw ProviderLoginException(provider, step, ProviderLoginFailure.Expired)
    private fun loginInvalid(step: String): Nothing = throw ProviderLoginException(provider, step, ProviderLoginFailure.InvalidInput)

    override suspend fun refreshMembership(accountId: String): ProviderAccountSummary = withContext(Dispatchers.IO) {
        val account = authenticatedAccount(validId(accountId))
        val membership = membershipInfo(
            accountRequest(account, VIP_PATH, buildJsonObject { put("userId", account.session.accountId) }, Mode.Weapi),
            account.session.accountId,
        )
        currentCoroutineContext().ensureActive()
        store.updateMembership(account.session, membership.state, membership.expiresAtMs)
    }

    private fun membershipInfo(response: JsonObject, accountId: String): Membership {
        val data = response.objectField("data")
        data.optionalId("userId")?.let { if (it != accountId) protocolError() }
        // Primary response model (not a profile/song flag):
        // github.com/chaunsin/netease-cloud-music/blob/77f510b48f9f7956f83fcf7fe8bdb348ae6ab92b/api/weapi/vip.go
        fun expiry(name: String): Long? = when (val value = data[name]) {
            null, JsonNull -> null // No verified null-package absence contract: remain Unknown.
            is JsonObject -> value.nonnegativeLong("expireTime")
            else -> protocolError()
        }
        val associator = expiry("associator")
        val musicPackage = expiry("musicPackage")
        val latestExpiry = maxOf(associator ?: 0L, musicPackage ?: 0L)
        val now = System.currentTimeMillis()
        val state = when {
            latestExpiry > now -> MembershipState.Active
            associator == null || musicPackage == null -> MembershipState.Unknown
            // Its independent playback entitlement is unproven; do not claim known non-membership.
            expiry("redplus")?.let { it > now } == true -> MembershipState.Unknown
            else -> MembershipState.Inactive
        }
        return Membership(state, latestExpiry.takeIf { it > 0 })
    }

    override suspend fun recommendations(): ProviderRecommendations = withContext(Dispatchers.IO) {
        val account = authenticatedAccount()
        val songs = accountRequest(
            account, "/api/v3/discovery/recommend/songs", JsonObject(emptyMap()), Mode.Weapi,
        ).objectField("data").arrayField("dailySongs").map { it.objectValue().track(account.session.accountId) }
        // /recommend/resource has a top-level recommend[], not data.dailySongs.
        val playlists = accountRequest(
            account, "/api/v1/discovery/recommend/resource", JsonObject(emptyMap()), Mode.Weapi,
        ).arrayField("recommend").map { entry ->
            val item = entry.objectValue()
            PersonalizedPlaylist(
                provider = provider,
                id = validId(item.text("id")),
                title = item.requiredName("name"),
                artworkUrl = artwork(item.optionalText("picUrl")),
                trackCount = item.nonnegativeLong("trackCount"),
                creator = when (val creator = item["creator"]) {
                    null, JsonNull -> ""
                    is JsonObject -> creator.optionalText("nickname").orEmpty()
                    else -> protocolError()
                },
            )
        }
        ensureCurrent(account.session)
        ProviderRecommendations(songs, playlists)
    }

    override suspend fun playlistTracks(id: String, accountId: String): List<Track> = withContext(Dispatchers.IO) {
        val playlistId = validId(id)
        val account = authenticatedAccount(validId(accountId))
        val playlist = accountRequest(
            account,
            "/api/v6/playlist/detail",
            buildJsonObject { put("id", playlistId); put("n", 100000); put("s", 8) },
            Mode.Eapi,
        ).objectField("playlist")
        if (playlist.text("id") != playlistId) protocolError()
        val ids = playlist.arrayField("trackIds").map { validId(it.objectValue().text("id")) }
        if (ids.size > MAX_PLAYLIST_TRACKS || playlist.nonnegativeLong("trackCount") != ids.size.toLong()) {
            throw IOException("NetEase playlist is incomplete or exceeds the supported size")
        }
        val wanted = ids.toHashSet()
        val tracks = LinkedHashMap<String, Track>()
        playlist.arrayField("tracks").forEach { value ->
            val track = value.objectValue().track(account.session.accountId)
            if (track.id !in wanted) protocolError()
            if (tracks.put(track.id, track) != null) protocolError()
        }
        // tracks[] can be truncated even when trackIds[] is complete. Hydrate all missing IDs,
        // obey the documented <=1000 song-detail limit, then restore playlist order/occurrences.
        val missing = wanted.filterNot { it in tracks }
        for (batch in missing.chunked(1000)) {
            val response = accountRequest(
                account,
                "/api/v3/song/detail",
                buildJsonObject {
                    put("c", JsonArray(batch.map { songId -> buildJsonObject { put("id", songId.toLong()) } }).toString())
                },
                Mode.Weapi,
            )
            val requested = batch.toHashSet()
            for (value in response.arrayField("songs")) {
                val track = value.objectValue().track(account.session.accountId)
                if (track.id !in requested || tracks.put(track.id, track) != null) protocolError()
            }
            if (batch.any { it !in tracks }) throw IOException("NetEase playlist contains unavailable song details")
        }
        ensureCurrent(account.session)
        ids.map { tracks.getValue(it) }
    }

    override suspend fun resolveAudio(track: Track, quality: String, accountId: String): ProviderAudioAddress =
        withContext(Dispatchers.IO) {
            require(track.source == Source.Netease) { "Not a NetEase track" }
            if (track.providerAccountId != null && track.providerAccountId != accountId) {
                throw IOException("NetEase track belongs to another account")
            }
            val id = validId(track.id)
            require(quality in AUDIO_QUALITIES) { "Unsupported NetEase direct audio quality" }
            val account = authenticatedAccount(validId(accountId))
            requireActiveMembership(account.session)
            val data = xeapiRequest(
                account,
                "/api/song/enhance/player/url/v1",
                buildJsonObject {
                    put("ids", JsonArray(listOf(JsonPrimitive(id.toLong()))).toString())
                    put("level", quality)
                    put("encodeType", "flac")
                },
            ).arrayField("data")
            if (data.size != 1) protocolError()
            val audio = data.single().objectValue()
            if (audio.text("id") != id) protocolError()
            audio.successful()
            if (!audio.containsKey("freeTrialInfo")) protocolError()
            if (audio["freeTrialInfo"] != JsonNull) {
                throw IOException("NetEase returned a preview rather than full-track playback")
            }
            if (audio.nonnegativeLong("size") == 0L) throw IOException("NetEase song is not playable")
            // Album/single purchases are separate from subscription membership.
            if (audio.nonnegativeLong("fee") == 4L && audio.nonnegativeLong("payed") == 0L) {
                throw IOException("NetEase requires a separate purchase for this track")
            }
            val url = validatedCdnUrl(audio.optionalText("url") ?: throw IOException("NetEase song is not playable"))
            val actualQuality = audio.requiredName("level")
            if (actualQuality !in AUDIO_QUALITIES) throw IOException("NetEase returned an unsupported audio quality")
            when (audio.requiredName("type").lowercase(java.util.Locale.ROOT)) {
                "flac" -> if (actualQuality != "lossless" && actualQuality != "hires") protocolError()
                "mp3", "aac", "m4a" -> {
                    val expectedBitrate = when (actualQuality) {
                        "standard" -> 128000L
                        "higher" -> 192000L
                        "exhigh" -> 320000L
                        else -> protocolError()
                    }
                    if (audio.nonnegativeLong("br") != expectedBitrate) protocolError()
                }
                else -> throw IOException("NetEase returned an unsupported audio format")
            }
            val current = store.session(provider) ?: throw IOException("NetEase login is required")
            if (current.sessionId != account.session.sessionId) {
                throw IOException("NetEase account changed; discard this response")
            }
            requireActiveMembership(current)
            ProviderAudioAddress(url, actualQuality)
        }

    private fun requireActiveMembership(session: ProviderAccountSession) {
        if (session.membership != MembershipState.Active ||
            session.membershipExpiresAtMs?.let { it > System.currentTimeMillis() } != true) {
            throw IOException("NetEase direct playback requires independently verified active membership")
        }
    }

    private suspend fun authenticatedAccount(expectedId: String? = null): Account {
        val session = store.session(provider) ?: throw IOException("NetEase login is required")
        if (session.provider != provider || validId(session.accountId) != (expectedId ?: session.accountId)) {
            throw IOException("NetEase account does not match this request")
        }
        val encoded = session.credentials[COOKIE_KEY] ?: throw IOException("NetEase credentials are missing")
        val cookies = decodeCookies(encoded)
        requireAuthenticationCookie(cookies)
        val identity = validateIdentity(cookies)
        if (identity.id != session.accountId) throw IOException("NetEase session belongs to another account")
        ensureCurrent(session)
        return Account(session, cookies)
    }

    private suspend fun validateIdentity(cookies: CookieBundle): Identity {
        val response = request("/api/w/nuser/account/get", JsonObject(emptyMap()), cookies, Mode.Weapi).successful()
        val accountId = validId(response.objectField("account").text("id"))
        val profile = response.objectField("profile")
        if (validId(profile.text("userId")) != accountId) protocolError()
        // Neither profile.vipType nor per-song fee/freeTrial fields establish account membership.
        return Identity(accountId, profile.optionalText("nickname")?.takeIf { it.isNotBlank() } ?: accountId)
    }

    private fun ensureCurrent(session: ProviderAccountSession) {
        if (store.session(provider)?.sessionId != session.sessionId) {
            throw IOException("NetEase account changed; discard this response")
        }
    }

    private suspend fun accountRequest(account: Account, path: String, data: JsonObject, mode: Mode): JsonObject {
        ensureCurrent(account.session)
        val response = request(path, data, account.cookies, mode).successful()
        ensureCurrent(account.session)
        return response
    }

    private fun requireAuthenticationCookie(cookies: CookieBundle) {
        val webToken = cookies.value("MUSIC_U", WEB)
        val apiToken = cookies.value("MUSIC_U", EAPI)
        if (webToken.isNullOrBlank() || apiToken.isNullOrBlank() || webToken != apiToken) {
            throw ProviderLoginException(provider, "request", ProviderLoginFailure.Rejected)
        }
    }

    private fun JsonObject.track(accountId: String? = null): Track {
        val songId = validId(text("id"))
        val album = objectField("al")
        val artists = arrayField("ar").map { it.objectValue() }
        return Track(
            id = songId,
            source = Source.Netease,
            title = requiredName("name"),
            artist = artists.joinToString(" / ") { it.requiredName("name") },
            album = album.optionalText("name").orEmpty(),
            artworkTemplate = artwork(album.optionalText("picUrl")),
            durationMs = nonnegativeLong("dt"),
            providerAccountId = accountId,
            artistId = artists.firstOrNull()?.optionalId("id").orEmpty(),
            albumId = album.optionalId("id").orEmpty(),
        )
    }

    private fun artwork(value: String?): String? {
        if (value.isNullOrBlank()) return null
        // Provider metadata still includes http image links. Upgrade only approved CDN origins;
        // audio addresses, in contrast, must already be HTTPS and are never rewritten.
        val parsed = value.toHttpUrlOrNull() ?: protocolError()
        if (parsed.scheme != "http" && parsed.scheme != "https") protocolError()
        return validatedCdnUrl(parsed.newBuilder().scheme("https").build().toString())
    }

    private fun validatedCdnUrl(value: String): String {
        val url = value.toHttpUrlOrNull() ?: throw IOException("Invalid NetEase CDN address")
        val host = url.host
        val approved = host == "music.126.net" || host.endsWith(".music.126.net") ||
            host == "music.163.com" || host.endsWith(".music.163.com")
        if (url.scheme != "https" || !approved || url.port != 443 ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) {
            throw IOException("Invalid NetEase CDN origin")
        }
        return url.toString()
    }

    /** Pinned register_xeapikey.js and crypto.js: signed bootstrap, C/S/R and encrypted response. */
    private suspend fun xeapiRequest(account: Account, path: String, input: JsonObject): JsonObject = xeapiMutex.withLock {
        require(path == AUDIO_PATH) { "Unsupported NetEase XEAPI endpoint" }
        ensureCurrent(account.session)
        try {
            val generation = store.generation(provider)
            val cookies = account.cookies
            val deviceId = cookies.value("deviceId", WEB)?.takeIf { it.isNotBlank() }
                ?: throw IOException("NetEase session device identifier is missing")
            val state = xeapiState?.takeIf {
                it.sessionId == account.session.sessionId && it.generation == generation
            } ?: bootstrapXeapi(account, deviceId, generation).also { xeapiState = it }
            val url = XEAPI.newBuilder().encodedPath(path.replaceFirst("/api/", "/xeapi/")).build()
            val osver = Build.VERSION.RELEASE
            val appver = ANDROID_APP_VERSION
            val buildver = cookies.value("buildver", WEB) ?: (System.currentTimeMillis() / 1000).toString()
            val musicU = cookies.value("MUSIC_U", url)?.takeIf { it.isNotBlank() }
                ?: throw IOException("NetEase authenticated session cookie is missing or expired")
            val sDeviceId = cookies.value("sDeviceId", WEB) ?: deviceId
            val cookieHeader = cookies.header(url, mapOf(
                "os" to "android", "osver" to osver, "appver" to appver,
                "buildver" to buildver, "deviceId" to deviceId, "sDeviceId" to sDeviceId,
            ))
            val form = xeapiEnvelope(input, state)
            ensureCurrent(account.session)
            if (store.generation(provider) != generation) throw IOException("NetEase account changed; discard this response")
            val result = awaitResponse(
                Request.Builder().url(url)
                    .header("User-Agent", EAPI_USER_AGENT)
                    .header("X-Client-Enc-State", "ENCRYPTED")
                    .header("x-aeapi", "true")
                    .header("x-deviceid", deviceId)
                    .header("x-os", "android")
                    .header("x-osver", osver)
                    .header("x-appver", appver)
                    .header("x-sdeviceid", sDeviceId)
                    .header("x-buildver", buildver)
                    .header("x-music-u", musicU)
                    .header("Cookie", cookieHeader)
                    .header("Cache-Control", "no-store")
                    .post(form).build(),
                encrypted = true,
            )
            ensureCurrent(account.session)
            if (store.generation(provider) != generation) throw IOException("NetEase account changed; discard this response")
            currentCoroutineContext().ensureActive()
            cookies.merge(result.cookies)
            if (result.encryptionSessionId != null || result.encryptionSessionKey != null) {
                val id = result.encryptionSessionId?.takeIf { it.isNotBlank() && it.length <= 4096 } ?: protocolError()
                val key = result.encryptionSessionKey?.toByteArray(Charsets.UTF_8) ?: protocolError()
                if (key.size != 16 && key.size != 24 && key.size != 32) protocolError()
                state.encryptionSessionId = id
                state.encryptionSessionKey = key
            }
            result.body.successful()
        } catch (error: Exception) {
            // Cancellation/account rotation/protocol failures cannot retain a stale key exchange.
            xeapiState = null
            if (error is GeneralSecurityException || error is IllegalArgumentException) {
                throw IOException("NetEase encrypted response is invalid")
            }
            throw error
        }
    }

    private suspend fun bootstrapXeapi(account: Account, deviceId: String, generation: Long): XeapiState {
        val nonce = CharArray(16) { ('0'.code + random.nextInt(10)).toChar() }.concatToString()
        val timestamp = System.currentTimeMillis().toString()
        val form = FormBody.Builder()
            .add("appVersion", ANDROID_APP_VERSION.substringBeforeLast('.')).add("currentKeyVersion", "").add("deviceId", deviceId)
            .add("nonce", nonce).add("os", "android").add("requestType", "active")
            .add("signature", base64(hmac(XEAPI_SIGN_KEY.toByteArray(Charsets.UTF_8), "$timestamp$nonce".toByteArray(Charsets.UTF_8))))
            .add("t1", "").add("t2", "").add("timestamp", timestamp).add("uid", "").build()
        ensureCurrent(account.session)
        val response = awaitResponse(
            Request.Builder().url(BOOTSTRAP_URL).header("User-Agent", EAPI_USER_AGENT)
                .header("Cookie", "deviceId=${Uri.encode(deviceId)}")
                .header("Cache-Control", "no-store").post(form).build(),
        ).body.successful().objectField("data")
        ensureCurrent(account.session)
        val signedTimestamp = response.text("timestamp").takeIf { it.length in 1..32 } ?: protocolError()
        val expectedSignature = hmac(XEAPI_SIGN_KEY.toByteArray(Charsets.UTF_8), "$signedTimestamp$nonce".toByteArray(Charsets.UTF_8))
        val signature = decodeBase64(response.requiredName("signature"), 128)
        if (!MessageDigest.isEqual(expectedSignature, signature)) protocolError()
        val plain = aesEcb(Cipher.DECRYPT_MODE, XEAPI_STATIC_KEY, decodeBase64(response.requiredName("encryptedData"), 16384))
        val key = parseObject(plain)
        val publicKey = decodeBase64(key.requiredName("publicKey"), 128)
        if (publicKey.size != X25519.POINT_SIZE) protocolError()
        val sk = key.requiredName("sk").takeIf { it.length <= 4096 && '|' !in it } ?: protocolError()
        val version = key.text("version").takeIf { it.isNotBlank() && it.length <= 256 && '|' !in it } ?: protocolError()
        if (store.generation(provider) != generation) throw IOException("NetEase account changed; discard this response")
        return XeapiState(account.session.sessionId, generation, publicKey, sk, version)
    }

    private fun xeapiEnvelope(input: JsonObject, state: XeapiState): FormBody {
        val dynamicKey = state.encryptionSessionKey ?: ByteArray(16).also(random::nextBytes)
        val content = input.entries.joinToString("&") { (name, value) ->
            val text = (value as? JsonPrimitive)?.content ?: protocolError()
            "${formEncode(name)}=${formEncode(text)}"
        }
        val plaintext = buildJsonObject { put("content", content); put("queryString", "e_r=true") }
            .toString().toByteArray(Charsets.UTF_8)
        val inner = aesEcb(Cipher.ENCRYPT_MODE, XEAPI_STATIC_KEY, plaintext)
        val mask = ByteArray(16).also(random::nextBytes)
        val rotated = ByteArray(mask.size + inner.size)
        mask.copyInto(rotated)
        val shift = (mask[0].toInt() and 15) % inner.size
        for (index in inner.indices) {
            val source = (index + shift) % inner.size
            rotated[16 + index] = (inner[source].toInt() xor mask[source and 15].toInt()).toByte()
        }
        val c = aesEcb(Cipher.ENCRYPT_MODE, dynamicKey, rotated)
        val privateKey = ByteArray(X25519.SCALAR_SIZE)
        val publicKey = ByteArray(X25519.POINT_SIZE)
        val shared = ByteArray(X25519.POINT_SIZE)
        X25519.generatePrivateKey(random, privateKey)
        try {
            X25519.generatePublicKey(privateKey, 0, publicKey, 0)
            if (!X25519.calculateAgreement(privateKey, 0, state.publicKey, 0, shared, 0)) protocolError()
            val prk = hmac(ByteArray(32), shared)
            val aesKey = hmac(prk, publicKey + byteArrayOf(1)).copyOf(16)
            val iv = ByteArray(12).also(random::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
            val sealed = cipher.doFinal("${base64(dynamicKey)}|android|${state.sk}".toByteArray(Charsets.UTF_8))
            val s = publicKey + iv + sealed
            val sessionId = if (state.encryptionSessionKey != null) state.encryptionSessionId else ""
            val r = aesEcb(Cipher.ENCRYPT_MODE, XEAPI_STATIC_KEY, "${state.version}|$sessionId".toByteArray(Charsets.UTF_8))
            return FormBody.Builder()
                .add("C", Base64.encodeToString(c, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING))
                .add("S", base64(s)).add("R", base64(r)).build()
        } finally {
            privateKey.fill(0)
            shared.fill(0)
        }
    }

    private fun hmac(key: ByteArray, input: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(input)
    }

    private fun aesEcb(mode: Int, key: ByteArray, input: ByteArray): ByteArray = Cipher.getInstance("AES/ECB/PKCS5Padding").run {
        init(mode, SecretKeySpec(key, "AES"))
        doFinal(input)
    }

    private fun base64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun decodeBase64(text: String, maximumLength: Int): ByteArray {
        if (text.length > maximumLength) protocolError()
        return try { Base64.decode(text, Base64.DEFAULT) } catch (_: IllegalArgumentException) { protocolError() }
    }

    private fun formEncode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun parseObject(bytes: ByteArray): JsonObject = try {
        json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject ?: protocolError()
    } catch (_: SerializationException) {
        protocolError()
    }

    private fun responseObject(bytes: ByteArray, encrypted: Boolean): JsonObject {
        if (!encrypted) return parseObject(bytes)
        val decoded = try {
            aesEcb(Cipher.DECRYPT_MODE, EAPI_KEY.toByteArray(Charsets.UTF_8), bytes)
        } catch (_: GeneralSecurityException) {
            throw IOException("NetEase encrypted response is invalid")
        }
        if (decoded.size >= 2 && decoded[0] == 0x1f.toByte() && decoded[1] == 0x8b.toByte()) {
            val inflated = GZIPInputStream(ByteArrayInputStream(decoded)).source().buffer().use { source ->
                source.request(MAX_RESPONSE_BYTES + 1)
                if (source.buffer.size > MAX_RESPONSE_BYTES) throw IOException("NetEase response exceeds size limit")
                source.readByteArray()
            }
            return parseObject(inflated)
        }
        return parseObject(decoded)
    }

    private suspend fun request(
        path: String, input: JsonObject, cookies: CookieBundle, mode: Mode, loginChainId: String? = null,
    ): JsonObject {
        // All callers use constants; reject arbitrary paths even if a future caller is added.
        require(path in API_PATHS) { "Unsupported NetEase account endpoint" }
        val origin = if (mode == Mode.Weapi) WEB else EAPI
        val url = origin.newBuilder().encodedPath(path.replaceFirst("/api/", "/${mode.path}/")).build()
        val data = input.toMutableMap().apply { put("e_r", JsonPrimitive(false)) }
        val form = FormBody.Builder()
        var cookieHeader = cookies.header(url)
        if (mode == Mode.Weapi) {
            data["csrf_token"] = JsonPrimitive(cookies.value("__csrf", url).orEmpty())
            val secret = CharArray(16) { BASE62[random.nextInt(BASE62.length)] }.concatToString()
            val encrypted = aesCbc(JsonObject(data).toString(), WEAPI_KEY)
            form.add("params", aesCbc(encrypted, secret))
            val reversed = secret.reversed().toByteArray(Charsets.UTF_8)
            val rsa = BigInteger(1, reversed).modPow(RSA_KEY.publicExponent, RSA_KEY.modulus)
            form.add("encSecKey", rsa.toString(16).padStart(256, '0'))
        } else {
            val header = buildJsonObject {
                // Authenticate the same complete cookie set in the header and encrypted envelope.
                for ((name, value) in cookies.requestValues(url)) put(name, value)
                put("os", "android")
                put("osver", Build.VERSION.RELEASE)
                put("appver", ANDROID_APP_VERSION)
                put("versioncode", "9006035")
                put("requestId", "${System.currentTimeMillis()}_${random.nextInt(1000).toString().padStart(4, '0')}")
            }
            data["header"] = header
            cookieHeader = cookies.header(url, header.mapValues { (_, value) -> (value as JsonPrimitive).content })
            val text = JsonObject(data).toString()
            val digest = MessageDigest.getInstance("MD5").digest("nobody${path}use${text}md5forencrypt".toByteArray(Charsets.UTF_8)).hex()
            val plain = "$path-36cd479b6b5-$text-36cd479b6b5-$digest"
            val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(EAPI_KEY.toByteArray(Charsets.UTF_8), "AES"))
            form.add("params", cipher.doFinal(plain.toByteArray(Charsets.UTF_8)).hex(uppercase = true))
        }
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", if (mode == Mode.Weapi) WEB_USER_AGENT else EAPI_USER_AGENT)
            .header("Referer", WEB.toString())
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .apply { cookieHeader.takeIf { it.isNotEmpty() }?.let { header("Cookie", it) } }
            .apply {
                if (loginChainId != null) {
                    header("X-loginMethod", "QrCode")
                    header("x-login-chain-id", loginChainId)
                }
            }
            .post(form.build())
            .build()
        val result = awaitResponse(request)
        cookies.merge(result.cookies)
        return result.body
    }

    private suspend fun awaitResponse(request: Request, encrypted: Boolean = false): ApiResponse = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(
                    ProviderLoginException(provider, "request", ProviderLoginFailure.Network),
                )
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        if (!it.isSuccessful) {
                            val code = try {
                                val error = json.parseToJsonElement(it.peekBody(4096).string()) as? JsonObject
                                (error?.get("code") as? JsonPrimitive)?.intOrNull
                            } catch (_: Exception) { null }
                            throw ProviderLoginException(
                                provider, "request", ProviderLoginFailure.Http, httpStatus = it.code, businessCode = code,
                            )
                        }
                        val body = it.body ?: throw IOException("NetEase response is empty")
                        val source = body.source()
                        source.request(MAX_RESPONSE_BYTES + 1)
                        if (source.buffer.size > MAX_RESPONSE_BYTES) throw IOException("NetEase response exceeds size limit")
                        val bytes = source.readByteArray()
                        if (bytes.isEmpty()) throw IOException("NetEase response is empty")
                        val parsed = responseObject(bytes, encrypted)
                        val received = Cookie.parseAll(request.url, it.headers).map { cookie -> StoredCookie(request.url, cookie) }
                        ApiResponse(parsed, received, it.header("x-encr-ssid"), it.header("x-encr-sskey"))
                    }
                    if (continuation.isActive) continuation.resume(result)
                } catch (error: IOException) {
                    // No response bodies, cookies, QR keys or signed addresses in errors/logs.
                    if (continuation.isActive) continuation.resumeWithException(
                        if (error is ProviderLoginException) error else ProviderLoginException(provider, "request", ProviderLoginFailure.Protocol),
                    )
                }
            }
        })
    }


    private fun aesCbc(text: String, key: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key.toByteArray(Charsets.UTF_8), "AES"),
            IvParameterSpec("0102030405060708".toByteArray(Charsets.UTF_8)),
        )
        return Base64.encodeToString(cipher.doFinal(text.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    private fun decodeCookies(encoded: String): CookieBundle {
        if (encoded.length > MAX_COOKIE_BYTES) throw IOException("Invalid NetEase stored credentials")
        val entries = try {
            json.parseToJsonElement(encoded) as? JsonArray ?: protocolError()
        } catch (_: SerializationException) {
            throw IOException("Invalid NetEase stored credentials")
        }
        if (entries.size > MAX_COOKIES) throw IOException("Invalid NetEase stored credentials")
        return CookieBundle().apply {
            merge(entries.map { entry ->
                val item = entry.objectValue()
                val origin = item.text("origin").toHttpUrlOrNull() ?: protocolError()
                if (origin.scheme != "https" || origin.port != 443 || origin.host !in API_HOSTS ||
                    origin.username.isNotEmpty() || origin.password.isNotEmpty() || origin.fragment != null) protocolError()
                val cookie = item.restoreCookie(origin)
                StoredCookie(origin, cookie)
            })
        }
    }
    private fun JsonObject.restoreCookie(origin: HttpUrl): Cookie {
        val name = text("name")
        val value = text("value")
        val domain = text("domain")
        val path = text("path")
        val expiresAt = nonnegativeLong("expiresAt")
        val builder = Cookie.Builder().name(name).value(value).path(path)
        if (optionalText("hostOnly") == "true") builder.hostOnlyDomain(domain) else builder.domain(domain)
        if (optionalText("secure") == "true") builder.secure()
        if (optionalText("httpOnly") == "true") builder.httpOnly()
        if (optionalText("persistent") == "true") builder.expiresAt(expiresAt)
        return builder.build().takeIf { it.matches(origin) } ?: protocolError()
    }

    private class CookieBundle {
        private val values = LinkedHashMap<Triple<String, String, String>, StoredCookie>()

        fun seed(name: String, value: String) {
            merge(listOf(StoredCookie(WEB, Cookie.Builder().name(name).value(value).domain("music.163.com").path("/").secure().build())))
        }

        fun merge(incoming: List<StoredCookie>) {
            val now = System.currentTimeMillis()
            values.entries.removeAll { it.value.cookie.expiresAt <= now }
            for (entry in incoming) {
                val cookie = entry.cookie
                if (cookie.domain != "163.com" && cookie.domain != "music.163.com" && cookie.domain !in API_HOSTS) continue
                val key = Triple(cookie.domain, cookie.path, cookie.name)
                if (cookie.expiresAt <= now) values.remove(key) else values[key] = entry
            }
            if (values.size > MAX_COOKIES) throw IOException("NetEase session has too many cookies")
        }

        private fun applicable(url: HttpUrl): List<Cookie> = values.values.asSequence().map { it.cookie }
            .filter { it.expiresAt > System.currentTimeMillis() && it.matches(url) }
            .sortedByDescending { it.path.length }
            .toList()

        fun value(name: String, url: HttpUrl): String? = applicable(url).firstOrNull { it.name == name }?.value

        fun requestValues(url: HttpUrl): Map<String, String> = buildMap {
            for (cookie in applicable(url)) if (cookie.name !in this) put(cookie.name, cookie.value)
        }

        fun header(url: HttpUrl, overrides: Map<String, String> = emptyMap()): String = buildString {
            for ((name, value) in requestValues(url)) {
                if (name in overrides) continue
                if (isNotEmpty()) append("; ")
                append(name).append('=').append(value)
            }
            for ((name, value) in overrides) {
                if (isNotEmpty()) append("; ")
                append(name).append('=').append(value)
            }
        }

        fun encode(): String {
            val encoded = JsonArray(values.values.filter { it.cookie.expiresAt > System.currentTimeMillis() }.map {
                buildJsonObject {
                    put("origin", it.origin.toString())
                    put("name", it.cookie.name)
                    put("value", it.cookie.value)
                    put("domain", it.cookie.domain)
                    put("path", it.cookie.path)
                    put("expiresAt", it.cookie.expiresAt)
                    put("hostOnly", it.cookie.hostOnly.toString())
                    put("persistent", it.cookie.persistent.toString())
                    put("secure", it.cookie.secure.toString())
                    put("httpOnly", it.cookie.httpOnly.toString())
                }
            }).toString()
            if (encoded.length > MAX_COOKIE_BYTES) throw IOException("NetEase session credentials exceed size limit")
            return encoded
        }
    }

    private data class PendingLogin(val key: String, val chainId: String, val cookies: CookieBundle, val initialGeneration: Long)
    private data class PendingWebLogin(val id: String, val initialGeneration: Long)
    private data class Account(val session: ProviderAccountSession, val cookies: CookieBundle)
    private data class Identity(val id: String, val name: String)
    private data class Membership(val state: MembershipState, val expiresAtMs: Long?)
    private data class StoredCookie(val origin: HttpUrl, val cookie: Cookie)
    private class XeapiState(
        val sessionId: String,
        val generation: Long,
        val publicKey: ByteArray,
        val sk: String,
        val version: String,
        var encryptionSessionId: String = "",
        var encryptionSessionKey: ByteArray? = null,
    )
    private data class ApiResponse(
        val body: JsonObject,
        val cookies: List<StoredCookie>,
        val encryptionSessionId: String? = null,
        val encryptionSessionKey: String? = null,
    )
    private enum class Mode(val path: String) { Weapi("weapi"), Eapi("eapi") }

    private fun JsonObject.code(): Int = (this["code"] as? JsonPrimitive)?.intOrNull ?: protocolError()
    private fun JsonObject.successful(): JsonObject = apply { if (code() != 200) businessError(code()) }
    private fun JsonObject.objectField(name: String): JsonObject = this[name] as? JsonObject ?: protocolError()
    private fun JsonObject.arrayField(name: String): JsonArray = this[name] as? JsonArray ?: protocolError()
    private fun JsonElement.objectValue(): JsonObject = this as? JsonObject ?: protocolError()
    private fun JsonObject.text(name: String): String = (this[name] as? JsonPrimitive)?.takeIf { it != JsonNull }?.content ?: protocolError()
    private fun JsonObject.optionalText(name: String): String? = when (val value = this[name]) {
        null, JsonNull -> null
        is JsonPrimitive -> value.takeIf { it.isString }?.content ?: protocolError()
        else -> protocolError()
    }
    private fun JsonObject.requiredName(name: String): String = optionalText(name)?.takeIf { it.isNotBlank() } ?: protocolError()
    private fun JsonObject.nonnegativeLong(name: String): Long =
        (this[name] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 } ?: protocolError()
    private fun JsonObject.optionalId(name: String): String? = when (val value = this[name]) {
        null, JsonNull -> null
        is JsonPrimitive -> value.content.takeIf { it != "0" }?.let(::validId)
        else -> protocolError()
    }
    private fun validId(value: String): String = value.takeIf { ID_PATTERN.matches(it) && it.toLongOrNull() != null }
        ?: throw IllegalArgumentException("Invalid NetEase numeric identifier")
    private fun businessError(code: Int): Nothing = throw ProviderLoginException(
        provider, "request",
        if (code in VERIFICATION_CODES) ProviderLoginFailure.VerificationRequired else ProviderLoginFailure.Rejected,
        businessCode = code,
    )
    private fun protocolError(): Nothing = throw IOException("NetEase protocol response is invalid")
    private fun ByteArray.hex(uppercase: Boolean = false): String {
        val alphabet = if (uppercase) "0123456789ABCDEF" else "0123456789abcdef"
        val output = CharArray(size * 2)
        for (index in indices) {
            val value = this[index].toInt() and 0xff
            output[index * 2] = alphabet[value ushr 4]
            output[index * 2 + 1] = alphabet[value and 15]
        }
        return output.concatToString()
    }

    private companion object {
        val WEB = "https://music.163.com/".toHttpUrl()
        val EAPI = "https://interface3.music.163.com/".toHttpUrl()
        val LEGACY_EAPI = "https://interfacepc.music.163.com/".toHttpUrl()
        val XEAPI = "https://interface3.music.163.com/".toHttpUrl()
        val BOOTSTRAP_URL = "https://interface.music.163.com/api/bsr/sk/get".toHttpUrl()
        val API_HOSTS = setOf(WEB.host, EAPI.host, XEAPI.host, LEGACY_EAPI.host)
        val WEB_COOKIE_ORIGINS = listOf(WEB.toString(), EAPI.toString())
        val WEB_SESSION_COOKIE_NAMES = setOf("MUSIC_U", "__csrf", "NMTID", "MUSIC_A")
        val WEB_LOGIN_NAVIGATION_HOSTS = setOf(
            "y.music.163.com", "music.163.com", "st.music.163.com",
            "dl.reg.163.com", "dl2.reg.163.com", "dl-v6.reg.163.com", "hc.reg.163.com",
            "webzj.reg.163.com", "webzj2.reg.163.com", "passport-sym3.netease.com", "captcha.aq.163.com",
        )
        val WEB_LOGIN_RESOURCE_HOSTS = WEB_LOGIN_NAVIGATION_HOSTS + setOf(
            "s1.music.126.net", "s2.music.126.net", "s3.music.126.net", "s4.music.126.net", "s5.music.126.net", "s6.music.126.net",
            "p1.music.126.net", "p2.music.126.net", "p3.music.126.net", "p4.music.126.net", "p5.music.126.net", "p6.music.126.net",
            "d2.music.126.net", "interface.music.163.com", "interface3.music.163.com",
            "urswebzj.nosdn.127.net", "webzj.netstatic.net", "webzj-v6.netstatic.net",
            "cstaticdun.126.net", "cstaticdun1.126.net", "acstatic-dun.126.net",
            "c.dun.163.com", "c-v6.dun.163.com", "c.dun.163yun.com",
            "ac.dun.163.com", "ac.dun.163yun.com", "ac-v6.dun.163yun.com",
            "da.dun.163.com", "ye.dun.163yun.com", "pr.nss.netease.com",
        )
        val VERIFICATION_CODES = setOf(702, 703, 10004, 8810, 8820, 8821, 8830, 8860, 8870, 8880)
        val ID_PATTERN = Regex("[1-9][0-9]{0,18}")
        val KEY_PATTERN = Regex("[A-Za-z0-9_-]{8,256}")
        const val COOKIE_KEY = "cookieJar"
        const val VIP_PATH = "/api/music-vip-membership/front/vip/info"
        const val AUDIO_PATH = "/api/song/enhance/player/url/v1"
        val AUDIO_QUALITIES = setOf("standard", "higher", "exhigh", "lossless", "hires")
        const val MAX_COOKIES = 128
        const val MAX_COOKIE_BYTES = 128 * 1024
        const val MAX_RESPONSE_BYTES = 16L * 1024 * 1024
        const val MAX_PLAYLIST_TRACKS = 100000
        const val BASE62 = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        const val WEAPI_KEY = "0CoJUm6Qyw8W8jud"
        const val EAPI_KEY = "e82ckenh8dichen8"
        const val XEAPI_SIGN_KEY = "mUHCwVNWJbunMqAHf5MImuirT6plvs6VSFW62MGHstFQxhBGdEoIhLItH3djc4+FB/OKty3+lL2rGeoFBpVe5g=="
        val XEAPI_STATIC_KEY = byteArrayOf(
            0xab.toByte(), 0x1d, 0x5a, 0x43, 0x0f, 0x6b, 0xb0.toByte(), 0x4a,
            0x3f, 0x01, 0xe8.toByte(), 0x1d, 0xdd.toByte(), 0x72, 0xbd.toByte(), 0x91.toByte(),
            0x6d, 0x5c, 0xe5.toByte(), 0x91.toByte(), 0x24, 0x8a.toByte(), 0xc1.toByte(), 0x28,
            0x71, 0x48, 0x06, 0xd7.toByte(), 0xf8.toByte(), 0xfb.toByte(), 0x1b, 0x84.toByte(),
        )
        const val WEB_USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        const val ANDROID_APP_VERSION = "9.6.35.261123203144"
        val EAPI_USER_AGENT = "NeteaseMusic/$ANDROID_APP_VERSION(9006035);" +
            System.getProperty("http.agent").orEmpty().filter { it.code in 32..126 }
        val API_PATHS = setOf(
            "/api/login/qrcode/unikey", "/api/login/qrcode/client/login", "/api/w/nuser/account/get",
            "/api/v3/discovery/recommend/songs", "/api/v1/discovery/recommend/resource",
            "/api/v6/playlist/detail", "/api/v3/song/detail", VIP_PATH,
        )
        val RSA_KEY = KeyFactory.getInstance("RSA").generatePublic(
            X509EncodedKeySpec(Base64.decode(
                "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDgtQn2JZ34ZC28NWYpAUd98iZ37BUrX/aKzmFbt7clFSs6sXqHauqKWqdtLkF2KexO40H1YTX8z2lSgBBOAxLsvaklV8k4cBFK9snQXE9/DDaFt6Rr7iVZMldczhC0JNgTz+SHXT6CBHuX3e9SdB1Ua44oncaTWz7OBGLbCiK45wIDAQAB",
                Base64.DEFAULT,
            )),
        ) as RSAPublicKey
    }
}
