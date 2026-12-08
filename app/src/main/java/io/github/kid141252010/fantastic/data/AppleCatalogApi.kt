package io.github.kid141252010.fantastic.data

import android.util.AtomicFile
import android.util.Base64
import android.util.Log
import io.github.kid141252010.fantastic.BuildConfig
import io.github.kid141252010.fantastic.apple.runtime.AppleDeviceTransport
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeClient
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Native catalogue access. Every Apple route uses the signed-in account transport.
 * Contracts (upstream f1ecbdd0654ec1efc6d8248cfe14925fddcc88cd):
 * https://github.com/kid141252010/Fantastic/blob/f1ecbdd0654ec1efc6d8248cfe14925fddcc88cd/src/lib.rs
 * See also web/amp.mjs, web/views/{search-results,home,browse,categories,album,artist,playlist}.mjs
 * and src/handlers.rs::LyricsQuery in the pinned .work/fantastic-upstream checkout.
 *
 * Search defaults to the signed-in account storefront. An explicitly selected storefront overrides
 * that region without changing the session-bound transport or falling back to a server.
 * Pass a language returned by [catalogLanguage] to catalogue methods. A null language leaves Apple's
 * storefront default in effect. Attribute/editorial JSON is retained, including unfamiliar resource types.
 */
class AppleCatalogApi internal constructor(
    private val api: FantasticApi,
    private val prefs: Prefs,
    motionArtworkIndex: File,
    private val accountRuntime: AppleRuntimeClient,
) {
    internal var deviceAccountKey: () -> String? = { null }
    internal var deviceHttp: AppleDeviceHttp? = null
    private val accountClient = api.client.newBuilder().followRedirects(false).followSslRedirects(false).build()
    private val accountStorefrontMutex = Mutex()
    private data class AccountStorefrontKey(
        val accountId: String,
        val storefront: String,
        val runtimeEpoch: Long,
        val generation: Long,
        val revision: Long,
    )
    private var accountStorefrontCache: Pair<AccountStorefrontKey, String>? = null
    private val json = Json { ignoreUnknownKeys = true }
    private val motionArtworkFile = AtomicFile(motionArtworkIndex)
    private val motionArtworkMutex = Mutex()
    private var loadedMotionArtwork: LinkedHashMap<String, AppleMotionArtwork>? = null
    internal val motionDiagnostics = AppleMotionDiagnostics()
    private val lyricsClient: OkHttpClient = api.client.newBuilder()
        .readTimeout(api.client.callTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
        .build()

    internal fun originCacheKey(): String? = deviceAccountKey()?.takeIf(String::isNotBlank)?.let { "device:$it" }

    private data class RequestSource(val identity: String)

    private fun captureSource(expectedIdentity: String? = null): RequestSource {
        val identity = originCacheKey() ?: throw IOException(BackendText.appleDeviceRuntimeUnavailable)
        val source = RequestSource(identity)
        if (expectedIdentity != null && source.identity != expectedIdentity) throw IOException(BackendText.appleCacheSourceMismatch)
        ensureSource(source)
        return source
    }

    private fun ensureSource(source: RequestSource) {
        val current = originCacheKey() == source.identity
        if (!current) throw IOException(BackendText.appleCacheSourceMismatch)
    }

    enum class Entity(val route: String) {
        Song("songs"), Album("albums"), Artist("artists"), Playlist("playlists"),
        MusicVideo("music-videos"), UploadedVideo("uploaded-videos"), Station("stations"),
    }

    enum class Editorial(val route: String) {
        Grouping("groupings"), Room("rooms"), MultiRoom("multirooms"),
    }

    /** The full Apple response remains available for charts, metadata and unfamiliar resource types. */
    suspend fun request(
        path: String,
        params: Map<String, String> = emptyMap(),
        language: String? = null,
    ): AppleCatalogResponse {
        val source = captureSource()
        return request(requestUrl(path, params, language), source)
    }

    private suspend fun request(path: String, params: Map<String, String>, language: String?, source: RequestSource): AppleCatalogResponse =
        request(requestUrl(path, params, language), source)

    private suspend fun request(url: HttpUrl, source: RequestSource): AppleCatalogResponse {
        val body = requestJson(url, source)
        ensureSource(source)
        return json.decodeFromJsonElement<AppleCatalogResponse>(body).copy(
            raw = body,
            requestStorefront = REQUEST_COUNTRY.find(url.encodedPath)?.groupValues?.get(1).normalizedAppleCountry(),
        )
    }

    private fun requestUrl(path: String, params: Map<String, String>, language: String?): HttpUrl {
        val parsed = APPLE_CATALOG_BASE.resolve(path) ?: throw IllegalArgumentException(BackendText.appleCatalogPathInvalid)
        require(parsed.scheme == "https" && parsed.host == "api.music.apple.com" &&
            parsed.username.isEmpty() && parsed.password.isEmpty() && parsed.port == 443) {
            BackendText.appleCatalogPathInvalid
        }
        val route = parsed.encodedPath
        require(!path.contains('#') && !route.contains("..") && ROUTE.matches(route)) {
            BackendText.appleCatalogPathInvalid
        }
        val policy = queryPolicy(route)
        val builder = APPLE_CATALOG_BASE.newBuilder().encodedPath(route)
        // Opaque next URLs are untrusted: keep one legal value per key, never their credentials.
        parsed.queryParameterNames.forEach { key ->
            parsed.queryParameterValues(key).firstNotNullOfOrNull { value -> queryValue(key, value, policy) }
                ?.let { builder.setQueryParameter(key, it) }
        }
        params.forEach { (key, value) ->
            require(key in policy) { BackendText.appleCatalogPathInvalid }
            if (value.isNotEmpty()) {
                val allowed = queryValue(key, value, policy)
                require(allowed != null) { BackendText.appleCatalogPathInvalid }
                builder.setQueryParameter(key, allowed)
            }
        }
        language?.takeIf(String::isNotBlank)?.let {
            require(isValidAppleLyricsTag(it) && "l" in policy) { BackendText.appleCatalogPathInvalid }
            builder.setQueryParameter("l", it)
        }
        return builder.build()
    }

    /** Keys and comma-separated values are scoped to the actual endpoint, including next URLs. */
    private fun queryPolicy(route: String): Map<String, String> {
        if (route == "/v1/me/recommendations") return emptyMap()
        if (route == "/v1/storefronts") return PAGINATION_PARAMS - "with" - "l"
        val parts = route.split('/')
        if (parts[2] == "recommendations") return CATEGORY_PARAMS + ("l" to "")
        if (parts[2] == "editorial") {
            val defaults = when (parts[4]) {
                "groupings" -> GROUPING_PARAMS
                "rooms" -> ROOM_PARAMS
                "multirooms" -> MULTIROOM_PARAMS
                else -> throw IllegalArgumentException(BackendText.appleCatalogPathInvalid)
            }
            return when {
                parts.size == 5 && parts[4] == "groupings" -> defaults + mapOf("name" to "music,radio", "l" to "")
                parts.size == 6 -> defaults + mapOf("include[groupings]" to "curator", "l" to "")
                parts.size == 7 && parts[6] in setOf("contents", "children") ->
                    defaults + TRACK_PARAMS + PAGINATION_PARAMS + mapOf("include[songs]" to "artists", "relate[songs]" to "albums")
                else -> throw IllegalArgumentException(BackendText.appleCatalogPathInvalid)
            }
        }
        if (parts.size == 4) return CURATOR_PARAMS + mapOf("ids[curators]" to "", "ids[apple-curators]" to "", "l" to "")
        return when (parts[4]) {
            "search" -> when {
                parts.size == 5 -> SEARCH_PAGE_PARAMS + mapOf("term" to "", "types" to SEARCH_TYPES.joinToString(",") { it.route },
                    "groups" to "top", "offset" to "", "l" to "")
                parts.size == 6 && parts[5] == "suggestions" -> SUGGESTION_PARAMS + mapOf("term" to "", "l" to "")
                else -> throw IllegalArgumentException(BackendText.appleCatalogPathInvalid)
            }
            "charts" -> {
                require(parts.size == 5) { BackendText.appleCatalogPathInvalid }
                CHART_PARAMS + PAGINATION_PARAMS - "with" + mapOf("with" to CHART_PARAMS.getValue("with"), "genre" to "")
            }
            "genres" -> {
                require(parts.size == 5) { BackendText.appleCatalogPathInvalid }
                PAGINATION_PARAMS - "with"
            }
            else -> {
                val type = Entity.entries.firstOrNull { it.route == parts[4] }
                val defaults = when (type) {
                    Entity.Song -> SONG_PARAMS + ("extend[role-categories]" to "titleInTitleCase,title")
                    Entity.Album -> ALBUM_PARAMS + ("include" to "tracks,artists,record-labels")
                    null -> {
                        require(parts[4] in setOf("curators", "apple-curators")) { BackendText.appleCatalogPathInvalid }
                        CURATOR_PARAMS
                    }
                    else -> entityParams(type)
                }
                when {
                    parts.size == 7 && type == Entity.Song && parts[6] == "syllable-lyrics" -> mapOf("l" to "")
                    parts.size == 5 -> defaults + mapOf("ids" to "", "l" to "")
                    parts.size == 6 -> defaults + ("l" to "")
                    else -> {
                        val child = when {
                            parts.size == 8 && parts[6] == "view" -> {
                                require(parts[7] in defaults["views"].orEmpty().split(',')) { BackendText.appleCatalogPathInvalid }
                                parts[7]
                            }
                            parts.size == 7 -> {
                                val relationships = when (type) {
                                    Entity.Artist -> "albums,playlists,music-videos,songs"
                                    else -> defaults["include"].orEmpty()
                                }
                                require(parts[6] in relationships.split(',')) { BackendText.appleCatalogPathInvalid }
                                parts[6]
                            }
                            else -> throw IllegalArgumentException(BackendText.appleCatalogPathInvalid)
                        }
                        val childParams = when (child) {
                            "tracks", "songs", "top-songs" -> TRACK_PARAMS + mapOf(
                                "extend" to "extendedAssetUrls", "include[songs]" to "artists", "relate[songs]" to "albums")
                            "albums", "full-albums", "latest-release", "singles", "appears-on-albums", "featured-albums",
                            "compilation-albums", "featured-on-albums", "live-albums", "featured-release", "other-versions",
                            "more-by-artist", "you-might-also-like" -> mapOf("include" to "artists", "fields[artists]" to "name,url,artwork")
                            else -> emptyMap()
                        }
                        childParams + PAGINATION_PARAMS
                    }
                }
            }
        }
    }

    private fun queryValue(key: String, value: String?, policy: Map<String, String>): String? {
        val allowed = policy[key] ?: return null
        if (value.isNullOrBlank()) return null
        return when {
            key == "limit" || key.startsWith("limit[") -> value.toIntOrNull()?.takeIf { it > 0 }
                ?.coerceAtMost(SEARCH_LIMIT)?.toString()
            key == "offset" -> value.toLongOrNull()?.takeIf { it >= 0 }?.toString()
            key == "l" -> value.takeIf(::isValidAppleLyricsTag)
            key == "genre" -> value.takeIf { it.all { char -> char in '0'..'9' } }
            key == "ids" || key.startsWith("ids[") -> value.takeIf { ids -> ids.split(',').all { id ->
                id.isNotEmpty() && !id.contains("..") && id.all { it.isLetterOrDigit() && it.code < 128 || it in "-_." }
            } }
            key == "term" -> value
            else -> {
                val values = value.split(',')
                val whitelist = allowed.split(',')
                if (values.all { it in whitelist }) value
                else values.filter { it in whitelist }.joinToString(",").takeIf(String::isNotEmpty)
            }
        }
    }




    suspend fun search(
        term: String,
        types: List<Entity> = SEARCH_TYPES,
        limit: Int = SEARCH_LIMIT,
        storefront: String,
        language: String? = null,
    ): AppleSearchResult {
        require(term.isNotBlank()) { BackendText.catalogSearchTermEmpty }
        require(types.isNotEmpty() && limit in 1..SEARCH_LIMIT)
        return withSearchAccount(route = 2, storefrontOverride = storefront) { transport, country ->
            val url = searchUrl("${catalog(country)}/search", SEARCH_PAGE_PARAMS + mapOf(
                "term" to term, "types" to types.joinToString(",") { it.route }, "limit" to limit.toString(),
            ), language, country)
            searchResult(requestSearch(url, transport))
        }
    }

    /** Search next URLs omit essential parameters; upstream search-results.mjs restores these too. */
    suspend fun searchPage(next: String, storefront: String, language: String? = null): AppleSearchResult =
        withSearchAccount(route = 2, storefrontOverride = storefront) { transport, country ->
            searchResult(requestSearch(searchUrl(next, SEARCH_PAGE_PARAMS, language, country), transport))
        }

    suspend fun searchTop(
        term: String,
        offset: Int = 0,
        limit: Int = SEARCH_LIMIT,
        storefront: String,
        next: String? = null,
        language: String? = null,
    ): AppleSearchResult {
        require(term.isNotBlank()) { BackendText.catalogSearchTermEmpty }
        require(offset >= 0 && limit in 1..SEARCH_LIMIT)
        val params = SEARCH_PAGE_PARAMS.toMutableMap().apply {
            put("term", term)
            put("types", SEARCH_TYPES.joinToString(",") { it.route })
            put("groups", "top")
            put("limit", limit.toString())
            if (next == null) put("offset", offset.toString())
        }
        return withSearchAccount(route = 1, storefrontOverride = storefront) { transport, country ->
            val url = searchUrl(next ?: "${catalog(country)}/search", params, language, country)
            searchResult(requestSearch(url, transport))
        }
    }

    suspend fun suggestions(
        term: String,
        storefront: String,
        language: String? = null,
    ): List<AppleSearchSuggestion> {
        require(term.isNotBlank()) { BackendText.catalogSearchTermEmpty }
        return withSearchAccount(route = 3, storefrontOverride = storefront) { transport, country ->
            val url = searchUrl("${catalog(country)}/search/suggestions", SUGGESTION_PARAMS + ("term" to term), language, country)
            val response = requestSearch(url, transport)
            (response.results["suggestions"] as? JsonArray).orEmpty().map {
                json.decodeFromJsonElement<AppleSearchSuggestion>(it)
            }
        }
    }

    /** Songs include album, artist, credit and video relationships; collections include tracks/views. */
    suspend fun entity(
        type: Entity,
        id: String,
        storefront: String = prefs.storefront,
        language: String? = null,
        params: Map<String, String> = emptyMap(),
    ): AppleCatalogResource = entity(type, id, storefront, captureSource(), language, params)

    private suspend fun entity(
        type: Entity,
        id: String,
        storefront: String,
        source: RequestSource,
        language: String? = null,
        params: Map<String, String> = emptyMap(),
    ): AppleCatalogResource {
        val path = "${catalog(storefront)}/${type.route}/${segment(id)}"
        val defaults = entityParams(type)
        val query = if (params.isEmpty()) defaults else defaults + params
        val response = request(path, query, language, source)
        return response.data.firstOrNull { it.id == id }
            ?: throw IOException(BackendText.appleCatalogResourceNotFound)
    }

    internal suspend fun songCredits(id: String, storefront: String): List<SongCreditSection> {
        val source = captureSource()
        val path = "${catalog(storefront)}/${Entity.Song.route}/${segment(id)}"
        val response = try {
            request(path, mapOf("include" to "credits", "extend[role-categories]" to "titleInTitleCase,title"), null, source)
        } catch (error: AppleCatalogHttpException) {
            if (error.statusCode != 400) throw error
            request(path, emptyMap(), null, source)
        }
        val song = response.data.firstOrNull { it.id == id && it.type == Entity.Song.route }
            ?: throw IOException(BackendText.appleCatalogResourceNotFound)
        val sections = song.relationships["credits"]?.data.orEmpty().mapNotNull { category ->
            if (category.type != "role-categories") return@mapNotNull null
            val artists = category.relationships["credit-artists"]?.data ?: return@mapNotNull null
            val entries = buildSet {
                for (artist in artists) {
                    if (artist.type != "credit-artists") continue
                    val name = artist.attributes.nonBlankString("name")?.trim() ?: continue
                    val roles = (artist.attributes["roleNames"] as? JsonArray)?.mapNotNullTo(LinkedHashSet()) { value ->
                        (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
                    }?.toList().orEmpty()
                    add(SongCredit(name, roles))
                }
            }
            if (entries.isEmpty()) return@mapNotNull null
            val title = category.attributes.nonBlankString("titleInTitleCase")
                ?: category.attributes.nonBlankString("title")
            SongCreditSection(title?.trim(), entries.toList())
        }
        if (sections.isNotEmpty()) return sections
        val composer = song.attributes.nonBlankString("composerName") ?: return emptyList()
        return listOf(SongCreditSection(null, listOf(SongCredit(composer, listOf("作曲")))))
    }

    /** Batch lookup; API limits remain type-specific and are not silently truncated. */
    suspend fun entities(
        type: Entity,
        ids: List<String>,
        storefront: String = prefs.storefront,
        language: String? = null,
        params: Map<String, String> = emptyMap(),
    ): AppleCatalogResponse {
        require(ids.isNotEmpty())
        ids.forEach { segment(it) }
        return request("${catalog(storefront)}/${type.route}", entityParams(type) + params + ("ids" to ids.joinToString(",")), language)
    }

    /** Follow an opaque next URL only through the same endpoint-specific query policy. */
    suspend fun page(
        next: String,
        language: String? = null,
        params: Map<String, String> = emptyMap(),
    ): AppleCatalogResponse = request(next, params, language)
    /** Track pagination for either album or playlist relationships. Does not fetch all pages eagerly. */
    suspend fun trackPage(next: String, language: String? = null): AppleCatalogResponse =
        page(next, language, TRACK_PARAMS + ("extend" to "extendedAssetUrls"))

    suspend fun browse(storefront: String = prefs.storefront, language: String? = null): AppleCatalogResponse =
        grouping("music", storefront, language)

    /** Public editorial radio catalogue. Personal station authentication/playback belongs to the player. */
    suspend fun radio(storefront: String = prefs.storefront, language: String? = null): AppleCatalogResponse =
        grouping("radio", storefront, language)

    private suspend fun grouping(name: String, storefront: String, language: String?): AppleCatalogResponse =
        request("/v1/editorial/${country(storefront)}/groupings", GROUPING_PARAMS + ("name" to name), language)

    suspend fun editorial(
        type: Editorial,
        id: String,
        storefront: String = prefs.storefront,
        language: String? = null,
    ): AppleCatalogResponse {
        val params = when (type) {
            Editorial.Grouping -> GROUPING_PARAMS + ("include[groupings]" to "curator")
            Editorial.Room -> ROOM_PARAMS
            Editorial.MultiRoom -> MULTIROOM_PARAMS
        }
        return request("/v1/editorial/${country(storefront)}/${type.route}/${segment(id)}", params, language)
    }

    suspend fun curator(
        id: String,
        storefront: String = prefs.storefront,
        language: String? = null,
    ): AppleCatalogResponse = request(catalog(storefront), CURATOR_PARAMS + mapOf(
        "ids[curators]" to segment(id), "ids[apple-curators]" to id,
    ), language)

    /** Includes cityCharts and dailyGlobalTopCharts in results, without flattening away chart metadata. */
    suspend fun charts(
        genre: String = "34",
        limit: Int = SEARCH_LIMIT,
        storefront: String = prefs.storefront,
        language: String? = null,
    ): AppleCatalogResponse {
        require(limit in 1..SEARCH_LIMIT)
        return request("${catalog(storefront)}/charts", CHART_PARAMS + mapOf("genre" to genre, "limit" to limit.toString()), language)
    }

    suspend fun genres(storefront: String = prefs.storefront, language: String? = null): AppleCatalogResponse =
        request("${catalog(storefront)}/genres", language = language)

    /** Search landing shelves exclude resource types requiring another catalogue permission. */
    suspend fun categories(storefront: String = prefs.storefront, language: String? = null): AppleCatalogResponse =
        request("/v1/recommendations/${country(storefront)}", CATEGORY_PARAMS, language)
    /**
     * Personal recommendations for the signed-in Apple Music account.
     *
     * `/v1/me/recommendations` has no storefront path because the account token scopes it; the
     * returned catalogue hrefs identify the account's real region, with [accountStorefront] only
     * as a normalized fallback. [Prefs.storefront] is never substituted and no country is
     * hardcoded. This path never reads the configured Fantastic server.
     */
    suspend fun homeRecommendations(accountStorefront: String? = null): List<CatalogHit> {
        val source = try {
            captureSource()
        } catch (error: IOException) {
            throw AppleHomeRecommendationException(AppleHomeRecommendationFailure.Protocol, cause = error)
        }
        val http = deviceHttp
            ?: throw AppleHomeRecommendationException(AppleHomeRecommendationFailure.MissingToken)
        try {
            http.requireAccountToken()
        } catch (error: AppleAccountTokenMissingException) {
            throw AppleHomeRecommendationException(AppleHomeRecommendationFailure.MissingToken, cause = error)
        }
        val response = try {
            request("/v1/me/recommendations", emptyMap(), null, source)
        } catch (error: AppleCatalogHttpException) {
            throw if (error.statusCode == 401 || error.statusCode == 403) {
                AppleHomeRecommendationException(AppleHomeRecommendationFailure.MissingToken, error.statusCode, error)
            } else {
                AppleHomeRecommendationException(AppleHomeRecommendationFailure.Http, error.statusCode, error)
            }
        } catch (error: AppleAccountTokenMissingException) {
            throw AppleHomeRecommendationException(AppleHomeRecommendationFailure.MissingToken, cause = error)
        }
        return response.toAppleHomeRecommendations(accountStorefront)
    }

    /** All account-authorized storefront pages, following Apple's next URLs. */
    suspend fun storefronts(): List<AppleStorefront> {
        val source = captureSource()
        val result = linkedMapOf<String, AppleStorefront>()
        val seen = hashSetOf<String>()
        var next: String? = "/v1/storefronts"
        while (next != null) {
            val path = next
            if (!seen.add(path)) throw IOException(BackendText.appleStorefrontPageRepeated)
            val response = request(path, emptyMap(), null, source)
            for (resource in response.data) {
                val tags = resource.attributes.strings("supportedLanguageTags")
                if (tags.isEmpty()) continue
                val id = resource.id.lowercase(Locale.ROOT)
                result[id] = AppleStorefront(id, resource.name, tags,
                    resource.attributes.text("defaultLanguageTag") ?: tags.first())
            }
            next = response.next?.takeIf { it.isNotBlank() }
        }
        ensureSource(source)
        if (result.isEmpty()) throw IOException(BackendText.appleStorefrontsEmpty)
        return result.values.toList()
    }

    /** Unsupported selections resolve to the storefront default, not an unrelated device locale. */
    suspend fun catalogLanguage(preferred: String? = null, storefront: String = prefs.storefront): String? {
        val cc = country(storefront)
        val info = storefronts().firstOrNull { it.id == cc } ?: return null
        return preferred?.takeIf { it in info.supportedLanguageTags } ?: info.defaultLanguageTag
    }


    private suspend fun fetchApple(url: HttpUrl, source: RequestSource): HttpBody {
        ensureSource(source)
        val expectedAccount = source.identity.removePrefix("device:")
        val reply = (deviceHttp ?: throw IOException(BackendText.appleDeviceRuntimeUnavailable))
            .request(url, expectedAccount = expectedAccount)
        ensureSource(source)
        return HttpBody(reply.code, reply.body, reply.retryAfter)
    }

    /** Official TTML participates alongside other backup sources; only the language query is sent. */
    suspend fun songTtml(
        id: String,
        options: AppleLyricsOptions,
        storefront: String = prefs.storefront,
        expectedIdentity: String? = null,
    ): String? {
        require(id.isNotEmpty() && id.all { it in '0'..'9' }) { BackendText.appleSongIdInvalid }
        require(isValidAppleLyricsTag(options.language) && isValidAppleLyricsTag(options.script)) {
            BackendText.appleLyricsTagsInvalid
        }
        val source = captureSource(expectedIdentity)
        val url = requestUrl("${catalog(storefront)}/songs/${segment(id)}/syllable-lyrics", emptyMap(), options.language)
        val response = fetchApple(url, source)
        ensureSource(source)
        if (response.code == 404 || response.code == 204) return null
        if (response.code !in 200..299) throw httpFailure(response)
        val body = json.parseToJsonElement(response.body) as? JsonObject
            ?: throw IOException(BackendText.catalogNotObject)
        return (body["data"] as? JsonArray)?.firstNotNullOfOrNull { item ->
            ((item as? JsonObject)?.get("attributes") as? JsonObject)?.nonBlankString("ttml")
        }
    }


    suspend fun playerMotionArtwork(track: Track): AppleMotionArtwork? {
        if (track.source != Source.Apple) return null
        val source = captureSource()
        val storefront = track.country.normalizedAppleCountry() ?: prefs.storefront
        val knownAlbumId = track.albumId.takeIf(String::isMotionCatalogId)
        motionDiagnostics.record("lookup start album_known=${knownAlbumId != null}")
        val songKey = if (knownAlbumId == null) {
            if (!track.id.isMotionCatalogId()) {
                motionDiagnostics.record("lookup unavailable reason=invalid_song_id")
                return null
            }
            val key = motionArtworkKey(source.identity, storefront, "song", track.id)
            readMotionArtwork(key)?.let { cached ->
                ensureSource(source)
                motionDiagnostics.record("lookup result=cache scope=song tall=${cached.tall != null} square=${cached.square != null}")
                return cached
            }
            key
        } else null
        val albumId = knownAlbumId ?: run {
            val song = entity(Entity.Song, track.id, storefront, source)
            ensureSource(source)
            song.relationships["albums"]?.data?.firstOrNull { it.id.isMotionCatalogId() }?.id
        } ?: run {
            motionDiagnostics.record("lookup unavailable reason=album_id_missing")
            return null
        }
        val albumKey = motionArtworkKey(source.identity, storefront, "album", albumId)
        val cachedAlbum = readMotionArtwork(albumKey)
        ensureSource(source)
        if (cachedAlbum != null && songKey == null) {
            motionDiagnostics.record("lookup result=cache scope=album tall=${cachedAlbum.tall != null} square=${cachedAlbum.square != null}")
            return cachedAlbum
        }

        val artwork = cachedAlbum ?: run {
            val album = entity(Entity.Album, albumId, storefront, source)
            ensureSource(source)
            val editorial = album.attributes["editorialVideo"] as? JsonObject ?: run {
                motionDiagnostics.record("lookup empty reason=editorial_video_missing")
                return null
            }
            val tall = editorial.motionVariant(MOTION_TALL_KEYS, previewHeight = 1440)
            val square = editorial.motionVariant(MOTION_SQUARE_KEYS, previewHeight = 1080)
            if (tall == null && square == null) {
                motionDiagnostics.record("lookup empty reason=no_trusted_variant")
                return null
            }
            AppleMotionArtwork(tall, square)
        }
        motionDiagnostics.record("lookup result=available source=${if (cachedAlbum == null) "api" else "cache"} tall=${artwork.tall != null} square=${artwork.square != null}")
        saveMotionArtwork(source, albumKey, songKey, artwork)
        ensureSource(source)
        return artwork
    }

    private suspend fun readMotionArtwork(key: String): AppleMotionArtwork? = withContext(Dispatchers.IO) {
        motionArtworkMutex.withLock { motionArtworkEntries()[key] }
    }

    private suspend fun saveMotionArtwork(
        source: RequestSource,
        albumKey: String,
        songKey: String?,
        artwork: AppleMotionArtwork,
    ) = withContext(Dispatchers.IO) {
        motionArtworkMutex.withLock {
            ensureActive()
            ensureSource(source)
            val entries = motionArtworkEntries()
            entries.putRecentMotionArtwork(albumKey, artwork)
            if (songKey != null) entries.putRecentMotionArtwork(songKey, artwork)
            try {
                val stream = motionArtworkFile.startWrite()
                try {
                    val snapshot = entries.map { (key, value) -> CachedMotionArtwork(key, value) }
                    stream.write(json.encodeToString(snapshot).toByteArray(Charsets.UTF_8))
                    motionArtworkFile.finishWrite(stream)
                } catch (error: Exception) {
                    motionArtworkFile.failWrite(stream)
                    throw error
                }
            } catch (error: Exception) {
                Log.w("FantasticMotion", "Could not save artwork index", error)
            }
        }
    }

    // Both callers hold the index mutex on IO.
    private fun motionArtworkEntries(): LinkedHashMap<String, AppleMotionArtwork> {
        loadedMotionArtwork?.let { return it }
        val entries = LinkedHashMap<String, AppleMotionArtwork>()
        try {
            val snapshot = motionArtworkFile.openRead().use {
                json.decodeFromString<List<CachedMotionArtwork>>(it.reader(Charsets.UTF_8).readText())
            }
            for (entry in snapshot) {
                val tall = entry.artwork.tall?.validatedCachedVariant()
                val square = entry.artwork.square?.validatedCachedVariant()
                if (tall != null || square != null) {
                    entries.putRecentMotionArtwork(entry.key, AppleMotionArtwork(tall, square))
                }
            }
        } catch (error: FileNotFoundException) {
            if (motionArtworkFile.baseFile.exists()) Log.w("FantasticMotion", "Could not open artwork index", error)
        } catch (error: Exception) {
            Log.w("FantasticMotion", "Could not read artwork index (${error.javaClass.simpleName})")
        }
        loadedMotionArtwork = entries
        return entries
    }

    /** Community TTML uses public AMLL without forwarding account credentials. */
    internal suspend fun communitySongTtml(
        id: String,
        endpoint: CommunityLyricsEndpoint,
        expectedIdentity: String? = endpoint.identity,
    ): String? {
        require(id.isNotEmpty() && id.all { it in '0'..'9' }) { BackendText.appleSongIdInvalid }
        val source = captureSource(expectedIdentity = expectedIdentity)
        if (source.identity != endpoint.identity) throw IOException(BackendText.appleCacheSourceMismatch)
        val url = endpoint.url.newBuilder().addQueryParameter("appleMusicId", id).build()
        val response = fetch(url, lyricsClient)
        ensureSource(source)
        if (response.code == 404 || response.code == 204) return null
        if (response.code !in 200..299) throw IOException(BackendText.communityHttpFailed(endpoint.source, response.code))
        val body = try {
            json.parseToJsonElement(response.body) as? JsonObject
        } catch (error: SerializationException) {
            throw IOException(BackendText.communityLyricsJsonInvalid(endpoint.source), error)
        } ?: throw IOException(BackendText.communityLyricsNotObject(endpoint.source))
        ensureSource(source)
        return (body["data"] as? JsonObject)?.text("lyrics")?.takeIf { it.isNotBlank() }
    }

    internal fun communityLyricsEndpoint(expectedIdentity: String? = null): CommunityLyricsEndpoint {
        val source = captureSource(expectedIdentity = expectedIdentity)
        return CommunityLyricsEndpoint("AMLL", AMLL_LYRICS_ENDPOINT, source.identity)
    }

    private fun searchResult(response: AppleCatalogResponse): AppleSearchResult {
        val order = ((response.meta["results"] as? JsonObject)?.get("order") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        val keys = (order + response.results.keys).distinct()
        val groups = keys.mapNotNull { key ->
            val value = response.results[key] as? JsonObject ?: return@mapNotNull null
            if (value["data"] !is JsonArray) return@mapNotNull null
            AppleSearchGroup(key, json.decodeFromJsonElement<AppleCatalogPage>(value))
        }
        return AppleSearchResult(groups, response)
    }

    /** Only the selected storefront's search routes are allowed, including opaque next URLs. */
    private fun searchUrl(path: String, params: Map<String, String>, language: String?, storefront: String): HttpUrl {
        val parsed = APPLE_CATALOG_BASE.resolve(path)
            ?: throw IllegalArgumentException(BackendText.appleCatalogPathInvalid)
        require(parsed.scheme == "https" && parsed.host == APPLE_CATALOG_BASE.host &&
            parsed.username.isEmpty() && parsed.password.isEmpty() && parsed.port == 443) {
            BackendText.appleCatalogPathInvalid
        }
        val route = parsed.encodedPath
        val searchPath = "${catalog(storefront)}/search"
        require(!path.contains('#') && !route.contains("..") &&
            (route == searchPath || route == "$searchPath/suggestions")) {
            BackendText.appleCatalogPathInvalid
        }
        return requestUrl(path, params, language)
    }

    private suspend fun requestSearch(url: HttpUrl, transport: AppleDeviceTransport): AppleCatalogResponse {
        val body = requestSearchJson(url, transport)
        accountRuntime.requireCurrent(transport)
        return json.decodeFromJsonElement<AppleCatalogResponse>(body).copy(
            raw = body,
            requestStorefront = REQUEST_COUNTRY.find(url.encodedPath)?.groupValues?.get(1).normalizedAppleCountry(),
        )
    }

    private suspend fun requestSearchJson(
        url: HttpUrl,
        transport: AppleDeviceTransport,
        musicUserToken: String? = null,
    ): JsonObject {
        val route = appleCatalogRoute(url)
        val session = accountRuntime.catalogDiagnosticSession()
        val limit = url.queryParameter("limit")?.toIntOrNull() ?: 0
        if (appleTransportToken(transport.developerToken) == null) {
            PlaybackDebugDiagnostics.appleCatalog(route, step = PlaybackDebugDiagnostics.APPLE_STEP_TOKEN_NOT_SENT,
                limit = limit, session = session)
            throw AppleCatalogTokenMissingException()
        }
        var attempt = 0
        while (true) {
            accountRuntime.requireCurrent(transport)
            PlaybackDebugDiagnostics.appleCatalog(route, step = 4, limit = limit, session = session)
            val response = try {
                fetch(url, accountClient, transport.developerToken, musicUserToken)
            } catch (error: AppleCatalogTokenMissingException) {
                throw error
            } catch (error: IOException) {
                PlaybackDebugDiagnostics.appleCatalog(route, step = 8, limit = limit, session = session)
                accountRuntime.requireCurrent(transport)
                if (attempt >= 3) throw error
                delay(500L shl attempt++)
                continue
            }
            accountRuntime.requireCurrent(transport)
            if (BuildConfig.DEBUG) {
                PlaybackDebugDiagnostics.appleCatalog(route,
                    step = if (response.code in 200..299) 5 else PlaybackDebugDiagnostics.APPLE_STEP_REQUEST_REJECTED,
                    httpStatus = response.code,
                    appleCode = if (response.code in 200..299) 0 else appleCatalogErrorCode(response.body),
                    limit = limit, session = session)
            }
            if (url.encodedPath.startsWith("/v1/me/") && (response.code == 401 || response.code == 403))
                accountRuntime.rejectAccountToken(transport, response.code)
            if (response.code in RETRY_STATUS && attempt < 3) {
                val retryAfter = response.retryAfter?.toLongOrNull()?.coerceIn(0, 32)?.times(1000L) ?: 0L
                delay(maxOf(500L shl attempt++, retryAfter))
                continue
            }
            if (response.code !in 200..299) throw httpFailure(response)
            try {
                val body = json.parseToJsonElement(response.body) as? JsonObject
                    ?: throw IOException(BackendText.catalogNotObject)
                PlaybackDebugDiagnostics.appleCatalog(route, step = 6, httpStatus = response.code, limit = limit, session = session)
                return body
            } catch (error: SerializationException) {
                PlaybackDebugDiagnostics.appleCatalog(route, step = 7, httpStatus = response.code, limit = limit, session = session)
                if (attempt >= 3) throw IOException(BackendText.catalogJsonInvalid, error)
            } catch (error: IOException) {
                PlaybackDebugDiagnostics.appleCatalog(route, step = 7, httpStatus = response.code, limit = limit, session = session)
                if (attempt >= 3) throw error
            }
            delay(500L shl attempt++)
        }
    }

    private suspend fun requestJson(initialUrl: HttpUrl, source: RequestSource): JsonObject {
        var url = initialUrl
        var attempt = 0
        var languageFallback = false
        while (true) {
            ensureSource(source)
            val response = try {
                fetchApple(url, source)
            } catch (error: AppleAccountTokenMissingException) {
                ensureSource(source)
                throw error
            } catch (error: AppleCatalogTokenMissingException) {
                ensureSource(source)
                throw error
            } catch (error: IOException) {
                ensureSource(source)
                if (attempt >= 3) throw error
                delay(500L shl attempt++)
                ensureSource(source)
                continue
            }
            ensureSource(source)
            if (response.code == 400 && !languageFallback && url.queryParameter("l") != null) {
                languageFallback = true
                url = url.newBuilder().removeAllQueryParameters("l").build()
                continue
            }
            if (response.code in RETRY_STATUS && attempt < 3) {
                val retryAfter = response.retryAfter?.toLongOrNull()?.coerceIn(0, 32)?.times(1000L) ?: 0L
                delay(maxOf(500L shl attempt++, retryAfter))
                ensureSource(source)
                continue
            }
            if (response.code !in 200..299) throw httpFailure(response)
            try {
                return json.parseToJsonElement(response.body) as? JsonObject
                    ?: throw IOException(BackendText.catalogNotObject)
            } catch (error: SerializationException) {
                if (attempt >= 3) throw IOException(BackendText.catalogJsonInvalid, error)
            } catch (error: IOException) {
                if (attempt >= 3) throw error
            }
            delay(500L shl attempt++)
            ensureSource(source)
        }
    }

    private fun httpFailure(response: HttpBody): AppleCatalogHttpException {
        val message = try {
            (json.parseToJsonElement(response.body) as? JsonObject)?.text("msg")
                ?.substringBefore('\n')?.substringBefore('\r')?.trim()?.take(320)?.takeIf { it.isNotEmpty() }
        } catch (_: SerializationException) {
            null
        }
        return AppleCatalogHttpException(response.code, message, appleCatalogErrorCode(response.body))
    }

    private data class HttpBody(val code: Int, val body: String, val retryAfter: String?)

    private suspend fun fetch(
        url: HttpUrl,
        client: OkHttpClient = api.client,
        developerToken: String? = null,
        musicUserToken: String? = null,
    ): HttpBody = suspendCancellableCoroutine { continuation ->
        val builder = if (developerToken != null) appleCatalogRequest(url, developerToken, musicUserToken)
            else Request.Builder().url(url).get()
        val call = client.newCall(builder.build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isCancelled) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val body = response.use { HttpBody(it.code, it.body?.string().orEmpty(), it.header("Retry-After")) }
                    continuation.resume(body)
                } catch (error: IOException) {
                    if (!continuation.isCancelled) continuation.resumeWithException(error)
                }
            }
        })
    }

    /** The transport is session-bound and obtains its token only through AppleDeveloperToken. */
    private suspend fun <T> withSearchAccount(
        route: Int,
        storefrontOverride: String? = null,
        block: suspend (AppleDeviceTransport, String) -> T,
    ): T {
        PlaybackDebugDiagnostics.appleCatalog(route, step = 1, session = accountRuntime.catalogDiagnosticSession())
        val consumer = "catalog-search:${UUID.randomUUID()}"
        accountRuntime.retainLease(consumer)
        try {
            val transport = accountRuntime.transport(catalogRoute = route)
            PlaybackDebugDiagnostics.appleCatalog(route, step = 2, session = accountRuntime.catalogDiagnosticSession())
            val storefront = storefrontOverride?.let(::country) ?: accountStorefront(transport)
            accountRuntime.requireCurrent(transport)
            PlaybackDebugDiagnostics.appleCatalog(route, step = 3, session = accountRuntime.catalogDiagnosticSession())
            return block(transport, storefront).also { accountRuntime.requireCurrent(transport) }
        } finally {
            accountRuntime.releaseLease(consumer)
        }
    }

    private suspend fun accountStorefront(transport: AppleDeviceTransport): String {
        transport.storefront.normalizedAppleCountry()?.let { return it }
        if (!NUMERIC_STOREFRONT.matches(transport.storefront)) {
            throw IOException(BackendText.appleAccountStorefrontMissing)
        }
        if (transport.musicUserToken.isBlank()) {
            PlaybackDebugDiagnostics.appleCatalog(route = 4, step = PlaybackDebugDiagnostics.APPLE_STEP_TOKEN_NOT_SENT,
                session = accountRuntime.catalogDiagnosticSession())
            throw AppleAccountTokenMissingException()
        }
        val key = AccountStorefrontKey(transport.accountId, transport.storefront, transport.runtimeEpoch,
            transport.sessionGeneration, transport.requestRevision)
        return accountStorefrontMutex.withLock {
            accountRuntime.requireCurrent(transport)
            accountStorefrontCache?.takeIf { it.first == key }?.let { return@withLock it.second }
            val body = requestSearchJson(APPLE_CATALOG_BASE.newBuilder().addPathSegments("v1/me/storefront").build(),
                transport, transport.musicUserToken)
            val resource = (body["data"] as? JsonArray)?.singleOrNull() as? JsonObject
            val storefront = resource?.takeIf { it.text("type") == "storefronts" }
                ?.text("id").normalizedAppleCountry() ?: throw IOException(BackendText.appleAccountStorefrontMissing)
            accountRuntime.requireCurrent(transport)
            accountStorefrontCache = key to storefront
            storefront
        }
    }

    internal suspend fun accountSearchStorefront(): String = withSearchAccount(route = 4) { _, storefront -> storefront }
    private fun catalog(storefront: String) = "/v1/catalog/${country(storefront)}"

    private fun country(value: String): String {
        val cc = value.lowercase(Locale.ROOT)
        require(cc.length == 2 && cc.all { it in 'a'..'z' }) { BackendText.appleStorefrontInvalid }
        return cc
    }

    private fun segment(value: String): String {
        require(value.isNotEmpty() && !value.contains("..") && value.all {
            it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' || it == '.'
        }) { BackendText.appleResourceIdInvalid }
        return value
    }
    private fun entityParams(type: Entity): Map<String, String> = when (type) {
        Entity.Song -> SONG_PARAMS
        Entity.Album -> ALBUM_PARAMS
        Entity.Artist -> ARTIST_PARAMS
        Entity.Playlist -> PLAYLIST_PARAMS
        Entity.MusicVideo -> mapOf("include" to "albums,artists")
        Entity.UploadedVideo -> emptyMap()
        Entity.Station -> mapOf("include" to "events,radio-show")
    }

    companion object {
        // Apple catalog search accepts at most 25 resources per page.
        internal const val SEARCH_LIMIT = 25
        private val MOTION_TALL_KEYS = listOf("motionDetailTall", "motionTallVideo3x4")
        private val MOTION_SQUARE_KEYS = listOf(
            "motionDetailSquare", "motionSquareVideo1x1", "motionArtistSquare1x1",
        )
        private val APPLE_CATALOG_BASE = "https://api.music.apple.com".toHttpUrl()
        private val AMLL_LYRICS_ENDPOINT = "https://api.amll.dev/v1/lyrics/get".toHttpUrl()
        private val ROUTE = Regex("/v1/(?:catalog/[a-z]{2}(?:/[A-Za-z0-9_.,:/-]+)?|editorial/[a-z]{2}/[A-Za-z0-9_.,:/-]+|recommendations/[a-z]{2}|me/recommendations|storefronts)")
        private val REQUEST_COUNTRY = Regex("/v1/(?:catalog|editorial|recommendations)/([a-z]{2})(?:/|$)")
        private val NUMERIC_STOREFRONT = Regex("[0-9]+(?:-[0-9,]+)?(?: t:music[0-9]+)?")
        private val RETRY_STATUS = setOf(429, 502, 503, 504)
        private val SEARCH_TYPES = listOf(Entity.Song, Entity.Album, Entity.MusicVideo, Entity.Playlist, Entity.Artist)
        private val SEARCH_PAGE_PARAMS = mapOf(
            "limit" to SEARCH_LIMIT.toString(), "with" to "serverBubbles", "omit[resource]" to "autos",
            "include[songs]" to "artists", "relate[songs]" to "albums",
        )
        private val PAGINATION_PARAMS = mapOf("limit" to SEARCH_LIMIT.toString(), "offset" to "", "with" to "attributes", "l" to "")
        private val TRACK_PARAMS = mapOf(
            "include[songs]" to "artists", "include[music-videos]" to "artists",
            "fields[artists]" to "name,artwork,url",
            "fields[songs]" to "name,artistName,curatorName,composerName,artwork,playParams,contentRating,albumName,albumArtistName,discNumber,trackNumber,url,durationInMillis,extendedAssetUrls",
            "fields[albums]" to "name,artwork,playParams,url",
        )
        private val SONG_PARAMS = mapOf(
            "include" to "albums,artists,credits,music-videos", "include[artists]" to "albums",
            "fields[artists]" to "name,url,artwork", "extend" to "extendedAssetUrls",
        )
        private val ALBUM_PARAMS = TRACK_PARAMS + mapOf(
            "fields[albums]" to "name,artistName,artwork,editorialVideo,playParams,url,trackCount,genreNames,releaseDate,recordLabel,copyright,editorialNotes,contentRating",
            "extend" to "offers,editorialArtwork,editorialVideo,extendedAssetUrls",
            "art[url]" to "f", "include" to "record-labels,artists", "meta[albums:tracks]" to "popularity",
            "include[songs]" to "artists,composers,albums", "include[music-videos]" to "artists",
            "include[playlists]" to "curator", "fields[artists]" to "name,url,artwork",
            "fields[record-labels]" to "name,url", "fields[curators]" to "name",
            "views" to "appears-on,more-by-artist,related-videos,other-versions,you-might-also-like,audio-extras,video-extras",
        )
        private val ARTIST_PARAMS = mapOf(
            "art[url]" to "c,f",
            "extend" to "artistBio,isGroup,origin,bornOrFormed,editorialVideo,extendedAssetUrls,plainEditorialNotes",
            "include" to "record-labels,artists", "include[songs]" to "artists,albums",
            "extend[playlists]" to "trackCount", "include[music-videos]" to "artists",
            "meta[albums:tracks]" to "popularity", "limit[artists:top-songs]" to "24", "omit[resource]" to "autos",
            "views" to "appears-on-albums,compilation-albums,featured-albums,featured-on-albums,featured-release,full-albums,latest-release,live-albums,more-to-see,playlists,similar-artists,singles,music-videos,top-songs",
        )
        private val PLAYLIST_PARAMS = TRACK_PARAMS + mapOf(
            "extend" to "offers,editorialVideo", "art[url]" to "f",
            "include" to "tracks,curator", "omit[resource]" to "autos", "limit[tracks]" to SEARCH_LIMIT.toString(),
            "fields[curators]" to "name,url", "fields[apple-curators]" to "name,url",
            "limit[view.more-by-curator]" to "15", "limit[view.featured-artists]" to "15", "views" to "more-by-curator,featured-artists",
        )
        private val SUGGESTION_PARAMS = mapOf(
            "kinds" to "terms,topResults",
            "types" to "activities,artists,albums,music-videos,playlists,record-labels,songs,stations",
            "fields[albums]" to "artistName,artwork,contentRating,name,playParams,url", "fields[artists]" to "url,name,artwork",
            "limit[results:terms]" to "5", "limit[results:topResults]" to "10", "omit[resource]" to "autos",
            "art[url]" to "c,f", "with" to "naturalLanguage",
        )
        private val CATEGORY_PARAMS = mapOf(
            "name" to "search-landing", "omit[resource]" to "autos",
            "extend" to "editorialArtwork", "art[url]" to "c,f", "types" to "activities,apple-curators",
        )
        private val GROUPING_PARAMS = mapOf(
            "omit[resource:artists]" to "autos", "relate[songs]" to "albums",
            "include[albums]" to "artists", "include[songs]" to "artists", "include[music-videos]" to "artists",
            "include[stations]" to "events,radio-show", "extend[station-events]" to "editorialVideo",
            "fields[artists]" to "name,url,artwork,editorialArtwork,genreNames,plainEditorialNotes",
            "fields[albums]" to "artistName,artistUrl,artwork,contentRating,editorialArtwork,plainEditorialNotes,name,playParams,releaseDate,url,trackCount",
            "tabs" to "nonsubscriber", "art[url]" to "c,f", "extend" to "editorialArtwork,artistUrl,plainEditorialNotes",
        )
        private val ROOM_PARAMS = mapOf(
            "omit[resource:artists]" to "autos", "relate[songs]" to "albums",
            "include[albums]" to "artists", "include[songs]" to "artists",
            "fields[albums]" to "artistName,artistUrl,artwork,contentRating,editorialArtwork,editorialNotes,name,playParams,releaseDate,url,trackCount",
            "extend[albums]" to "artistUrl", "art[url]" to "c,f", "extend" to "editorialArtwork,plainEditorialNotes",
        )
        private val MULTIROOM_PARAMS = mapOf(
            "omit[resource:artists]" to "autos", "include[songs]" to "artists",
            "relate[songs]" to "albums", "art[url]" to "c,f", "extend" to "editorialArtwork,uber,lockupStyle,plainEditorialNotes",
        )
        private val CURATOR_PARAMS = mapOf(
            "art[url]" to "c,f", "include" to "grouping,playlists",
            "extend[apple-curators]" to "playlistCount", "extend[curators]" to "playlistCount",
            "extend" to "editorialArtwork,plainEditorialNotes", "omit[resource:artists]" to "autos",
            "include[songs]" to "artists", "relate[songs]" to "albums",
            "fields[albums]" to "artistName,artistUrl,artwork,contentRating,editorialArtwork,name,playParams,releaseDate,url,trackCount",
        )
        private val CHART_PARAMS = mapOf(
            "types" to "albums,songs,music-videos,playlists", "with" to "cityCharts,dailyGlobalTopCharts",
            "include" to "tracks", "include[songs]" to "artists", "relate[songs]" to "albums",
            "include[albums]" to "artists", "include[music-videos]" to "artists", "fields[artists]" to "name,url",
            "fields[albums]" to "artistName,artistUrl,artwork,contentRating,editorialArtwork,name,playParams,releaseDate,url,trackCount",
            "fields[playlists]" to "artistName,artistUrl,artwork,contentRating,editorialArtwork,name,playParams,releaseDate,url,curatorName",
            "omit[resource]" to "autos", "art[url]" to "c,f", "extend" to "artistUrl",
        )
    }
}

@Serializable
data class AppleCatalogResource(
    val id: String,
    val type: String,
    val href: String? = null,
    val attributes: JsonObject = JsonObject(emptyMap()),
    val relationships: Map<String, AppleCatalogPage> = emptyMap(),
    val views: Map<String, AppleCatalogPage> = emptyMap(),
    val meta: JsonObject = JsonObject(emptyMap()),
) {
    val name: String get() = attributes.text("name") ?: attributes.text("title") ?: id
    val artist: String get() = attributes.text("artistName") ?: attributes.text("curatorName") ?: ""
    val album: String get() = attributes.text("albumName") ?: ""
    val url: String? get() = attributes.text("url")
    val artwork: JsonObject? get() = attributes["artwork"] as? JsonObject
    val durationMs: Long get() = (attributes["durationInMillis"] as? JsonPrimitive)?.longOrNull ?: 0
    val explicit: Boolean get() = attributes.text("contentRating") == "explicit"

    /** Non-song catalogue entries must remain navigable entities, not fake playable audio tracks. */
    fun toTrack(fallbackCountry: String? = null): Track? {
        if (type != "songs") return null
        val primaryArtist = relationships["artists"]?.data?.firstOrNull()?.takeIf {
            it.type == "artists" && it.id != "0" && validCatalogId(Source.Apple, "artist", it.id)
        }
        val primaryAlbum = relationships["albums"]?.data?.firstOrNull()?.takeIf {
            it.type == "albums" && it.id != "0" && validCatalogId(Source.Apple, "album", it.id)
        }
        return Track(
            id, Source.Apple, name, artist, album,
            artwork?.text("url")?.replace("{c}", "bb"), durationMs,
            artistId = primaryArtist?.id.orEmpty(), albumId = primaryAlbum?.id.orEmpty(),
            artistArtworkTemplate = primaryArtist?.artwork?.text("url")?.replace("{c}", "bb"),
            albumArtist = attributes.text("albumArtistName").orEmpty().ifBlank { primaryAlbum?.artist.orEmpty() },
            discNumber = attributes.text("discNumber")?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            trackNumber = attributes.text("trackNumber")?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            country = catalogCountry(fallbackCountry),
            artistCountry = primaryArtist?.catalogCountry(null), albumCountry = primaryAlbum?.catalogCountry(null),
        )
    }

    fun artworkUrl(width: Int, height: Int = width, crop: String = "bb", format: String = "jpg"): String? =
        artwork?.text("url")?.expandArtworkUrl(width, height, crop, format)
}

internal fun AppleCatalogResource.catalogCountry(fallbackCountry: String?): String? =
    appleResourceCountry(type, id, href, url, fallbackCountry)

/** Only matching catalogue identity or an official same-resource URL is country evidence. */
internal fun appleResourceCountry(type: String, id: String, href: String?, url: String?, fallbackCountry: String?): String? {
    val resourceUri = try { href?.let(URI::create) } catch (_: IllegalArgumentException) { null }
    if (resourceUri != null && (resourceUri.rawAuthority == null ||
            resourceUri.scheme == "https" && resourceUri.rawAuthority == "api.music.apple.com")) {
        val parts = resourceUri.path.orEmpty().split('/')
        if (parts.size == 6 && parts[1] == "v1" && parts[2] == "catalog" && parts[4] == type && parts[5] == id) {
            parts[3].normalizedAppleCountry()?.let { return it }
        }
    }
    fallbackCountry.normalizedAppleCountry()?.let { return it }
    val official = try { url?.let(URI::create) } catch (_: IllegalArgumentException) { null } ?: return null
    if (official.scheme != "https" || !official.rawAuthority.equals("music.apple.com", ignoreCase = true)) return null
    val parts = official.path.orEmpty().split('/').filter(String::isNotEmpty)
    if (parts.size !in 3..4) return null
    val country = parts[0].normalizedAppleCountry() ?: return null
    val kind = when (type) {
        "songs" -> "song"
        "albums" -> "album"
        "artists" -> "artist"
        "playlists" -> "playlist"
        "music-videos" -> "music-video"
        "stations" -> "station"
        else -> return null
    }
    if (parts[1] == kind && parts.last() == id) return country
    if (type == "songs" && parts[1] == "album" &&
        url?.toHttpUrl()?.queryParameter("i") == id) return country
    return null
}

@Serializable
data class AppleCatalogPage(
    val data: List<AppleCatalogResource> = emptyList(),
    val next: String? = null,
    val href: String? = null,
    val name: String? = null,
    val meta: JsonObject = JsonObject(emptyMap()),
    val attributes: JsonObject = JsonObject(emptyMap()),
) {
    fun tracks(fallbackCountry: String? = null): List<Track> = data.mapNotNull { it.toTrack(fallbackCountry) }
}

@Serializable
data class AppleCatalogResponse(
    val data: List<AppleCatalogResource> = emptyList(),
    val next: String? = null,
    val results: JsonObject = JsonObject(emptyMap()),
    val meta: JsonObject = JsonObject(emptyMap()),
    @kotlinx.serialization.Transient val raw: JsonObject = JsonObject(emptyMap()),
    @kotlinx.serialization.Transient val requestStorefront: String? = null,
) {
    /** Charts use results.<type>[index], unlike search's results.<group>. */
    fun charts(type: String): List<AppleCatalogPage> =
        (results[type] as? JsonArray).orEmpty().map { CHART_JSON.decodeFromJsonElement<AppleCatalogPage>(it) }

    companion object {
        private val CHART_JSON = Json { ignoreUnknownKeys = true }
    }
}

@Serializable
data class AppleMotionArtwork(val tall: AppleMotionVariant?, val square: AppleMotionVariant?)

@Serializable
data class AppleMotionVariant(val hlsMasterUrl: String, val previewArtworkUri: String?)

internal data class AppleArtistArtwork(
    val squareArtwork: String?,
    val wideArtwork: String?,
    val squareMotion: AppleMotionVariant?,
    val wideMotion: AppleMotionVariant?,
    val logo: AppleArtistLogo?,
)

internal data class AppleArtistLogo(val url: String, val aspectRatio: Float?)

internal fun AppleCatalogResource.artistArtwork(): AppleArtistArtwork? {
    if (type != "artists") return null
    val editorial = attributes["editorialArtwork"] as? JsonObject
    val video = attributes["editorialVideo"] as? JsonObject
    val hero = when (val value = attributes["hero"]) {
        is JsonObject -> value.takeIf { it.nonBlankString("url") != null }
        is JsonArray -> value.asSequence().mapNotNull { it as? JsonObject }.flatMap {
            (it["content"] as? JsonArray).orEmpty().asSequence()
        }.mapNotNull { (it as? JsonObject)?.get("artwork") as? JsonObject }.firstOrNull()
        else -> null
    }
    fun image(value: JsonObject?, width: Int, height: Int, format: String = "jpg"): String? =
        value?.nonBlankString("url")?.expandArtworkUrl(width, height, "bb", format)?.takeIf(String::isTrustedMotionPreviewUrl)
    val squareMotion = video?.motionVariant(listOf("motionArtistSquare1x1"), 1080)?.takeIf { it.previewArtworkUri != null }
    val wideMotion = video?.motionVariant(listOf("motionArtistFullscreen16x9", "motionArtistWide16x9", "motionArtistSingular16x9"), 608)
        ?.takeIf { it.previewArtworkUri != null }
    val logoArtwork = editorial?.get("musicContentColorLogoTrimmed") as? JsonObject
    val width = (logoArtwork?.get("width") as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }
    val height = (logoArtwork?.get("height") as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }
    val ratio = if (width != null && height != null) width.toFloat() / height.toFloat() else null
    val logo = image(logoArtwork, 1080, ratio?.let { (1080 / it).roundToInt().coerceAtLeast(1) } ?: 1080, "png")
        ?.let { AppleArtistLogo(it, ratio) }
    return AppleArtistArtwork(
        squareArtwork = image(editorial?.get("vipSquare") as? JsonObject, 1080, 1080) ?: image(hero, 1080, 1080),
        wideArtwork = image(editorial?.get("centeredFullscreenBackground") as? JsonObject, 1080, 608),
        squareMotion = squareMotion, wideMotion = wideMotion, logo = logo,
    )
}

@Serializable
private data class CachedMotionArtwork(val key: String, val artwork: AppleMotionArtwork)

private const val MotionArtworkIndexCapacity = 128

private fun motionArtworkKey(baseUrl: String, storefront: String, type: String, id: String): String {
    val input = "$baseUrl\n$storefront\n$type\n$id".toByteArray(Charsets.UTF_8)
    return Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(input), Base64.NO_WRAP)
}

private fun LinkedHashMap<String, AppleMotionArtwork>.putRecentMotionArtwork(key: String, artwork: AppleMotionArtwork) {
    remove(key)
    put(key, artwork)
    if (size > MotionArtworkIndexCapacity) remove(keys.first())
}

private fun AppleMotionVariant.validatedCachedVariant(): AppleMotionVariant? {
    if (!hlsMasterUrl.isTrustedMotionHlsUrl()) {
        Log.w("FantasticMotion", "Rejected cached Apple motion video")
        return null
    }
    return if (previewArtworkUri != null && !previewArtworkUri.isTrustedMotionPreviewUrl()) {
        copy(previewArtworkUri = null)
    } else this
}

data class AppleSearchResult(val groups: List<AppleSearchGroup>, val response: AppleCatalogResponse)
data class AppleSearchGroup(val key: String, val page: AppleCatalogPage)

@Serializable
data class AppleSearchSuggestion(
    val kind: String,
    val displayTerm: String? = null,
    val searchTerm: String? = null,
    val content: AppleCatalogResource? = null,
)

@Serializable
data class AppleStorefront(
    val id: String,
    val name: String,
    val supportedLanguageTags: List<String>,
    val defaultLanguageTag: String,
)

internal data class CommunityLyricsEndpoint(val source: String, val url: HttpUrl, val identity: String)

data class AppleLyricsOptions(val language: String = "zh-Hans-CN", val script: String = "zh-Latn") {
    companion object {
        val DEFAULT = AppleLyricsOptions()
    }
}

internal fun isValidAppleLyricsTag(tag: String): Boolean = tag.length in 1..35 &&
    tag.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }

class AppleCatalogHttpException(val statusCode: Int, val serverMessage: String? = null, val appleErrorCode: Int = 0) : IOException(
    if (serverMessage.isNullOrBlank()) BackendText.appleHttpCode(statusCode) else BackendText.appleHttpMessage(statusCode, serverMessage),
)

private fun String.expandArtworkUrl(width: Int, height: Int, crop: String, format: String): String =
    replace("{w}", width.toString()).replace("{h}", height.toString())
        .replace("{c}", crop).replace("{f}", format)

private fun String.isMotionCatalogId(): Boolean = isNotEmpty() && this != "0" && all { it in '0'..'9' }

private fun JsonObject.motionVariant(keys: List<String>, previewHeight: Int): AppleMotionVariant? {
    for (key in keys) {
        val entry = this[key] ?: continue
        val candidate = entry as? JsonObject
        val video = candidate?.nonBlankString("video")
        if (video == null || !video.isTrustedMotionHlsUrl()) {
            Log.w("FantasticMotion", "Rejected Apple motion video for $key")
            continue
        }
        val preview = (candidate["previewFrame"] as? JsonObject)?.nonBlankString("url")
            ?.expandArtworkUrl(1080, previewHeight, "bb", "jpg")
            ?.takeIf(String::isTrustedMotionPreviewUrl)
        return AppleMotionVariant(video, preview)
    }
    return null
}

private fun JsonObject.nonBlankString(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content

private fun String.isTrustedMotionHlsUrl(): Boolean =
    trustedMotionUri("mvod.itunes.apple.com")?.path?.endsWith(".m3u8") == true

private fun String.isTrustedMotionPreviewUrl(): Boolean =
    trustedMotionUri("mzstatic.com") != null

private fun String.trustedMotionUri(domain: String): URI? {
    val uri = try {
        URI.create(this)
    } catch (_: IllegalArgumentException) {
        return null
    }
    val host = uri.host?.lowercase(Locale.ROOT) ?: return null
    // A bare authority excludes credentials and even explicitly empty/default ports.
    return uri.takeIf {
        uri.scheme == "https" && uri.rawAuthority.equals(host, ignoreCase = true) &&
            (host == domain || host.endsWith(".$domain"))
    }
}

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.strings(key: String): List<String> =
    (this[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
