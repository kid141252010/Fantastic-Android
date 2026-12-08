package io.github.kid141252010.fantastic.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.apple.runtime.AppleLoginState
import io.github.kid141252010.fantastic.data.AppleHomeDiagnosticSnapshot
import io.github.kid141252010.fantastic.data.AppleHomeDiagnostics
import io.github.kid141252010.fantastic.data.AppleHomeRecommendationException
import io.github.kid141252010.fantastic.data.AppleHomeRecommendationFailure
import io.github.kid141252010.fantastic.data.CatalogHit
import io.github.kid141252010.fantastic.data.MusicProvider
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.PersonalizedPlaylist
import io.github.kid141252010.fantastic.data.ProviderRecommendations
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.localization.AppText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import io.github.kid141252010.fantastic.data.providerRequest

@Composable
internal fun HomeScreen(
    app: FantasticApp,
    rootNavigationRequest: Int,
    onSettings: () -> Unit,
    onOpenApple: (CatalogHit) -> Unit,
) {
    val summaries by app.providerAccounts.summaries.collectAsStateWithLifecycle()
    val owners = remember(summaries) { summaries.mapValues { it.value.sessionId } }
    var recommendations by remember(owners) { mutableStateOf(ProviderRecommendations()) }
    var providerFeeds by remember(owners) { mutableStateOf(emptyMap<MusicProvider, ProviderRecommendations>()) }
    var selected by remember(owners, rootNavigationRequest) { mutableStateOf<PersonalizedPlaylist?>(null) }
    var loading by remember(owners) { mutableStateOf(false) }
    var failed by remember(owners) { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(owners, refresh) {
        if (owners.isEmpty()) return@LaunchedEffect
        loading = true
        failed = false
        try {
            val feeds = providerFeeds.toMutableMap()
            coroutineScope {
                owners.keys.forEach { provider -> launch {
                    val feed = try {
                        providerRequest(chain = 3, source = provider.ordinal + 2) { app.providerClient(provider).recommendations() }
                    } catch (cancelled: CancellationException) { throw cancelled
                    } catch (_: Exception) { null }
                    if (feed == null) failed = true else {
                        feeds[provider] = feed
                        providerFeeds = feeds.toMap()
                        val ranked = owners.keys.mapNotNull { feeds[it] }
                        // Publish each completed source without waiting for a slow or failed peer.
                        recommendations = ProviderRecommendations(
                            songs = (0 until (ranked.maxOfOrNull { it.songs.size } ?: 0)).flatMap { index ->
                                ranked.mapNotNull { it.songs.getOrNull(index) }
                            }.distinctBy { it.source to it.id },
                            playlists = (0 until (ranked.maxOfOrNull { it.playlists.size } ?: 0)).flatMap { index ->
                                ranked.mapNotNull { it.playlists.getOrNull(index) }
                            }.distinctBy { it.provider to it.id },
                        )
                    }
                } }
            }
        } finally { loading = false }
    }
    val appleRuntime by app.appleRuntime.state.collectAsStateWithLifecycle()
    val appleSignedIn = appleRuntime.login == AppleLoginState.SignedIn && !appleRuntime.accountKey.isNullOrBlank()
    var appleFeed by remember(appleRuntime.login, appleRuntime.accountKey, appleRuntime.storefront) {
        mutableStateOf<AppleHomeState>(AppleHomeState.Idle)
    }
    LaunchedEffect(appleRuntime.login, appleRuntime.accountKey, appleRuntime.storefront, refresh) {
        if (appleRuntime.login != AppleLoginState.SignedIn || appleRuntime.accountKey.isNullOrBlank()) {
            appleFeed = AppleHomeState.Failed(AppleHomeRecommendationFailure.SignedOut)
            AppleHomeDiagnostics.record(AppleHomeDiagnosticSnapshot(signedOut = 1))
            return@LaunchedEffect
        }
        val storefront = appleRuntime.storefront
        // Replace the previous success before the request so stale cards cannot survive a failure.
        appleFeed = AppleHomeState.Loading
        try {
            val hits = providerRequest(chain = 3, source = 1) { app.apple.homeRecommendations(storefront) }
            appleFeed = AppleHomeState.Ready(hits)
            AppleHomeDiagnostics.record(AppleHomeDiagnosticSnapshot(httpStatus = 200, successCount = hits.size))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: AppleHomeRecommendationException) {
            appleFeed = AppleHomeState.Failed(error.failure, error.httpStatus)
            AppleHomeDiagnostics.record(AppleHomeDiagnosticSnapshot(
                noStorefront = if (error.failure == AppleHomeRecommendationFailure.MissingStorefront) 1 else 0,
                noToken = if (error.failure == AppleHomeRecommendationFailure.MissingToken) 1 else 0,
                httpStatus = error.httpStatus ?: 0,
            ))
        } catch (_: Exception) {
            appleFeed = AppleHomeState.Failed(AppleHomeRecommendationFailure.Network)
            AppleHomeDiagnostics.record(AppleHomeDiagnosticSnapshot())
        }
    }
    val appleHits = (appleFeed as? AppleHomeState.Ready)?.hits.orEmpty()
    val appleLoading = appleFeed is AppleHomeState.Loading
    val appleFailure = (appleFeed as? AppleHomeState.Failed)
        ?.takeIf { it.failure != AppleHomeRecommendationFailure.SignedOut }
    val anyAccount = owners.isNotEmpty() || appleSignedIn
    val playlist = selected
    if (playlist != null) {
        val accountId = summaries[playlist.provider]?.accountId ?: return
        RecommendationPlaylist(app, playlist, accountId, onBack = { selected = null })
        return
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            LargeTitle(AppText.get(R.string.player_home), Modifier.weight(1f))
            if (anyAccount) IconButton(onClick = { refresh++ }, enabled = !loading && !appleLoading) {
                Icon(Icons.Rounded.Refresh, AppText.get(R.string.provider_refresh))
            }
            CircularIconButton(onClick = onSettings, modifier = Modifier.padding(end = 8.dp)) {
                Icon(Icons.Rounded.AccountCircle, AppText.get(R.string.player_settings), tint = MaterialTheme.colorScheme.primary)
            }
        }
        val songColumns = remember(recommendations.songs) { recommendations.songs.chunked(4) }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = LocalBarsPadding.current,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!anyAccount) item(key = "home-sign-in") { FeedMessage(AppText.get(R.string.home_sign_in_hint)) }
            if (loading) item(key = "home-loading") {
                CircularProgressIndicator(Modifier.padding(horizontal = Dimens.Page, vertical = 16.dp))
            }
            if (appleLoading) item(key = "apple-loading") {
                CircularProgressIndicator(Modifier.padding(horizontal = Dimens.Page, vertical = 16.dp))
            }
            if (appleFailure != null) item(key = "apple-load-error") {
                FeedMessage(appleFailureText(appleFailure), error = true)
            }
            if (failed) item(key = "home-load-error") {
                FeedMessage(AppText.get(R.string.home_recommendations_failed), error = true)
            }
            if (!loading && !failed && !appleLoading && !appleSignedIn && owners.isNotEmpty() &&
                recommendations.songs.isEmpty() && recommendations.playlists.isEmpty()) {
                item(key = "home-empty") { FeedMessage(AppText.get(R.string.provider_no_recommendations)) }
            }
            if (appleSignedIn && appleFeed is AppleHomeState.Ready && appleHits.isEmpty() &&
                !loading && !failed && recommendations.songs.isEmpty() && recommendations.playlists.isEmpty()) {
                item(key = "apple-empty") { FeedMessage(AppText.get(R.string.home_apple_empty)) }
            }
            if (appleHits.isNotEmpty()) {
                item(key = "apple-heading") { FeedHeading(AppText.get(R.string.home_apple_recommended)) }
                item(key = "apple-shelf") {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = Dimens.Page),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        items(appleHits, key = { "apple:${it.kind}:${it.id}" }) { hit ->
                            RecommendationCard(hit.title, hit.subtitle, hit.artwork) { onOpenApple(hit) }
                        }
                    }
                }
            }
            if (recommendations.playlists.isNotEmpty()) {
                item(key = "playlist-heading") { FeedHeading(AppText.get(R.string.home_recommended_playlists)) }
                item(key = "playlist-shelf") {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = Dimens.Page),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        items(recommendations.playlists, key = { "playlist:${it.provider}:${it.id}" }) { entry ->
                            RecommendationPlaylistCard(entry) { selected = entry }
                        }
                    }
                }
            }
            if (recommendations.songs.isNotEmpty()) {
                item(key = "song-heading") { FeedHeading(AppText.get(R.string.home_recommended_songs)) }
                item(key = "song-shelf") {
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        // Leave a visible edge of the next mixed group to signal horizontal scrolling.
                        val columnWidth = (maxWidth - Dimens.Page * 2 - 52.dp).coerceIn(224.dp, 360.dp)
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = Dimens.Page),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            itemsIndexed(
                                songColumns,
                                key = { _, column -> "song-group:${column.first().source}:${column.first().id}" },
                            ) { columnIndex, column ->
                                Column(Modifier.width(columnWidth)) {
                                    column.forEachIndexed { rowIndex, track ->
                                        key(track.source, track.id) {
                                            RecommendationSongRow(track, showDivider = rowIndex != column.lastIndex) {
                                                app.player.playQueue(recommendations.songs, columnIndex * 4 + rowIndex)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private sealed interface AppleHomeState {
    data object Idle : AppleHomeState
    data object Loading : AppleHomeState
    data class Ready(val hits: List<CatalogHit>) : AppleHomeState
    data class Failed(
        val failure: AppleHomeRecommendationFailure,
        val httpStatus: Int? = null,
    ) : AppleHomeState
}

private fun appleFailureText(failed: AppleHomeState.Failed): String = when (failed.failure) {
    AppleHomeRecommendationFailure.MissingStorefront -> AppText.get(R.string.home_apple_storefront_missing)
    AppleHomeRecommendationFailure.MissingToken -> AppText.get(R.string.home_apple_token_missing)
    AppleHomeRecommendationFailure.Http -> failed.httpStatus?.let {
        AppText.get(R.string.home_apple_failed_http, it)
    } ?: AppText.get(R.string.home_apple_failed)
    else -> AppText.get(R.string.home_apple_failed)
}

@Composable
private fun RecommendationCard(title: String, subtitle: String, artworkUrl: String?, onClick: () -> Unit) {
    Column(Modifier.width(168.dp).clickable(role = Role.Button, onClick = onClick)) {
        Md3MediaArtwork(artworkUrl, Modifier.fillMaxWidth().aspectRatio(1f), RoundedCornerShape(8.dp))
        Text(title, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyLarge,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (subtitle.isNotBlank()) {
            Text(subtitle, Modifier.padding(top = 2.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun RecommendationPlaylistCard(playlist: PersonalizedPlaylist, onClick: () -> Unit) {
    RecommendationCard(playlist.title, playlist.creator, playlist.artworkUrl, onClick)
}

@Composable
private fun RecommendationSongRow(track: Track, showDivider: Boolean = true, onPlay: () -> Unit) {
    AmSongRow(title = track.title, subtitle = track.artist, style = AmSongRowStyle.Shelf,
        artworkUrl = track.artwork(300), onClick = onPlay, showDivider = showDivider)
}

@Composable
private fun RecommendationPlaylist(app: FantasticApp, playlist: PersonalizedPlaylist, accountId: String, onBack: () -> Unit) {
    var tracks by remember(playlist, accountId) { mutableStateOf<List<Track>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var moreOpen by remember(playlist, accountId) { mutableStateOf(false) }
    var collectionRemoval by remember(playlist, accountId) { mutableStateOf<CollectionDownloadRemoval?>(null) }
    LaunchedEffect(playlist, accountId, refresh) {
        loading = true
        error = false
        tracks = emptyList()
        try {
            tracks = providerRequest(chain = 4, source = playlist.provider.ordinal + 2) {
                app.providerClient(playlist.provider).playlistTracks(playlist.id, accountId)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = true
        } finally {
            loading = false
        }
    }
    val downloads = rememberCollectionDownloads(app, tracks)
    val allReady = downloads.tracks.isNotEmpty() && downloads.unavailableCount == 0 &&
        downloads.readyCount == downloads.tracks.size
    val source = when (playlist.provider) {
        MusicProvider.QQ -> Source.QQ
        MusicProvider.Netease -> Source.Netease
    }
    val hit = remember(playlist, source) {
        CatalogHit(source, "playlist", playlist.id, playlist.title, playlist.creator, playlist.artworkUrl)
    }
    BackHandler(enabled = moreOpen) { moreOpen = false }
    BackHandler(enabled = collectionRemoval != null) { collectionRemoval = null }
    BackHandler(enabled = !moreOpen && collectionRemoval == null, onBack = onBack)

    val count = (if (loading || error) playlist.trackCount else tracks.size.toLong())
        .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    val countLabel = if (count > 0) pluralStringResource(R.plurals.library_count_songs, count, count) else ""
    val caption = listOf(playlist.provider.label(), countLabel).filter { it.isNotBlank() }.joinToString(" · ")
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Md3BackButton(onBack)
            Text(playlist.title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            IconButton(onClick = { moreOpen = true }) {
                Icon(Icons.Rounded.MoreHoriz, stringResource(R.string.catalog_action_more, playlist.title))
            }
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = LocalBarsPadding.current) {
            item(key = "playlist-header") {
                AmCollectionHeader(
                    artworkUrl = playlist.artworkUrl,
                    title = playlist.title,
                    subtitle = playlist.creator,
                    caption = caption,
                    description = "",
                    busy = loading,
                    onPlay = tracks.takeIf { it.isNotEmpty() }?.let { queue -> { app.player.playQueue(queue, 0) } },
                    onShuffle = tracks.takeIf { it.isNotEmpty() }?.let { queue -> { app.player.playQueue(queue, 0, shuffle = true) } },
                    onAction = if (downloads.downloadAllowed && downloads.tracks.isNotEmpty() && !allReady) ({ app.downloads.enqueue(downloads.tracks) }) else null,
                    actionLabel = stringResource(R.string.catalog_download),
                    actionReady = allReady,
                    onActionReady = if (allReady) ({ collectionRemoval = downloads.removalRequest(playlist.title) }) else null,
                    readyActionLabel = stringResource(R.string.library_remove_all_downloads_accessibility),
                )
            }
            if (loading) item(key = "playlist-loading") {
                CircularProgressIndicator(Modifier.padding(Dimens.Page))
            }
            if (error) item(key = "playlist-error") {
                FeedMessage(AppText.get(R.string.provider_playlist_failed), error = true)
                TextButton(onClick = { refresh++ }, modifier = Modifier.padding(horizontal = Dimens.Page)) {
                    Text(AppText.get(R.string.provider_refresh))
                }
            }
            if (!loading && !error && tracks.isEmpty()) item(key = "playlist-empty") {
                FeedMessage(AppText.get(R.string.provider_playlist_empty))
            }
            itemsIndexed(tracks, key = { index, _ -> index }) { index, track ->
                AmSongRow(
                    title = track.title,
                    subtitle = track.artist,
                    style = AmSongRowStyle.Collection,
                    artworkUrl = track.artwork(120),
                    onClick = { app.player.playQueue(tracks, index) },
                    trailing = { DownloadStatusMark(downloads.status(track)) },
                )
            }
        }
    }
    if (moreOpen) {
        val dismiss = { moreOpen = false }
        GlassSheet(playlist.title, onDismissRequest = dismiss, showHeader = false) {
            MediaActionContent(
                hit = hit,
                library = app.library,
                tracks = tracks,
                onPlay = if (tracks.isNotEmpty()) ({ dismiss(); app.player.playQueue(tracks, 0) }) else null,
                resolveTracks = {
                    if (tracks.isNotEmpty()) tracks
                    else app.providerClient(playlist.provider).playlistTracks(playlist.id, accountId)
                },
                onDismiss = dismiss,
            )
        }
    }
    collectionRemoval?.let { request ->
        CollectionDownloadRemovalDialog(request, onDismiss = { collectionRemoval = null }, onConfirm = {
            app.downloads.removeAll(request.records)
            collectionRemoval = null
        })
    }
}


@Composable
private fun FeedHeading(text: String) {
    Text(text, Modifier.padding(horizontal = Dimens.Page, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
}

@Composable
private fun FeedMessage(text: String, error: Boolean = false) {
    Text(text, Modifier.padding(horizontal = Dimens.Page, vertical = 12.dp),
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
}
