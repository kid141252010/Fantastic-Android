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
import io.github.kid141252010.fantastic.ui.SheetDivider
import io.github.kid141252010.fantastic.ui.rememberCollectionDownloads

/** Local collections have no catalog ID, cloud sharing or owner-only online actions. */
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
    val player by app.player.state.collectAsStateWithLifecycle()
    val downloads = rememberCollectionDownloads(app, tracks)
    val destinations = remember(snapshot.playlists, playlist?.id) {
        snapshot.playlists.filter { it.id != playlist?.id }
    }
    var selectingPlaylist by remember(playlist?.id) { mutableStateOf(false) }
    if (selectingPlaylist) {
        BackHandler { selectingPlaylist = false }
        SheetAction(AppText.get(R.string.library_action_back), onClick = { selectingPlaylist = false })
        if (tracks.isNotEmpty()) destinations.forEach { destination ->
            SheetAction(destination.name, Icons.AutoMirrored.Outlined.PlaylistAdd, detail = AppText.get(R.string.library_local_playlist_detail), onClick = {
                tracks.forEach { track -> app.library.addToPlaylist(destination.id, SearchCatalog.trackHit(track)) }
                onDismiss()
            })
        }
        return
    }
    if (playlist != null) {
        SheetAction(AppText.get(R.string.library_menu_rename), Icons.Outlined.Edit, onClick = onRename)
        SheetAction(AppText.get(R.string.library_menu_move_to_folder), Icons.Outlined.Folder, onClick = onMove)
    }
    if (downloads.downloadAllowed && downloads.pendingCount > 0) {
        SheetAction(AppText.get(R.string.library_action_download), Icons.Outlined.Download, detail = AppText.get(R.string.library_download_incomplete_detail), onClick = {
            app.downloads.enqueue(downloads.tracks)
            onDismiss()
        })
    }
    if (tracks.isNotEmpty() && destinations.isNotEmpty()) {
        SheetAction(
            AppText.get(R.string.library_add_to_playlist), Icons.AutoMirrored.Outlined.PlaylistAdd,
            detail = AppText.get(R.string.library_add_loaded_songs, AppText.quantity(R.plurals.library_count_songs, tracks.size, tracks.size)),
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
    if (playlist != null) {
        SheetDivider()
        val favorite = playlist.favoriteAt > 0
        SheetAction(AppText.get(if (favorite) R.string.library_action_unfavorite else R.string.library_action_favorite),
            if (favorite) Icons.Outlined.Star else Icons.Outlined.StarBorder, onClick = {
                app.library.togglePlaylistFavorite(playlist.id)
                onDismiss()
            })
        SheetAction(AppText.get(R.string.library_menu_delete_playlist), Icons.Outlined.Delete, destructive = true, onClick = onDelete)
    }
}
