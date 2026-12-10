package io.github.kid141252010.fantastic.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.LibraryAdd
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.kid141252010.fantastic.data.OnlineAccountKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.data.OnlineMigrationWriteReport
import io.github.kid141252010.fantastic.data.OnlineLibraryStage
import io.github.kid141252010.fantastic.data.OnlineWriteTargetKind
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.localization.AppText
import io.github.kid141252010.fantastic.ui.library.OnlineWriteDialog
import io.github.kid141252010.fantastic.ui.library.OnlineWriteReportDialog
import io.github.kid141252010.fantastic.ui.library.onlineSourceLabel
import io.github.kid141252010.fantastic.ui.library.onlineMigrationErrorText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun rememberOnlineLibraryCommandScope(account: OnlineAccountKey?): CoroutineScope {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, account) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) scope.coroutineContext.cancelChildren()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            scope.coroutineContext.cancelChildren()
        }
    }
    return scope
}

/** Cloud commands stay in this foreground menu scope; local collection actions are independent. */
@Composable
internal fun OnlineLibrarySongActions(app: FantasticApp, track: Track) {
    val runtime by app.appleRuntime.state.collectAsStateWithLifecycle()
    val providers by app.providerAccounts.summaries.collectAsStateWithLifecycle()
    val migration by app.libraryMigration.state.collectAsStateWithLifecycle()
    val account = remember(track.source, runtime, providers) { app.onlineLibraryAdapter(track.source).currentAccount() }
    val scope = rememberOnlineLibraryCommandScope(account)
    var busy by remember(account, track.id) { mutableStateOf(false) }
    var chooseTarget by remember(account, track.id) { mutableStateOf(false) }
    var error by remember(account, track.id) { mutableStateOf<String?>(null) }
    var report by remember(account, track.id) { mutableStateOf<OnlineMigrationWriteReport?>(null) }
    val pending = migration.pending.any { account?.sameAccount(it.account) == true }
    val canWrite = account != null && !busy && !pending && !migration.loading && !migration.storageError
    fun write(target: OnlineWriteTargetKind) {
        val expected = account ?: return
        if (!canWrite) return
        busy = true; error = null
        scope.launch {
            try {
                report = app.libraryMigration.write(app.onlineLibraryAdapter(expected.source), expected, listOf(track), target)
                app.onlineLibrarySync.refresh(expected.source)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = onlineMigrationErrorText(failure, OnlineLibraryStage.WritePreflight) }
            finally { busy = false }
        }
    }
    SheetDivider()
    val detail = when {
        account == null -> AppText.get(R.string.online_library_song_sign_in)
        busy -> AppText.get(R.string.online_library_screen_migration_writing)
        pending -> AppText.get(R.string.online_library_write_pending)
        migration.storageError -> AppText.get(R.string.online_library_storage_error)
        else -> AppText.get(R.string.online_library_screen_signed_in_as, account.accountId)
    }
    if (track.source == Source.Apple) {
        SheetAction(AppText.get(R.string.online_library_song_add_library), Icons.Outlined.LibraryAdd, detail = detail,
            onClick = if (!canWrite) null else ({ write(OnlineWriteTargetKind.Library) }))
        SheetAction(AppText.get(R.string.online_library_song_add_favorite), Icons.Outlined.Star, detail = detail,
            onClick = if (!canWrite) null else ({ write(OnlineWriteTargetKind.Favorites) }))
    } else SheetAction(AppText.get(R.string.online_library_song_provider_target, onlineSourceLabel(track.source)),
        Icons.Outlined.LibraryAdd, detail = detail,
        onClick = if (!canWrite) null else ({ chooseTarget = true }))
    error?.let { Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
    if (chooseTarget && account != null) key(account, track.id) {
        val expected = account
        OnlineWriteDialog(app, expected, listOf(track), onDismiss = { chooseTarget = false }, onReport = { result ->
            chooseTarget = false; report = result
            if (app.onlineLibraryAdapter(expected.source).currentAccount() == expected) app.onlineLibrarySync.refresh(expected.source)
        })
    }
    report?.let { OnlineWriteReportDialog(it) { report = null } }
}
