package io.github.kid141252010.fantastic.ui.library

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlaylistPlay
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.data.OnlineAccountKey
import io.github.kid141252010.fantastic.data.OnlineLibraryAccountSnapshot
import io.github.kid141252010.fantastic.data.OnlineLibraryBlockRule
import io.github.kid141252010.fantastic.data.OnlineLibraryResource
import io.github.kid141252010.fantastic.data.OnlineResourceKind
import io.github.kid141252010.fantastic.data.OnlineSyncPolicy
import io.github.kid141252010.fantastic.data.OnlineSyncScope
import io.github.kid141252010.fantastic.data.OnlineSyncScopeType
import io.github.kid141252010.fantastic.data.OnlineSyncStatus
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.project
import io.github.kid141252010.fantastic.data.toTrack
import io.github.kid141252010.fantastic.localization.AppText
import io.github.kid141252010.fantastic.ui.Dimens
import io.github.kid141252010.fantastic.ui.Md3BackButton
import io.github.kid141252010.fantastic.ui.Md3MediaArtwork
import io.github.kid141252010.fantastic.ui.Md3MediaRow
import io.github.kid141252010.fantastic.ui.amPageBackground
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun onlineSourceLabel(source: Source): String = when (source) {
    Source.Apple -> "Apple Music"
    Source.QQ -> AppText.get(R.string.settings_provider_qq)
    Source.Netease -> AppText.get(R.string.settings_provider_netease)
}

internal fun onlineScopeLabel(type: OnlineSyncScopeType): String = AppText.get(when (type) {
    OnlineSyncScopeType.All -> R.string.online_library_screen_scope_all
    OnlineSyncScopeType.Playlists -> R.string.online_library_screen_scope_playlists
    OnlineSyncScopeType.Artists -> R.string.online_library_screen_scope_artists
    OnlineSyncScopeType.Albums -> R.string.online_library_screen_scope_albums
    OnlineSyncScopeType.Songs -> R.string.online_library_screen_scope_songs
    OnlineSyncScopeType.Favorites -> R.string.online_library_screen_scope_favorites
})

private fun OnlineSyncScopeType.resourceKind(): OnlineResourceKind? = when (this) {
    OnlineSyncScopeType.Playlists -> OnlineResourceKind.Playlist
    OnlineSyncScopeType.Artists -> OnlineResourceKind.Artist
    OnlineSyncScopeType.Albums -> OnlineResourceKind.Album
    OnlineSyncScopeType.Songs -> OnlineResourceKind.Song
    else -> null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OnlineLibraryScreen(app: FantasticApp, onBack: () -> Unit, startInBrowse: Boolean = false) {
    var browse by rememberSaveable { mutableStateOf(startInBrowse) }
    var source by rememberSaveable { mutableStateOf(Source.Apple) }
    val runtime by app.appleRuntime.state.collectAsStateWithLifecycle()
    val summaries by app.providerAccounts.summaries.collectAsStateWithLifecycle()
    val disk by app.onlineLibraryStore.snapshot.collectAsStateWithLifecycle()
    val account = remember(source, runtime, summaries) { app.onlineLibraryAdapter(source).currentAccount() }
    val stored = disk.accounts.firstOrNull { it.account == account }
    DisposableEffect(app, source) {
        if (source == Source.Apple) app.appleRuntime.retainLease("online-library-screen")
        onDispose { if (source == Source.Apple) app.appleRuntime.releaseLease("online-library-screen") }
    }
    BackHandler(onBack = onBack)
    Scaffold(containerColor = amPageBackground(), topBar = {
        TopAppBar(title = { Text(AppText.get(R.string.online_library_screen_title)) }, navigationIcon = { Md3BackButton(onBack) })
    }) { insets ->
        Column(Modifier.fillMaxSize().padding(insets)) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = Dimens.Page),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Source.entries.forEach { item ->
                    FilterChip(source == item, onClick = { source = item }, label = { Text(onlineSourceLabel(item)) })
                }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = Dimens.Page),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!browse, { browse = false }, label = { Text(AppText.get(R.string.online_library_screen_configure)) })
                FilterChip(browse, { browse = true }, label = { Text(AppText.get(R.string.online_library_screen_browse)) })
            }
            Text(if (account == null) AppText.get(R.string.online_library_screen_no_account)
                else AppText.get(R.string.online_library_screen_signed_in_as, account.accountId),
                Modifier.padding(horizontal = Dimens.Page, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
            if (disk.storageError) Text(AppText.get(R.string.online_library_storage_error),
                Modifier.padding(horizontal = Dimens.Page), color = MaterialTheme.colorScheme.error)
            key(source, account) {
                if (browse) OnlineMirrorBrowser(app, account, stored)
                else OnlineScopeEditor(app, source, account, stored, disk.storageError)
            }
        }
    }
}

@Composable
private fun ScopeChoices(selected: OnlineSyncScopeType, onSelect: (OnlineSyncScopeType) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = Dimens.Page),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OnlineSyncScopeType.entries.forEach { type ->
            FilterChip(selected == type, { onSelect(type) }, label = { Text(onlineScopeLabel(type)) })
        }
    }
}

@Composable
private fun OnlineScopeEditor(app: FantasticApp, source: Source, account: OnlineAccountKey?,
    stored: OnlineLibraryAccountSnapshot?, storageError: Boolean) {
    val scope = rememberCoroutineScope()
    var type by remember(stored?.policy) { mutableStateOf(stored?.policy?.scope?.type ?: OnlineSyncScopeType.All) }
    var selected by remember(stored?.policy) { mutableStateOf(stored?.policy?.scope?.ids?.toSet().orEmpty()) }
    var discovery by remember { mutableStateOf<List<OnlineLibraryResource>?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var blocked by remember { mutableStateOf(false) }
    val specific = type != OnlineSyncScopeType.All && type != OnlineSyncScopeType.Favorites
    val options = remember(discovery, stored?.resources, type, query) {
        (discovery ?: stored?.resources.orEmpty()).filter {
            it.kind == type.resourceKind() && (query.isBlank() || it.title.contains(query, true) || it.artist.contains(query, true))
        }.sortedBy { it.title.lowercase() }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 32.dp)) {
        item {
            Column(Modifier.padding(horizontal = Dimens.Page), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(AppText.get(R.string.online_library_screen_read_only), style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(AppText.get(R.string.online_library_screen_enabled), Modifier.weight(1f))
                    Switch(stored?.policy?.enabled == true, onCheckedChange = { enabled ->
                        app.onlineLibrarySync.configure(source, stored?.policy?.scope ?: OnlineSyncScope(), enabled)
                    }, enabled = account != null && !storageError)
                }
                Text(syncStatus(stored), style = MaterialTheme.typography.bodySmall)
                OutlinedButton(enabled = account != null && !loading && !storageError, onClick = {
                    val expected = account ?: return@OutlinedButton
                    loading = true
                    error = null
                    scope.launch {
                        try {
                            val adapter = app.onlineLibraryAdapter(source)
                            val result = withContext(Dispatchers.IO) { adapter.read(OnlineSyncPolicy(expected)) }
                            check(adapter.currentAccount() == expected) { "account_changed" }
                            check(result.complete) { "incomplete" }
                            discovery = result.resources
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { error = AppText.get(R.string.online_library_screen_discovery_failed, failure.javaClass.simpleName) }
                        finally { loading = false }
                    }
                }) {
                    if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(AppText.get(R.string.online_library_screen_discover))
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Text(AppText.get(R.string.online_library_screen_scope), style = MaterialTheme.typography.titleMedium)
            }
            ScopeChoices(type) { type = it; selected = emptySet() }
            Column(Modifier.padding(horizontal = Dimens.Page), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (specific) {
                    Text(AppText.get(R.string.online_library_screen_scope_help), style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(AppText.get(R.string.online_library_screen_search)) })
                    if (selected.isEmpty()) Text(AppText.get(R.string.online_library_screen_scope_empty))
                }
                Button(enabled = account != null && !storageError && (!specific || selected.isNotEmpty()), onClick = {
                    app.onlineLibrarySync.configure(source, OnlineSyncScope(type, selected.toList()))
                }) { Text(AppText.get(R.string.online_library_screen_save_scope)) }
                TextButton(onClick = { app.onlineLibrarySync.refresh(source) }, enabled = stored != null && !storageError) {
                    Text(AppText.get(R.string.online_library_screen_refresh))
                }
                TextButton(onClick = { blocked = true }, enabled = stored != null && !storageError) {
                    Text(AppText.get(R.string.online_library_screen_blocked))
                }
            }
        }
        if (specific) items(options, key = { it.key }) { resource ->
            val checked = resource.remoteId in selected || resource.catalogId in selected
            Row(Modifier.fillMaxWidth().padding(horizontal = Dimens.Page), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked, onCheckedChange = {
                    selected = if (checked) selected - resource.remoteId - resource.catalogId.orEmpty() else selected + resource.remoteId
                })
                Column(Modifier.weight(1f)) {
                    Text(resource.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(resource.artist, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
    if (blocked && account != null) BlockedItemsDialog(app, account) { blocked = false }
}

private data class MirrorRow(val resource: OnlineLibraryResource, val position: Int? = null)

@Composable
private fun OnlineMirrorBrowser(app: FantasticApp, account: OnlineAccountKey?, stored: OnlineLibraryAccountSnapshot?) {
    val scope = rememberCoroutineScope()
    var filter by remember { mutableStateOf(OnlineSyncScopeType.All) }
    var relation by remember { mutableStateOf<OnlineLibraryResource?>(null) }
    var query by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val projection = remember(stored) { stored?.project() }
    val rows = remember(projection, filter, relation, query) {
        val resources = projection?.resources.orEmpty()
        val songs = resources.filter { it.kind == OnlineResourceKind.Song }.associateBy { it.remoteId }
        val parent = relation
        val selected = if (parent?.kind == OnlineResourceKind.Playlist) {
            projection?.occurrences.orEmpty().filter { it.playlistId == parent.remoteId }.sortedBy { it.position }
                .mapNotNull { occurrence -> songs[occurrence.songId]?.let { MirrorRow(it, occurrence.position + 1) } }
        } else resources.asSequence().filter { resource ->
            if (parent == null) filter == OnlineSyncScopeType.All ||
                filter == OnlineSyncScopeType.Favorites && resource.favorite || resource.kind == filter.resourceKind()
            else resource.kind == OnlineResourceKind.Song && when (parent.kind) {
                OnlineResourceKind.Artist -> parent.remoteId in resource.artistIds || resource.artistId == parent.remoteId ||
                    parent.catalogId?.let { it in resource.artistIds || it == resource.catalogArtistId } == true
                OnlineResourceKind.Album -> resource.albumId == parent.remoteId ||
                    parent.catalogId?.let { it == resource.albumId || it == resource.catalogAlbumId } == true
                else -> false
            }
        }.sortedWith(compareBy<OnlineLibraryResource> { it.kind }.thenBy { it.title.lowercase() }).map(::MirrorRow).toList()
        selected.filter { query.isBlank() || it.resource.title.contains(query, true) || it.resource.artist.contains(query, true) || it.resource.album.contains(query, true) }
    }
    val queue = remember(rows, account) {
        val indices = IntArray(rows.size) { -1 }
        val tracks = rows.mapIndexedNotNull { index, row -> account?.let { row.resource.toTrack(it) }?.also { indices[index] = 0 } }
        var next = 0
        indices.indices.forEach { if (indices[it] == 0) indices[it] = next++ }
        tracks to indices
    }
    Column(Modifier.fillMaxSize()) {
        ScopeChoices(filter) { filter = it; relation = null }
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = Dimens.Page),
            singleLine = true, label = { Text(AppText.get(R.string.online_library_screen_search)) })
        if (relation != null) TextButton(onClick = { relation = null; query = "" }) { Text(relation!!.title + " · " + onlineScopeLabel(filter)) }
        error?.let { Text(it, Modifier.padding(horizontal = Dimens.Page), color = MaterialTheme.colorScheme.error) }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 32.dp)) {
            item {
                Text(syncStatus(stored), Modifier.padding(horizontal = Dimens.Page, vertical = 8.dp))
                TextButton(onClick = { if (account != null) app.onlineLibrarySync.refresh(account.source) }, enabled = account != null) {
                    Text(AppText.get(R.string.online_library_screen_refresh))
                }
                if (rows.isEmpty()) Text(AppText.get(R.string.online_library_screen_browse_empty), Modifier.padding(Dimens.Page))
            }
            itemsIndexed(rows, key = { index, row -> "${row.resource.key}:${row.position ?: index}" }) { index, row ->
                val resource = row.resource
                Md3MediaRow(title = resource.title, subtitle = listOfNotNull(resource.artist.takeIf { it.isNotBlank() },
                    row.position?.let { AppText.get(R.string.online_library_screen_occurrence, it) },
                    if (resource.kind == OnlineResourceKind.Song && queue.second[index] < 0) AppText.get(R.string.online_library_screen_not_playable) else null).joinToString(" · "),
                    onClick = if (account == null) null else ({
                        if (app.onlineLibraryAdapter(account.source).currentAccount() == account) {
                            if (resource.kind != OnlineResourceKind.Song) { relation = resource; query = "" }
                            else if (queue.second[index] >= 0) app.player.playQueue(queue.first, queue.second[index])
                        }
                    }), leading = { Md3MediaArtwork(resource.artwork, Modifier.size(52.dp), icon = when (resource.kind) {
                        OnlineResourceKind.Song -> Icons.Rounded.MusicNote
                        OnlineResourceKind.Album -> Icons.Rounded.Album
                        OnlineResourceKind.Artist -> Icons.Rounded.Person
                        OnlineResourceKind.Playlist -> Icons.Rounded.PlaylistPlay
                    }) }, trailing = {
                        IconButton(onClick = {
                            val expected = account ?: return@IconButton
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        check(app.onlineLibraryAdapter(expected.source).currentAccount() == expected) { "account_changed" }
                                        app.onlineLibraryStore.setBlock(OnlineLibraryBlockRule(expected, resource.kind, resource.remoteId,
                                            updatedAtMs = System.currentTimeMillis()))
                                    }
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (failure: Exception) { error = failure.javaClass.simpleName }
                            }
                        }) { Icon(Icons.Rounded.Block, AppText.get(R.string.online_library_screen_block)) }
                    })
            }
        }
    }
}

@Composable
private fun BlockedItemsDialog(app: FantasticApp, account: OnlineAccountKey, onDismiss: () -> Unit) {
    val disk by app.onlineLibraryStore.snapshot.collectAsStateWithLifecycle()
    val stored = disk.accounts.firstOrNull { it.account == account }
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(AppText.get(R.string.online_library_screen_blocked)) }, text = {
        Column {
            Text(AppText.get(R.string.online_library_screen_blocked_detail))
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            LazyColumn(Modifier.heightIn(max = 380.dp)) {
                items(stored?.blocks.orEmpty(), key = { "${it.kind}:${it.remoteId}" }) { rule ->
                    val resource = stored?.resources?.firstOrNull { it.kind == rule.kind && it.remoteId == rule.remoteId }
                    TextButton(onClick = {
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    check(app.onlineLibraryAdapter(account.source).currentAccount() == account) { "account_changed" }
                                    app.onlineLibraryStore.setBlock(rule.copy(enabled = false))
                                }
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) { error = failure.javaClass.simpleName }
                        }
                    }) { Text((resource?.title ?: rule.remoteId) + " · " + AppText.get(R.string.online_library_screen_unblock)) }
                }
            }
        }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text(AppText.get(R.string.player_close)) } })
}

private fun syncStatus(snapshot: OnlineLibraryAccountSnapshot?): String = AppText.get(when (snapshot?.sync?.status) {
    null, OnlineSyncStatus.Never -> R.string.online_library_screen_sync_never
    OnlineSyncStatus.Running -> R.string.online_library_screen_sync_running
    OnlineSyncStatus.Complete -> R.string.online_library_screen_sync_count
    OnlineSyncStatus.Partial -> R.string.online_library_screen_sync_partial
    OnlineSyncStatus.Failed -> R.string.online_library_screen_sync_failed
    OnlineSyncStatus.AccountChanged -> R.string.online_library_screen_account_changed
}, snapshot?.resources?.size ?: 0)
