package io.github.kid141252010.fantastic.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.unit.dp
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.data.OnlineAccountKey
import io.github.kid141252010.fantastic.data.OnlineLibraryStage
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.localization.AppText
import io.github.kid141252010.fantastic.ui.rememberLocalLibrarySources
import io.github.kid141252010.fantastic.ui.rememberOnlineLibraryCommandScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun LibraryPlaylistCreationDialog(app: FantasticApp, onLocal: () -> Unit, onDismiss: () -> Unit) {
    val runtime by app.appleRuntime.state.collectAsStateWithLifecycle()
    val providers by app.providerAccounts.summaries.collectAsStateWithLifecycle()
    val localSources = rememberLocalLibrarySources(app)
    val accounts = remember(runtime, providers) { Source.entries.mapNotNull { app.onlineLibraryAdapter(it).currentAccount() } }
    var selected by remember { mutableStateOf<OnlineAccountKey?>(null) }
    val account = selected
    if (account == null) AlertDialog(onDismissRequest = onDismiss,
        title = { Text(AppText.get(R.string.library_dialog_new_playlist)) }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (localSources.isNotEmpty()) TextButton(onClick = onLocal) { Text(AppText.get(R.string.library_local_playlist_detail)) }
                accounts.forEach { target -> TextButton(onClick = { selected = target }) {
                    Text(AppText.get(R.string.online_manage_provider_account, onlineSourceLabel(target.source), target.accountId))
                } }
            }
        }, confirmButton = { TextButton(onClick = onDismiss) { Text(AppText.get(R.string.library_cancel)) } })
    else key(account) { OnlinePlaylistCreateDialog(app, account, onDismiss) }
}

@Composable
private fun OnlinePlaylistCreateDialog(app: FantasticApp, account: OnlineAccountKey, onDismiss: () -> Unit) {
    val adapter = app.onlineLibraryAdapter(account.source)
    val scope = rememberOnlineLibraryCommandScope(account)
    val migration by app.libraryMigration.state.collectAsStateWithLifecycle()
    var name by remember { mutableStateOf("") }
    var isPrivate by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var attempted by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var outcome by remember { mutableStateOf<String?>(null) }
    val pending = migration.pending.any { it.account.sameAccount(account) }
    val current = adapter.currentAccount() == account
    AlertDialog(onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(AppText.get(R.string.library_dialog_new_playlist)) }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(AppText.get(R.string.online_manage_provider_account, onlineSourceLabel(account.source), account.accountId))
                OutlinedTextField(name, { name = it.take(200) }, enabled = !busy && !attempted && current, singleLine = true,
                    label = { Text(AppText.get(R.string.library_field_name)) })
                if (adapter.supportsPrivatePlaylistCreation) FilterChip(selected = isPrivate,
                    enabled = !busy && !attempted && current, onClick = { isPrivate = !isPrivate },
                    label = { Text(AppText.get(R.string.online_manage_private_playlist)) })
                Text(AppText.get(R.string.online_manage_create_confirm))
                if (busy) Text(AppText.get(R.string.online_manage_working))
                if (!current) Text(AppText.get(R.string.online_library_screen_account_changed), color = MaterialTheme.colorScheme.error)
                if (pending) Text(AppText.get(R.string.online_library_write_pending), color = MaterialTheme.colorScheme.error)
                if (migration.storageError) Text(AppText.get(R.string.online_library_storage_error), color = MaterialTheme.colorScheme.error)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                outcome?.let { Text(it) }
            }
        }, dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text(AppText.get(R.string.player_close)) } },
        confirmButton = {
            if (!attempted) TextButton(enabled = !busy && current && !pending && !migration.loading && !migration.storageError && name.isNotBlank(), onClick = {
                busy = true; attempted = true; error = null
                scope.launch {
                    try {
                        val result = app.libraryMigration.createPlaylist(adapter, account, name.trim(), isPrivate)
                        outcome = AppText.get(R.string.online_manage_created, result.playlist.title) + (result.refreshDiagnostic?.let {
                            "\n" + AppText.get(R.string.online_manage_refresh_failed, it)
                        } ?: "")
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) {
                        error = AppText.get(R.string.online_manage_create_not_confirmed) + "\n" +
                            onlineMigrationErrorText(failure, OnlineLibraryStage.CreatePlaylist)
                    } finally { busy = false }
                }
            }) { Text(AppText.get(R.string.library_create)) }
        })
}
