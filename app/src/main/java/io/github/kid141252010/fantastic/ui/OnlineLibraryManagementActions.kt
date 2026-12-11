package io.github.kid141252010.fantastic.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.LibraryAdd
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.data.OnlineAccountKey
import io.github.kid141252010.fantastic.data.OnlineLibraryAction
import io.github.kid141252010.fantastic.data.OnlineLibraryException
import io.github.kid141252010.fantastic.data.OnlineLibraryFailureReason
import io.github.kid141252010.fantastic.data.OnlineLibraryManagementState
import io.github.kid141252010.fantastic.data.OnlineLibraryMutation
import io.github.kid141252010.fantastic.data.OnlineLibraryResource
import io.github.kid141252010.fantastic.data.OnlineLibraryStage
import io.github.kid141252010.fantastic.data.OnlineResourceKind
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.localization.AppText
import io.github.kid141252010.fantastic.ui.library.onlineMigrationErrorText
import io.github.kid141252010.fantastic.ui.library.onlineSourceLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class PendingOnlineEdit(
    val state: OnlineLibraryManagementState,
    val mutation: OnlineLibraryMutation,
    val label: String,
)

/** Reads permissions on opening/resuming; no write occurs until the target-specific confirmation. */
@Composable
internal fun OnlineLibraryResourceActions(
    app: FantasticApp,
    account: OnlineAccountKey,
    kind: OnlineResourceKind,
    id: String,
    tracks: List<Track> = emptyList(),
    resolveTracks: (suspend () -> List<Track>)? = null,
    trackRemovalOnly: Boolean = false,
    onChanged: (OnlineLibraryAction) -> Unit = {},
) {
    val adapter = app.onlineLibraryAdapter(account.source)
    val scope = rememberOnlineLibraryCommandScope(account)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val migration by app.libraryMigration.state.collectAsStateWithLifecycle()
    var state by remember(account, kind, id) { mutableStateOf<OnlineLibraryManagementState?>(null) }
    var loading by remember(account, kind, id) { mutableStateOf(true) }
    var busy by remember(account, kind, id) { mutableStateOf(false) }
    var error by remember(account, kind, id) { mutableStateOf<String?>(null) }
    var outcome by remember(account, kind, id) { mutableStateOf<String?>(null) }
    var reload by remember(account, kind, id) { mutableStateOf(0) }
    var pending by remember(account, kind, id) { mutableStateOf<PendingOnlineEdit?>(null) }
    var name by remember(account, kind, id) { mutableStateOf("") }
    var choosingTarget by remember(account, kind, id) { mutableStateOf(false) }
    var destinations by remember(account, kind, id) { mutableStateOf<List<OnlineLibraryResource>?>(null) }
    var deleted by remember(account, kind, id) { mutableStateOf(false) }
    val blocked = migration.loading || migration.storageError || migration.pending.any { it.account.sameAccount(account) }
    val canWrite = !loading && !busy && !blocked && adapter.currentAccount() == account
    fun canStart(): Boolean = !loading && !busy && !blocked && adapter.currentAccount() == account
    LaunchedEffect(account, kind, id, reload, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            loading = true
            state = null
            pending = null
            error = null
            try {
                if (!deleted) state = withContext(Dispatchers.IO) { adapter.inspectResource(account, kind, id) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = onlineMigrationErrorText(failure, OnlineLibraryStage.ResolveTarget) }
            finally { loading = false }
            awaitCancellation()
        }
    }
    fun choose(action: OnlineLibraryAction, label: String, target: OnlineLibraryManagementState? = state,
        songs: List<Track> = emptyList()) {
        if (!canStart() || target == null) return
        name = target.resource.title
        pending = PendingOnlineEdit(target, OnlineLibraryMutation(action, tracks = songs), label)
    }
    fun prepareRemoval(target: OnlineLibraryManagementState) {
        if (!canStart() || !target.canRemoveTracks) return
        busy = true; error = null; outcome = null
        scope.launch {
            try {
                val songs = (resolveTracks?.invoke() ?: tracks).distinctBy { it.source to it.id }
                if (songs.isEmpty()) throw OnlineLibraryException(OnlineLibraryStage.ResolveTracks, OnlineLibraryFailureReason.InvalidInput)
                if (adapter.currentAccount() != account) throw OnlineLibraryException(
                    OnlineLibraryStage.Account, OnlineLibraryFailureReason.AccountChanged)
                pending = PendingOnlineEdit(target, OnlineLibraryMutation(OnlineLibraryAction.RemoveTracks, tracks = songs),
                    AppText.get(R.string.online_manage_remove_tracks))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = onlineMigrationErrorText(failure, OnlineLibraryStage.ResolveTracks) }
            finally { busy = false }
        }
    }
    fun selectRemovalTarget() {
        if (!canStart()) return
        busy = true; error = null; outcome = null
        scope.launch {
            try {
                destinations = withContext(Dispatchers.IO) { adapter.writablePlaylists(account) }
                if (adapter.currentAccount() == account) choosingTarget = true
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = onlineMigrationErrorText(failure, OnlineLibraryStage.ResolveTarget) }
            finally { busy = false }
        }
    }
    val detail = when {
        busy -> AppText.get(R.string.online_manage_working)
        blocked -> AppText.get(if (migration.storageError) R.string.online_library_storage_error else R.string.online_library_write_pending)
        else -> AppText.get(R.string.online_manage_provider_account, onlineSourceLabel(account.source), account.accountId)
    }
    if (!trackRemovalOnly) SheetDivider()
    if (loading && !trackRemovalOnly) Text(AppText.get(R.string.online_manage_loading), Modifier.padding(16.dp))
    state?.let { current ->
        if (trackRemovalOnly) {
            if (current.canRemoveTracks && (tracks.isNotEmpty() || resolveTracks != null)) SheetAction(
                AppText.get(R.string.online_manage_remove_from_named_playlist, current.resource.title), Icons.Outlined.Delete,
                detail = detail, destructive = true, onClick = if (canWrite) ({ prepareRemoval(current) }) else null)
        } else {
            if (account.source == Source.Apple && current.canAddToLibrary && !current.resource.libraryMember) SheetAction(
                AppText.get(R.string.online_library_song_add_library), Icons.Outlined.LibraryAdd, detail = detail,
                onClick = if (canWrite) ({ choose(OnlineLibraryAction.AddToLibrary, AppText.get(R.string.online_library_song_add_library)) }) else null)
            if (current.canSetFavorite) SheetAction(
                AppText.get(if (current.resource.favorite) R.string.online_manage_unfavorite else R.string.online_manage_favorite,
                    onlineSourceLabel(account.source)),
                if (current.resource.favorite) Icons.Outlined.Star else Icons.Outlined.StarBorder, detail = detail,
                destructive = current.resource.favorite, onClick = if (canWrite) ({
                    choose(if (current.resource.favorite) OnlineLibraryAction.Unfavorite else OnlineLibraryAction.Favorite,
                        AppText.get(if (current.resource.favorite) R.string.online_manage_unfavorite else R.string.online_manage_favorite,
                            onlineSourceLabel(account.source)))
                }) else null)
            if (current.canRename) SheetAction(AppText.get(R.string.online_manage_rename), Icons.Outlined.Edit, detail = detail,
                onClick = if (canWrite) ({ choose(OnlineLibraryAction.Rename, AppText.get(R.string.online_manage_rename)) }) else null)
            if (current.canMakePrivate) SheetAction(AppText.get(R.string.online_manage_make_private), Icons.Outlined.Lock, detail = detail,
                onClick = if (canWrite) ({ choose(OnlineLibraryAction.MakePrivate, AppText.get(R.string.online_manage_make_private)) }) else null)
            if (current.canMakePublic) SheetAction(AppText.get(R.string.online_manage_make_public), Icons.Outlined.LockOpen, detail = detail,
                onClick = if (canWrite) ({ choose(OnlineLibraryAction.MakePublic, AppText.get(R.string.online_manage_make_public)) }) else null)
            if (current.canDelete) {
                val label = AppText.get(if (kind == OnlineResourceKind.Playlist) R.string.online_manage_delete_playlist else R.string.online_manage_delete_library)
                SheetAction(label, Icons.Outlined.Delete, detail = detail, destructive = true,
                    onClick = if (canWrite) ({ choose(OnlineLibraryAction.Delete, label) }) else null)
            }
        }
    }
    if (!trackRemovalOnly && !deleted && kind in setOf(OnlineResourceKind.Song, OnlineResourceKind.Album) &&
        adapter.supportsPlaylistTrackRemoval && (tracks.isNotEmpty() || resolveTracks != null)) {
        SheetAction(AppText.get(R.string.online_manage_remove_choose_playlist), Icons.Outlined.Delete, detail = detail,
            destructive = true, onClick = if (canWrite) ::selectRemovalTarget else null)
    }
    if (busy) Text(AppText.get(R.string.online_manage_working), Modifier.padding(16.dp))
    error?.let { message ->
        Text(message, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
        if (!busy) TextButton(onClick = { outcome = null; reload++ }) { Text(AppText.get(R.string.online_library_recheck)) }
    }
    outcome?.let { Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
    if (choosingTarget) AlertDialog(onDismissRequest = { if (!busy) choosingTarget = false },
        title = { Text(AppText.get(R.string.online_manage_remove_choose_playlist)) }, text = {
            Column {
                Text(detail)
                if (destinations.isNullOrEmpty()) Text(AppText.get(R.string.online_library_no_writable_playlists))
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(destinations.orEmpty(), key = { it.remoteId }) { playlist ->
                        TextButton(enabled = !busy, onClick = {
                            busy = true; error = null
                            scope.launch {
                                try {
                                    val target = withContext(Dispatchers.IO) {
                                        adapter.inspectResource(account, OnlineResourceKind.Playlist, playlist.remoteId)
                                    }
                                    if (target?.canRemoveTracks != true) throw OnlineLibraryException(
                                        OnlineLibraryStage.ResolveTarget, OnlineLibraryFailureReason.TargetRejected)
                                    val songs = (resolveTracks?.invoke() ?: tracks).distinctBy { it.source to it.id }
                                    if (songs.isEmpty()) throw OnlineLibraryException(OnlineLibraryStage.ResolveTracks, OnlineLibraryFailureReason.InvalidInput)
                                    if (adapter.currentAccount() != account) throw OnlineLibraryException(
                                        OnlineLibraryStage.Account, OnlineLibraryFailureReason.AccountChanged)
                                    choosingTarget = false
                                    pending = PendingOnlineEdit(target, OnlineLibraryMutation(OnlineLibraryAction.RemoveTracks, tracks = songs),
                                        AppText.get(R.string.online_manage_remove_tracks))
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (failure: Exception) { choosingTarget = false; error = onlineMigrationErrorText(failure, OnlineLibraryStage.ResolveTarget) }
                                finally { busy = false }
                            }
                        }) { Text(playlist.title) }
                    }
                }
            }
        }, confirmButton = { TextButton(enabled = !busy, onClick = { choosingTarget = false }) { Text(AppText.get(R.string.library_cancel)) } })
    pending?.let { edit ->
        val rename = edit.mutation.action == OnlineLibraryAction.Rename
        AlertDialog(onDismissRequest = { if (!busy) pending = null }, title = { Text(edit.label) }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(AppText.get(R.string.online_manage_confirm_target, onlineSourceLabel(account.source), account.accountId, edit.state.resource.title))
                if (edit.mutation.action == OnlineLibraryAction.RemoveTracks) Text(AppText.get(
                    R.string.online_manage_remove_tracks_confirm, edit.mutation.tracks.size))
                else Text(AppText.get(if (edit.mutation.action == OnlineLibraryAction.Delete && kind == OnlineResourceKind.Playlist)
                    R.string.online_manage_delete_playlist_confirm else R.string.online_manage_change_confirm))
                if (rename) OutlinedTextField(name, { name = it.take(200) }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                    label = { Text(AppText.get(R.string.library_field_name)) })
                if (busy) Text(AppText.get(R.string.online_manage_working))
            }
        }, dismissButton = { TextButton(enabled = !busy, onClick = { pending = null }) { Text(AppText.get(R.string.library_cancel)) } },
            confirmButton = { TextButton(enabled = canWrite && (!rename || name.isNotBlank()), onClick = {
                if (!canStart()) return@TextButton
                val target = edit.state.resource
                val mutation = edit.mutation.copy(name = if (rename) name.trim() else "")
                busy = true; error = null; outcome = null
                scope.launch {
                    try {
                        val result = app.libraryMigration.manage(adapter, account, target.kind, target.remoteId, mutation)
                        pending = null
                        outcome = AppText.get(R.string.online_manage_confirmed) + (result.refreshDiagnostic?.let {
                            "\n" + AppText.get(R.string.online_manage_refresh_failed, it)
                        } ?: "")
                        if (!trackRemovalOnly && mutation.action == OnlineLibraryAction.Delete) { deleted = true; state = null }
                        else reload++
                        if (result.refreshDiagnostic == null) onChanged(mutation.action)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) {
                        pending = null
                        error = AppText.get(R.string.online_manage_not_confirmed) + "\n" + onlineMigrationErrorText(failure, OnlineLibraryStage.WriteTracks)
                    } finally { busy = false }
                }
            }) { Text(edit.label) } })
    }
}
