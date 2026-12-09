package io.github.kid141252010.fantastic.ui.settings

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.localization.AppText
import io.github.kid141252010.fantastic.ui.library.LibraryMigrationScreen
import io.github.kid141252010.fantastic.ui.library.OnlineLibraryScreen

@Composable
internal fun OnlineLibrarySettingsSection(app: FantasticApp) {
    var page by rememberSaveable { mutableStateOf("") }
    TextButton(onClick = { page = "sync" }) { Text(AppText.get(R.string.online_library_settings_sync)) }
    TextButton(onClick = { page = "migration" }) { Text(AppText.get(R.string.online_library_screen_migration)) }
    if (page.isNotEmpty()) Dialog(onDismissRequest = { page = "" }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        if (page == "sync") OnlineLibraryScreen(app, onBack = { page = "" })
        else LibraryMigrationScreen(app, onBack = { page = "" })
    }
}
