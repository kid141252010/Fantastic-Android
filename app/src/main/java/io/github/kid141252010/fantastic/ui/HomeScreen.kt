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
import androidx.compose.material.icons.rounded.PlayArrow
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.data.PersonalizedPlaylist
import io.github.kid141252010.fantastic.data.ProviderRecommendations
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.localization.AppText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

@Composable
internal fun HomeScreen(app: FantasticApp, rootNavigationRequest: Int, onSettings: () -> Unit) {
    val summaries by app.providerAccounts.summaries.collectAsStateWithLifecycle()
    val owners = remember(summaries) { summaries.mapValues { it.value.sessionId } }
    var recommendations by remember(owners) { mutableStateOf(ProviderRecommendations()) }
    var selected by remember(owners, rootNavigationRequest) { mutableStateOf<PersonalizedPlaylist?>(null) }
    var loading by remember(owners) { mutableStateOf(false) }
    var failed by remember(owners) { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(owners, refresh) {
        if (owners.isEmpty()) return@LaunchedEffect
        loading = true
        failed = false
        try {
            val results = coroutineScope {
                owners.keys.map { provider ->
                    async {
                        try { app.providerClient(provider).recommendations()
                        } catch (cancelled: CancellationException) { throw cancelled
                        } catch (_: Exception) { null }
                    }
                }.map { it.await() }
            }
            failed = results.any { it == null }
            val feeds = results.filterNotNull()
            // Round-robin preserves each provider's ranking without separate platform shelves.
            recommendations = ProviderRecommendations(
                songs = (0 until (feeds.maxOfOrNull { it.songs.size } ?: 0)).flatMap { index ->
                    feeds.mapNotNull { it.songs.getOrNull(index) }
                }.distinctBy { it.source to it.id },
                playlists = (0 until (feeds.maxOfOrNull { it.playlists.size } ?: 0)).flatMap { index ->
                    feeds.mapNotNull { it.playlists.getOrNull(index) }
                }.distinctBy { it.provider to it.id },
            )
        } finally { loading = false }
    }
    val playlist = selected
    if (playlist != null) {
        val accountId = summaries[playlist.provider]?.accountId ?: return
        RecommendationPlaylist(app, playlist, accountId, onBack = { selected = null })
        BackHandler { selected = null }
        return
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            LargeTitle(AppText.get(R.string.player_home), Modifier.weight(1f))
            if (owners.isNotEmpty()) IconButton(onClick = { refresh++ }, enabled = !loading) {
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
            if (owners.isEmpty()) item(key = "home-sign-in") { FeedMessage(AppText.get(R.string.home_sign_in_hint)) }
            if (loading) item(key = "home-loading") {
                CircularProgressIndicator(Modifier.padding(horizontal = Dimens.Page, vertical = 16.dp))
            }
            if (failed) item(key = "home-load-error") {
                FeedMessage(AppText.get(R.string.home_recommendations_failed), error = true)
            }
            if (!loading && !failed && owners.isNotEmpty() && recommendations.songs.isEmpty() && recommendations.playlists.isEmpty()) {
                item(key = "home-empty") { FeedMessage(AppText.get(R.string.provider_no_recommendations)) }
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

@Composable
private fun RecommendationPlaylistCard(playlist: PersonalizedPlaylist, onClick: () -> Unit) {
    Column(Modifier.width(168.dp).clickable(role = Role.Button, onClick = onClick)) {
        Md3MediaArtwork(playlist.artworkUrl, Modifier.fillMaxWidth().aspectRatio(1f), RoundedCornerShape(8.dp))
        Text(playlist.title, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyLarge,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (playlist.creator.isNotBlank()) {
            Text(playlist.creator, Modifier.padding(top = 2.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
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
    LaunchedEffect(playlist, accountId, refresh) {
        loading = true
        error = false
        tracks = emptyList()
        try { tracks = app.providerClient(playlist.provider).playlistTracks(playlist.id, accountId)
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (_: Exception) { error = true
        } finally { loading = false }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Md3BackButton(onBack)
            Text(playlist.title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            IconButton(enabled = tracks.isNotEmpty(), onClick = { app.player.playQueue(tracks, 0) }) {
                Icon(Icons.Rounded.PlayArrow, AppText.get(R.string.player_play))
            }
        }
        Text(playlist.provider.label(), Modifier.padding(horizontal = Dimens.Page, vertical = 8.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = LocalBarsPadding.current) {
            if (loading) item { CircularProgressIndicator(Modifier.padding(Dimens.Page)) }
            if (error) item {
                FeedMessage(AppText.get(R.string.provider_playlist_failed), error = true)
                TextButton(onClick = { refresh++ }, modifier = Modifier.padding(horizontal = Dimens.Page)) {
                    Text(AppText.get(R.string.provider_refresh))
                }
            }
            if (!loading && !error && tracks.isEmpty()) item { FeedMessage(AppText.get(R.string.provider_playlist_empty)) }
            // Index is the occurrence identity; repeated songs must remain selectable.
            itemsIndexed(tracks, key = { index, _ -> index }) { index, track ->
                RecommendationSongRow(track) { app.player.playQueue(tracks, index) }
            }
        }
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
