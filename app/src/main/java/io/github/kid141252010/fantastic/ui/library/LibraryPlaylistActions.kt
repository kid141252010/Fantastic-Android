package io.github.kid141252010.fantastic.ui.library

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
        SheetAction("返回", onClick = { selectingPlaylist = false })
        if (tracks.isNotEmpty()) destinations.forEach { destination ->
            SheetAction(destination.name, Icons.AutoMirrored.Outlined.PlaylistAdd, detail = "本地播放列表", onClick = {
                tracks.forEach { track -> app.library.addToPlaylist(destination.id, SearchCatalog.trackHit(track)) }
                onDismiss()
            })
        }
        return
    }
    if (playlist != null) {
        SheetAction("重命名", Icons.Outlined.Edit, onClick = onRename)
        SheetAction("移动到文件夹", Icons.Outlined.Folder, onClick = onMove)
    }
    if (downloads.pendingCount > 0) {
        SheetAction("下载", Icons.Outlined.Download, detail = "仅下载尚未完成的歌曲", onClick = {
            app.downloads.enqueue(downloads.tracks)
            onDismiss()
        })
    }
    if (tracks.isNotEmpty() && destinations.isNotEmpty()) {
        SheetAction("添加到播放列表…", Icons.AutoMirrored.Outlined.PlaylistAdd,
            detail = "添加此集合中的歌曲", onClick = { selectingPlaylist = true })
    }
    if (tracks.isNotEmpty() && player.canEditQueue) {
        SheetDivider()
        SheetAction("插播", Icons.AutoMirrored.Outlined.PlaylistPlay, onClick = {
            app.player.insertQueueItems(tracks, QueueInsertion.PlayNext)
            onDismiss()
        })
        if (player.canAddToQueueSection) {
            SheetAction("添加到队列", Icons.AutoMirrored.Outlined.PlaylistAdd, onClick = {
                app.player.insertQueueItems(tracks, QueueInsertion.AddToQueue)
                onDismiss()
            })
        }
    }
    if (tracks.isNotEmpty()) {
        SheetDivider()
        SheetAction("播放", Icons.Outlined.PlayArrow, onClick = {
            app.player.playQueue(tracks, 0)
            onDismiss()
        })
    }
    if (playlist != null) {
        SheetDivider()
        val favorite = playlist.favoriteAt > 0
        SheetAction(if (favorite) "取消喜爱" else "喜爱",
            if (favorite) Icons.Outlined.Star else Icons.Outlined.StarBorder, onClick = {
                app.library.togglePlaylistFavorite(playlist.id)
                onDismiss()
            })
        SheetAction("删除歌单", Icons.Outlined.Delete, destructive = true, onClick = onDelete)
    }
}
