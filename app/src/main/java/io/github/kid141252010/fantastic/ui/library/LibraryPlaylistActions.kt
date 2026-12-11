package io.github.kid141252010.fantastic.ui.library

import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.localization.AppText
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.PlaylistAdd
import androidx.compose.material.icons.automirrored.outlined.PlaylistPlay
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.data.LibraryPlaylist
import io.github.kid141252010.fantastic.data.SearchCatalog
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.playback.QueueInsertion
import io.github.kid141252010.fantastic.ui.SheetAction
import io.github.kid141252010.fantastic.ui.OnlineLibrarySongActions
import io.github.kid141252010.fantastic.ui.OnlineLibraryResourceActions
import io.github.kid141252010.fantastic.data.OnlineResourceKind
import io.github.kid141252010.fantastic.ui.rememberLocalLibrarySources
import io.github.kid141252010.fantastic.ui.SheetDivider
import io.github.kid141252010.fantastic.ui.rememberCollectionDownloads

/** Collection actions follow each track’s platform and the playlist’s ownership. */
@Composable
internal fun LibraryPlaylistActions(
    app: FantasticApp,
    playlist: LibraryPlaylist?,
    tracks: List<Track>,
    onRename: () -> Unit,
    onMove: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val snapshot by app.library.snapshot.collectAsStateWithLifecycle()
    val runtime by app.appleRuntime.state.collectAsStateWithLifecycle()
    val providers by app.providerAccounts.summaries.collectAsStateWithLifecycle()
    val localSources = rememberLocalLibrarySources(app)
    val localTracks = remember(tracks, localSources) { tracks.filter { it.source in localSources } }
    val onlineTracks = remember(tracks, runtime, providers) { tracks.groupBy { it.source }.mapNotNull { (source, songs) ->
        app.onlineLibraryAdapter(source).currentAccount()?.let { it to songs }
    } }
    val localPlaylist = playlist?.takeUnless { it.isOnline }
    val editable = localPlaylist != null && snapshot.playlists.firstOrNull { it.id == localPlaylist.id }
        ?.tracks?.all { it.hit.source in localSources } == true
    val player by app.player.state.collectAsStateWithLifecycle()
    val downloads = rememberCollectionDownloads(app, tracks)
    val destinations = remember(snapshot.playlists, playlist?.id) {
        snapshot.playlists.filter { it.id != playlist?.id }
    }
    var selectingPlaylist by remember(playlist?.id, localSources) { mutableStateOf(false) }
    if (selectingPlaylist && localTracks.isNotEmpty()) {
        BackHandler { selectingPlaylist = false }
        SheetAction(AppText.get(R.string.library_action_back), onClick = { selectingPlaylist = false })
        destinations.forEach { destination ->
            SheetAction(destination.name, Icons.AutoMirrored.Outlined.PlaylistAdd, detail = AppText.get(R.string.library_local_playlist_detail), onClick = {
                localTracks.forEach { track -> app.library.addToPlaylist(destination.id, SearchCatalog.trackHit(track)) }
                onDismiss()
            })
        }
        return
    }
    if (playlist?.isOnline == true) {
        val source = playlist.source!!
        val account = app.onlineLibraryAdapter(source).currentAccount()?.takeIf { it.accountId == playlist.accountId }
        if (account != null) key(account, playlist.remoteId) {
            OnlineLibraryResourceActions(app, account, OnlineResourceKind.Playlist, playlist.remoteId!!)
        }
    }
    if (editable) {
        SheetAction(AppText.get(R.string.library_menu_rename), Icons.Outlined.Edit, onClick = onRename)
        SheetAction(AppText.get(R.string.library_menu_move_to_folder), Icons.Outlined.Folder, onClick = onMove)
    }
    if (downloads.downloadAllowed && downloads.pendingCount > 0) {
        SheetAction(AppText.get(R.string.library_action_download), Icons.Outlined.Download, detail = AppText.get(R.string.library_download_incomplete_detail), onClick = {
            app.downloads.enqueue(downloads.tracks)
            onDismiss()
        })
    }
    onlineTracks.forEach { (account, songs) ->
        key(account) { OnlineLibrarySongActions(app, account, songs, playlistOnly = playlist != null) }
    }
    if (localTracks.isNotEmpty() && destinations.isNotEmpty()) {
        SheetAction(
            AppText.get(R.string.library_add_to_playlist), Icons.AutoMirrored.Outlined.PlaylistAdd,
            detail = AppText.get(R.string.library_add_loaded_songs, AppText.quantity(R.plurals.library_count_songs, localTracks.size, localTracks.size)),
            onClick = { selectingPlaylist = true })
    }
    if (tracks.isNotEmpty() && player.canEditQueue) {
        SheetDivider()
        SheetAction(AppText.get(R.string.library_action_play_next), Icons.AutoMirrored.Outlined.PlaylistPlay, onClick = {
            app.player.insertQueueItems(tracks, QueueInsertion.PlayNext)
            onDismiss()
        })
        if (player.canAddToQueueSection) {
            SheetAction(AppText.get(R.string.library_action_add_to_queue), Icons.AutoMirrored.Outlined.PlaylistAdd, onClick = {
                app.player.insertQueueItems(tracks, QueueInsertion.AddToQueue)
                onDismiss()
            })
        }
    }
    if (tracks.isNotEmpty()) {
        SheetDivider()
        SheetAction(AppText.get(R.string.library_action_play), Icons.Outlined.PlayArrow, onClick = {
            app.player.playQueue(tracks, 0)
            onDismiss()
        })
    }
    if (editable && localPlaylist != null) {
        SheetDivider()
        val favorite = localPlaylist.favoriteAt > 0
        SheetAction(AppText.get(if (favorite) R.string.library_action_unfavorite else R.string.library_action_favorite),
            if (favorite) Icons.Outlined.Star else Icons.Outlined.StarBorder, onClick = {
                app.library.togglePlaylistFavorite(localPlaylist.id)
                onDismiss()
            })
        SheetAction(AppText.get(R.string.library_menu_delete_playlist), Icons.Outlined.Delete, destructive = true, onClick = onDelete)
    }
}
