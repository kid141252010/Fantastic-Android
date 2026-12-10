package io.github.kid141252010.fantastic.data

import io.github.kid141252010.fantastic.apple.runtime.AppleLoginState
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeClient
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeAvailability
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put

/** Account-bound Apple library reads and explicit writes; HTTP acceptance alone is not confirmation. */
internal class AppleOnlineLibraryAdapter(
    private val api: AppleCatalogApi,
    private val runtime: AppleRuntimeClient,
) : ProviderOnlineLibraryAdapter {
    override val source: Source = Source.Apple
    private val json = Json { ignoreUnknownKeys = true }

    override fun currentAccount(): OnlineAccountKey? {
        val state = runtime.state.value
        val account = state.accountKey ?: return null
        if (state.availability != AppleRuntimeAvailability.Ready || state.login != AppleLoginState.SignedIn) return null
        return OnlineAccountKey(source, account, state.loginGeneration, state.storefront.orEmpty(), runtimeEpoch = state.runtimeEpoch)
    }

    private suspend fun <T> bound(account: OnlineAccountKey, block: suspend (AppleDeviceHttp) -> T): T = withContext(Dispatchers.IO) {
        check(currentAccount() == account) { "apple_library_account_changed" }
        val session = runtime.playbackSession()
        check(currentAccount() == account && session.accountKey == account.accountId) { "apple_library_account_changed" }
        val result = block(AppleDeviceHttp(runtime, expectedSession = session))
        runtime.requireCurrent(session)
        check(currentAccount() == account) { "apple_library_account_changed" }
        result
    }

    private suspend fun request(
        http: AppleDeviceHttp,
        account: OnlineAccountKey,
        path: String,
        params: Map<String, String> = emptyMap(),
        body: String? = null,
        post: Boolean = false,
    ): AppleCatalogResponse {
        check(currentAccount() == account) { "apple_library_account_changed" }
        val url = AppleCatalogRequests.requestUrl(path, params)
        val reply = http.request(url, body = body, method = if (post) "POST" else "GET")
        check(currentAccount() == account) { "apple_library_account_changed" }
        if (reply.code !in 200..299) throw IOException("Apple library HTTP ${reply.code}")
        if (reply.body.isBlank()) {
            if (!post) throw IOException("apple_library_response_empty")
            return AppleCatalogResponse()
        }
        val root = json.parseToJsonElement(reply.body) as? JsonObject ?: throw IOException("apple_library_response_invalid")
        if ((root["errors"] as? JsonArray)?.isNotEmpty() == true) throw IOException("apple_library_request_rejected")
        if (!post && root["data"] !is JsonArray) throw IOException("apple_library_response_incomplete")
        return json.decodeFromJsonElement<AppleCatalogResponse>(root)
    }

    private suspend fun pages(
        http: AppleDeviceHttp,
        account: OnlineAccountKey,
        path: String,
        params: Map<String, String> = emptyMap(),
    ): List<AppleCatalogResource> {
        val values = ArrayList<AppleCatalogResource>()
        val seen = HashSet<String>()
        val route = AppleCatalogRequests.requestUrl(path).encodedPath
        var next: String? = path
        while (next != null) {
            val page = next
            val safe = AppleCatalogRequests.requestUrl(page)
            check(safe.encodedPath == route && seen.add(safe.toString())) { "apple_library_page_invalid" }
            val response = request(http, account, page, params)
            values.addAll(response.data)
            if (values.size > 100_000 || seen.size > 5_000) throw IOException("apple_library_size_limit")
            next = response.next?.takeIf(String::isNotBlank)
        }
        return values
    }

    override suspend fun read(policy: OnlineSyncPolicy): OnlineLibraryReadResult = bound(policy.account) { http ->
        val account = policy.account
        val country = api.accountSearchStorefront()
        check(currentAccount() == account) { "apple_library_account_changed" }
        val resources = LinkedHashMap<String, OnlineLibraryResource>()
        val occurrences = ArrayList<OnlinePlaylistOccurrence>()
        suspend fun add(resource: AppleCatalogResource, libraryMember: Boolean = false): OnlineLibraryResource? {
            val value = resource.toOnlineResource(libraryMember)?.copy(country = country) ?: return null
            val old = resources[value.key]
            val merged = if (old == null) value else value.copy(libraryMember = old.libraryMember || value.libraryMember,
                favorite = old.favorite || value.favorite)
            resources[value.key] = merged
            return merged
        }
        val selected = policy.scope.ids.toHashSet()
        // Library relationships use library IDs; do not equate them with catalog IDs or names.
        val kinds = when (policy.scope.type) {
            OnlineSyncScopeType.Playlists -> listOf("playlists")
            OnlineSyncScopeType.Songs -> listOf("songs", "playlists")
            else -> listOf("songs", "albums", "artists", "playlists")
        }
        for (kind in kinds) {
            val includes = when (kind) {
                "songs" -> "catalog,albums,artists"
                "albums" -> "catalog,artists"
                else -> "catalog"
            }
            val libraryItems = pages(http, account, "/v1/me/library/$kind", mapOf("include" to includes, "extend" to "inFavorites"))
            for (resource in libraryItems) {
                if (kind == "playlists" && policy.scope.type == OnlineSyncScopeType.Playlists && resource.id !in selected) continue
                if (kind == "songs" && policy.scope.type == OnlineSyncScopeType.Songs &&
                    resource.id !in selected && resource.catalogId() !in selected) continue
                add(resource, libraryMember = true)
            }
        }
        val playlists = resources.values.filter { it.kind == OnlineResourceKind.Playlist }
        for (playlist in playlists) {
            val tracks = pages(http, account, "/v1/me/library/playlists/${safeId(playlist.remoteId)}/tracks",
                mapOf("include" to "catalog,albums,artists", "extend" to "inFavorites"))
            tracks.forEachIndexed { index, resource ->
                if (policy.scope.type == OnlineSyncScopeType.Songs && resource.id !in selected && resource.catalogId() !in selected) return@forEachIndexed
                val song = add(resource) ?: return@forEachIndexed
                if (song.kind == OnlineResourceKind.Song) occurrences += OnlinePlaylistOccurrence(
                    playlist.remoteId, "${playlist.remoteId}:$index", song.remoteId, index,
                )
            }
        }
        if (policy.scope.type == OnlineSyncScopeType.Albums || policy.scope.type == OnlineSyncScopeType.Favorites) {
            val albums = resources.values.filter { it.kind == OnlineResourceKind.Album &&
                (it.remoteId in selected || it.catalogId in selected || policy.scope.type == OnlineSyncScopeType.Favorites && it.favorite) }
            for (album in albums) {
                val tracks = pages(http, account, "/v1/me/library/albums/${safeId(album.remoteId)}/tracks",
                    mapOf("include" to "catalog,albums,artists", "extend" to "inFavorites"))
                tracks.forEach { add(it, libraryMember = true) }
            }
        }
        OnlineLibraryReadResult(resources.values.toList(), occurrences, complete = true)
    }

    override suspend fun writablePlaylists(account: OnlineAccountKey): List<OnlineLibraryResource> = bound(account) { http ->
        pages(http, account, "/v1/me/library/playlists")
            .mapNotNull { it.takeIf { playlist -> playlist.attributes.booleanValue("canEdit") }?.toOnlineResource(true) }
    }

    override fun validatePlaylistName(name: String) {
        if (name.isBlank() || name.length > 200) {
            throw OnlineLibraryException(OnlineLibraryStage.WritePreflight, OnlineLibraryFailureReason.InvalidInput)
        }
    }

    override suspend fun createPlaylist(account: OnlineAccountKey, name: String): OnlineLibraryResource = bound(account) { http ->
        validatePlaylistName(name)
        val response = request(http, account, "/v1/me/library/playlists", body = buildJsonObject {
            put("attributes", buildJsonObject { put("name", name.trim()) })
        }.toString(), post = true)
        val created = response.data.singleOrNull()?.takeIf { it.type == "library-playlists" }
            ?: throw IOException("apple_library_playlist_not_confirmed")
        created.toOnlineResource(true) ?: throw IOException("apple_library_playlist_invalid")
    }

    override suspend fun addTracks(
        account: OnlineAccountKey,
        target: OnlineWriteTarget,
        tracks: List<Track>,
    ): OnlineWriteReceipt = bound(account) { http ->
        require(tracks.isNotEmpty() && tracks.size <= 1000)
        require(tracks.all { it.source == source && validCatalogId(source, "song", it.id) })
        val ids = tracks.map { it.id }.distinct()
        val before = targetMembers(http, account, target)
        val missing = ids.filterNot { it in before }
        for (batch in missing.chunked(100)) {
            if (target.kind == OnlineWriteTargetKind.Playlist) {
                request(http, account, "/v1/me/library/playlists/${safeId(target.playlistId)}/tracks", body = buildJsonObject {
                    put("data", JsonArray(batch.map { id -> buildJsonObject { put("id", id); put("type", "songs") } }))
                }.toString(), post = true)
            } else {
                val path = if (target.kind == OnlineWriteTargetKind.Favorites) "/v1/me/favorites" else "/v1/me/library"
                request(http, account, path, mapOf("ids[songs]" to batch.joinToString(",")), post = true)
            }
        }
        val confirmed = if (missing.isEmpty()) before else targetMembers(http, account, target)
        OnlineWriteReceipt(ids.filter { it in confirmed }, ids.filterNot { it in confirmed })
    }

    override suspend fun verifyTracks(
        account: OnlineAccountKey,
        target: OnlineWriteTarget,
        tracks: List<Track>,
    ): OnlineWriteReceipt = bound(account) { http ->
        require(tracks.size <= 100_000 && tracks.all {
            it.source == source && validCatalogId(source, "song", it.id) &&
                (it.providerAccountId == null || it.providerAccountId == account.accountId)
        })
        val members = targetMembers(http, account, target)
        val ids = tracks.map { it.id }.distinct()
        OnlineWriteReceipt(ids.filter { it in members }, ids.filterNot { it in members })
    }

    private suspend fun targetMembers(http: AppleDeviceHttp, account: OnlineAccountKey, target: OnlineWriteTarget): Set<String> {
        if (target.kind == OnlineWriteTargetKind.Playlist) {
            val playlist = request(http, account, "/v1/me/library/playlists/${safeId(target.playlistId)}").data.singleOrNull()
            if (playlist?.id != target.playlistId || playlist.type != "library-playlists" || !playlist.attributes.booleanValue("canEdit")) {
                throw OnlineLibraryException(OnlineLibraryStage.ResolveTarget, OnlineLibraryFailureReason.TargetRejected)
            }
        } else require(target.playlistId.isEmpty())
        val path = if (target.kind == OnlineWriteTargetKind.Playlist)
            "/v1/me/library/playlists/${safeId(target.playlistId)}/tracks" else "/v1/me/library/songs"
        return pages(http, account, path, mapOf("include" to "catalog", "extend" to "inFavorites"))
            .asSequence().filter { target.kind != OnlineWriteTargetKind.Favorites || it.attributes.booleanValue("inFavorites") }
            .mapNotNull { it.catalogId() }.toSet()
    }

    private fun safeId(id: String): String {
        require(id.isNotEmpty() && id.length <= 256 && id.all { it.isLetterOrDigit() && it.code < 128 || it in ".-_" })
        return id
    }
}

private fun AppleCatalogResource.catalogId(): String? = when (type) {
    "songs", "albums", "artists", "playlists" -> id
    else -> relationships["catalog"]?.data?.firstOrNull()?.id ?: (attributes["playParams"] as? JsonObject)?.stringValue("catalogId")
}

private fun AppleCatalogResource.toOnlineResource(libraryMember: Boolean): OnlineLibraryResource? {
    val kind = when (type) {
        "songs", "library-songs" -> OnlineResourceKind.Song
        "albums", "library-albums" -> OnlineResourceKind.Album
        "artists", "library-artists" -> OnlineResourceKind.Artist
        "playlists", "library-playlists" -> OnlineResourceKind.Playlist
        "music-videos", "library-music-videos" -> return null
        else -> throw IOException("apple_library_resource_type_invalid")
    }
    val catalog = relationships["catalog"]?.data?.firstOrNull()
    val artists = relationships["artists"]?.data.orEmpty()
    val catalogArtists = catalog?.relationships?.get("artists")?.data.orEmpty()
    return OnlineLibraryResource(
        kind = kind,
        remoteId = id,
        catalogId = catalogId(),
        title = name.take(300),
        artist = artist.take(300),
        album = album.take(300),
        artwork = artwork?.stringValue("url"),
        durationMs = durationMs,
        artistId = artists.firstOrNull()?.id ?: catalogArtists.firstOrNull()?.id.orEmpty(),
        albumId = relationships["albums"]?.data?.firstOrNull()?.id ?: catalog?.relationships?.get("albums")?.data?.firstOrNull()?.id.orEmpty(),
        favorite = attributes.booleanValue("inFavorites") || catalog?.attributes?.booleanValue("inFavorites") == true,
        providerType = type,
        observedAtMs = System.currentTimeMillis(),
        libraryMember = libraryMember,
        artistIds = (artists + catalogArtists).map { it.id }.distinct(),
        artistNames = (artists + catalogArtists).map { it.name.take(300) }.distinct(),
        writeId = catalogId(),
        catalogArtistId = catalogArtists.firstOrNull()?.id ?: artists.firstOrNull { it.type == "artists" }?.id.orEmpty(),
        catalogAlbumId = catalog?.relationships?.get("albums")?.data?.firstOrNull()?.id
            ?: relationships["albums"]?.data?.firstOrNull { it.type == "albums" }?.id.orEmpty(),
    )
}

private fun JsonObject.stringValue(name: String): String? =
    (this[name] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)

private fun JsonObject.booleanValue(name: String): Boolean =
    (this[name] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull() ?: false
