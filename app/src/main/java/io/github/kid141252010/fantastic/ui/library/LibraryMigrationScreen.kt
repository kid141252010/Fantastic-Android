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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.data.LocalLibraryMigrationMode
import io.github.kid141252010.fantastic.data.OnlineAccountKey
import io.github.kid141252010.fantastic.data.OnlineLibraryResource
import io.github.kid141252010.fantastic.data.OnlineMigrationItemStatus
import io.github.kid141252010.fantastic.data.OnlineMigrationWriteReport
import io.github.kid141252010.fantastic.data.OnlineResourceKind
import io.github.kid141252010.fantastic.data.OnlineSyncPolicy
import io.github.kid141252010.fantastic.data.OnlineSyncStatus
import io.github.kid141252010.fantastic.data.OnlineWriteTargetKind
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.localization.AppText
import io.github.kid141252010.fantastic.ui.Dimens
import io.github.kid141252010.fantastic.ui.Md3BackButton
import io.github.kid141252010.fantastic.ui.amPageBackground
import io.github.kid141252010.fantastic.ui.rememberOnlineLibraryCommandScope
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryMigrationScreen(app: FantasticApp, onBack: () -> Unit) {
    val local by app.library.snapshot.collectAsStateWithLifecycle()
    val state by app.libraryMigration.state.collectAsStateWithLifecycle()
    val runtime by app.appleRuntime.state.collectAsStateWithLifecycle()
    val providers by app.providerAccounts.summaries.collectAsStateWithLifecycle()
    var source by rememberSaveable { mutableStateOf(Source.Apple) }
    val account = remember(source, runtime, providers) { app.onlineLibraryAdapter(source).currentAccount() }
    val onlineDisk by app.onlineLibraryStore.snapshot.collectAsStateWithLifecycle()
    val cachedAccount = account?.let { expected -> onlineDisk.accounts.firstOrNull { it.account.sameAccount(expected) } }
    val sourceSyncReady = cachedAccount?.let { it.policy.enabled && it.sync.status == OnlineSyncStatus.Complete } == true
    val tracks = remember(local) { app.libraryMigration.localTracks() }
    val sourceTracks = remember(tracks, source) { tracks.filter { it.source == source } }
    val sourceEntryCount = local.items.count { it.hit.source == source } +
        local.playlists.sumOf { playlist -> playlist.tracks.count { it.hit.source == source } }
    val sourceOnlyPlaylistCount = local.playlists.count { playlist ->
        playlist.tracks.isNotEmpty() && playlist.tracks.all { it.hit.source == source }
    }
    val pending = state.pending.firstOrNull { account?.sameAccount(it.account) == true }
    val scope = rememberOnlineLibraryCommandScope(account)
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var replace by remember { mutableStateOf(false) }
    var write by remember(account) { mutableStateOf(false) }
    var abandon by remember(account) { mutableStateOf(false) }
    var candidates by remember(account) { mutableStateOf<List<OnlineLibraryResource>?>(null) }
    var resolve by remember(account) { mutableStateOf<OnlineLibraryResource?>(null) }
    var report by remember(account) { mutableStateOf<OnlineMigrationWriteReport?>(null) }
    val ready = !busy && !local.loading && !local.persistenceError && !state.loading && !state.storageError
    DisposableEffect(app, source) {
        if (source == Source.Apple) app.appleRuntime.retainLease("library-migration-screen")
        onDispose { if (source == Source.Apple) app.appleRuntime.releaseLease("library-migration-screen") }
    }
    fun command(action: suspend () -> Unit) {
        if (!ready) return
        busy = true; error = null
        scope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = AppText.get(R.string.online_library_screen_migration_error, failure.javaClass.simpleName) }
            finally { busy = false }
        }
    }
    BackHandler(onBack = onBack)
    Scaffold(containerColor = amPageBackground(), topBar = {
        TopAppBar(title = { Text(AppText.get(R.string.online_library_screen_migration_title)) }, navigationIcon = { Md3BackButton(onBack) })
    }) { insets ->
        LazyColumn(Modifier.fillMaxSize().padding(insets), contentPadding = PaddingValues(Dimens.Page),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Text(AppText.get(R.string.online_library_screen_migration_notice))
                if (state.storageError || local.persistenceError) Text(AppText.get(R.string.online_library_storage_error), color = MaterialTheme.colorScheme.error)
                if (busy || state.loading || local.loading) CircularProgressIndicator(Modifier.size(24.dp))
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
            item {
                LocalLibraryMigrationMode.entries.forEach { mode ->
                    val label = AppText.get(when (mode) {
                        LocalLibraryMigrationMode.Keep -> R.string.online_library_screen_migration_keep
                        LocalLibraryMigrationMode.Replace -> R.string.online_library_screen_migration_replace
                        LocalLibraryMigrationMode.Merge -> R.string.online_library_screen_migration_merge
                    })
                    FilterChip(selected = state.mode == mode, enabled = ready, onClick = {
                        when (mode) {
                            LocalLibraryMigrationMode.Keep -> command { app.libraryMigration.apply(mode) }
                            LocalLibraryMigrationMode.Replace -> replace = true
                            LocalLibraryMigrationMode.Merge -> when {
                                account == null -> error = AppText.get(R.string.online_library_screen_no_account)
                                sourceTracks.isEmpty() -> error = AppText.get(R.string.online_library_screen_migration_empty)
                                else -> write = true
                            }
                        }
                    }, label = { Text(label) })
                }
            }
            item {
                Text(if (state.backupAvailable) AppText.get(R.string.online_library_screen_migration_backup_available,
                    DateFormat.getDateTimeInstance().format(Date(state.backupAtMs))) else AppText.get(R.string.online_library_screen_migration_no_backup))
                TextButton(enabled = ready, onClick = { command { app.libraryMigration.backup() } }) {
                    Text(AppText.get(R.string.online_library_screen_migration_backup))
                }
                TextButton(enabled = ready && state.backupAvailable, onClick = { command { app.libraryMigration.restore() } }) {
                    Text(AppText.get(R.string.online_library_screen_migration_restore))
                }
            }
            item {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Source.entries.forEach { item -> FilterChip(source == item, { source = item }, label = { Text(onlineSourceLabel(item)) }) }
                }
                Text(if (account == null) AppText.get(R.string.online_library_screen_no_account)
                    else AppText.get(R.string.online_library_screen_signed_in_as, account.accountId))
                if (account != null && !sourceSyncReady) Text(AppText.get(R.string.online_library_screen_migration_replace_requires_sync),
                    color = MaterialTheme.colorScheme.error)
                Text(AppText.get(R.string.online_library_screen_migration_count, sourceTracks.size))
                Button(enabled = ready && account != null && sourceTracks.isNotEmpty() && pending == null, onClick = { write = true }) {
                    Text(AppText.get(R.string.online_library_screen_migration_writeback, onlineSourceLabel(source)))
                }
            }
            if (pending != null && account != null) item {
                Text(AppText.get(R.string.online_library_screen_migration_pending), style = MaterialTheme.typography.titleMedium)
                Text(pending.playlistName)
                if (pending.targetKind == OnlineWriteTargetKind.Playlist.name && pending.playlistId == null) {
                    Text(AppText.get(R.string.online_library_screen_migration_no_retry_create))
                    TextButton(enabled = ready, onClick = {
                        command {
                            val expected = account
                            val adapter = app.onlineLibraryAdapter(source)
                            val result = withContext(Dispatchers.IO) { adapter.read(OnlineSyncPolicy(expected)) }
                            check(adapter.currentAccount() == expected && result.complete) { "discovery_incomplete" }
                            candidates = result.resources.filter { it.kind == OnlineResourceKind.Playlist }
                        }
                    }) { Text(AppText.get(R.string.online_library_screen_migration_discover_playlists)) }
                } else TextButton(enabled = ready, onClick = { command {
                    report = app.libraryMigration.resume(app.onlineLibraryAdapter(source), account)
                    app.onlineLibrarySync.refresh(source)
                } }) { Text(AppText.get(R.string.online_library_screen_migration_resume)) }
                TextButton(enabled = ready, onClick = { abandon = true }) { Text(AppText.get(R.string.online_library_migration_abandon)) }
            }
        }
    }
    if (replace) AlertDialog(onDismissRequest = { replace = false }, title = { Text(AppText.get(R.string.online_library_screen_migration_replace)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(AppText.get(R.string.online_library_screen_migration_replace_confirm,
                    sourceEntryCount, sourceOnlyPlaylistCount, local.folders.size))
                if (!sourceSyncReady) Text(AppText.get(R.string.online_library_screen_migration_replace_requires_sync),
                    color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = { replace = false }) { Text(AppText.get(R.string.library_cancel)) } },
        confirmButton = { TextButton(enabled = ready && account != null && sourceSyncReady, onClick = {
            val expected = account ?: return@TextButton
            replace = false
            command { app.libraryMigration.apply(LocalLibraryMigrationMode.Replace, source, expected) }
        }) { Text(AppText.get(R.string.online_library_screen_migration_replace)) } })
    if (write && account != null) key(account) {
        val expected = account
        OnlineWriteDialog(app, expected, sourceTracks, onDismiss = { write = false }, onReport = { result ->
            write = false
            report = result
            if (result.items.size == sourceTracks.size && result.items.isNotEmpty() &&
                result.items.all { it.status == OnlineMigrationItemStatus.Confirmed }) {
                command {
                    val cached = app.onlineLibraryStore.loadedSnapshot().accounts.firstOrNull { it.account.sameAccount(expected) }
                        ?: error("Configure online library sync before merging")
                    val policy = if (cached.policy.account == expected) cached.policy else cached.policy.copy(account = expected)
                    check(policy.enabled) { "Enable sync for this platform before merging" }
                    app.onlineLibraryStore.activate(expected, policy)
                    val sync = app.librarySyncCoordinator.sync(app.onlineLibraryAdapter(source), policy)
                    check(sync.status == OnlineSyncStatus.Complete) { "The platform library could not be refreshed after write-back" }
                    app.libraryMigration.apply(LocalLibraryMigrationMode.Merge, source, expected)
                }
            }
        })
    }
    if (candidates != null) AlertDialog(onDismissRequest = { candidates = null },
        title = { Text(AppText.get(R.string.online_library_screen_migration_choose_playlist)) }, text = {
            LazyColumn(Modifier.heightIn(max = 360.dp)) { items(candidates.orEmpty(), key = { it.key }) { playlist ->
                TextButton(onClick = { resolve = playlist; candidates = null }) { Text(playlist.title + " · " + playlist.remoteId) }
            } }
        }, confirmButton = { TextButton(onClick = { candidates = null }) { Text(AppText.get(R.string.player_close)) } })
    val chosen = resolve
    if (chosen != null && account != null) AlertDialog(onDismissRequest = { resolve = null },
        title = { Text(AppText.get(R.string.online_library_screen_migration_choose_playlist)) },
        text = { Text(AppText.get(R.string.online_library_resolve_confirm, chosen.title, chosen.remoteId, account.accountId)) },
        dismissButton = { TextButton(onClick = { resolve = null }) { Text(AppText.get(R.string.library_cancel)) } },
        confirmButton = { TextButton(enabled = ready, onClick = { resolve = null; command {
            report = app.libraryMigration.resolvePlaylist(app.onlineLibraryAdapter(source), account, chosen.remoteId)
            app.onlineLibrarySync.refresh(source)
        } }) { Text(AppText.get(R.string.online_library_screen_migration_write)) } })
    if (abandon && account != null) AlertDialog(onDismissRequest = { abandon = false },
        title = { Text(AppText.get(R.string.online_library_migration_abandon)) }, text = { Text(AppText.get(R.string.online_library_migration_abandon_detail)) },
        dismissButton = { TextButton(onClick = { abandon = false }) { Text(AppText.get(R.string.library_cancel)) } },
        confirmButton = { TextButton(enabled = ready, onClick = { abandon = false; command {
            app.libraryMigration.abandon(app.onlineLibraryAdapter(source), account)
        } }) { Text(AppText.get(R.string.online_library_migration_abandon)) } })
    report?.let { OnlineWriteReportDialog(it) { report = null } }
}

@Composable
internal fun OnlineWriteDialog(app: FantasticApp, account: OnlineAccountKey, tracks: List<Track>,
    onDismiss: () -> Unit, onReport: (OnlineMigrationWriteReport) -> Unit) {
    var target by remember { mutableStateOf(if (account.source == Source.Apple) OnlineWriteTargetKind.Library else OnlineWriteTargetKind.Favorites) }
    var name by remember { mutableStateOf("Fantastic " + java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(Date())) }
    var selected by remember(tracks) { mutableStateOf<Set<String>>(tracks.mapTo(hashSetOf()) { it.id }) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberOnlineLibraryCommandScope(account)
    AlertDialog(onDismissRequest = onDismiss, title = { Text(AppText.get(R.string.online_library_screen_migration_writeback, onlineSourceLabel(account.source))) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(AppText.get(R.string.online_library_screen_signed_in_as, account.accountId))
            OnlineWriteTargetKind.entries.filter { account.source == Source.Apple || it != OnlineWriteTargetKind.Library }.forEach { kind ->
                FilterChip(selected = target == kind, enabled = !busy, onClick = { target = kind }, label = { Text(AppText.get(when (kind) {
                    OnlineWriteTargetKind.Library -> R.string.online_library_screen_migration_library
                    OnlineWriteTargetKind.Favorites -> R.string.online_library_screen_migration_favorites
                    OnlineWriteTargetKind.Playlist -> R.string.online_library_screen_migration_playlist
                })) })
            }
            if (target == OnlineWriteTargetKind.Playlist) OutlinedTextField(name, { name = it }, enabled = !busy,
                singleLine = true, label = { Text(AppText.get(R.string.online_library_screen_migration_playlist_name)) })
            Text(AppText.get(R.string.online_library_screen_migration_count, selected.size))
            LazyColumn(Modifier.heightIn(max = 220.dp)) {
                items(tracks, key = { "${it.source}:${it.id}" }) { track ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(track.id in selected, enabled = !busy, onCheckedChange = { checked ->
                            selected = if (checked) selected + track.id else selected - track.id
                        })
                        Text(track.title)
                    }
                }
            }
            if (busy) Text(AppText.get(R.string.online_library_screen_migration_writing))
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }, dismissButton = { TextButton(onClick = onDismiss) { Text(AppText.get(R.string.library_cancel)) } }, confirmButton = {
        TextButton(enabled = !busy && selected.isNotEmpty() && (target != OnlineWriteTargetKind.Playlist || name.isNotBlank()), onClick = {
            busy = true; error = null
            val chosen = tracks.filter { it.id in selected }
            scope.launch {
                try {
                    val report = app.libraryMigration.write(app.onlineLibraryAdapter(account.source), account, chosen, target, name)
                    app.onlineLibrarySync.refresh(account.source)
                    onReport(report)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { error = AppText.get(R.string.online_library_screen_migration_error, failure.javaClass.simpleName) }
                finally { busy = false }
            }
        }) { Text(AppText.get(R.string.online_library_screen_migration_write)) }
    })
}

@Composable
internal fun OnlineWriteReportDialog(report: OnlineMigrationWriteReport, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(AppText.get(R.string.online_library_screen_migration_done)) }, text = {
        LazyColumn(Modifier.heightIn(max = 400.dp)) { items(report.items, key = { "${it.source}:${it.id}" }) { item ->
            Text(AppText.get(when (item.status) {
                OnlineMigrationItemStatus.Confirmed -> R.string.online_library_screen_migration_report_confirmed
                OnlineMigrationItemStatus.Skipped -> R.string.online_library_screen_migration_report_skipped
                OnlineMigrationItemStatus.Failed -> R.string.online_library_screen_migration_report_failed
                OnlineMigrationItemStatus.Unconfirmed -> R.string.online_library_screen_migration_report_unconfirmed
            }, item.title, item.reason), Modifier.padding(vertical = 4.dp))
        } }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text(AppText.get(R.string.player_close)) } })
}
