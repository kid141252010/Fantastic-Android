package io.github.kid141252010.fantastic.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.BuildConfig
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.apple.runtime.AppleLoginState
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeAvailability
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeSnapshot
import io.github.kid141252010.fantastic.data.SourceStatus
import io.github.kid141252010.fantastic.localization.AppText
import kotlinx.coroutines.CancellationException
import java.util.Locale

internal class AppleAccountRegionState {
    var country by mutableStateOf<String?>(null)
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var request by mutableIntStateOf(0)
        private set

    fun retry() { request++ }
}

/** Resolve the account default from its transport; a saved manual choice never becomes that default. */
@Composable
internal fun rememberAppleAccountRegion(
    app: FantasticApp,
    account: AppleRuntimeSnapshot,
    active: Boolean = true,
): AppleAccountRegionState {
    val result = remember(app, account) { AppleAccountRegionState() }
    LaunchedEffect(result, active, result.request) {
        if (!active) return@LaunchedEffect
        if (account.login != AppleLoginState.SignedIn || account.availability != AppleRuntimeAvailability.Ready) {
            result.error = AppText.get(R.string.settings_apple_region_sign_in)
            return@LaunchedEffect
        }
        result.loading = true
        result.error = null
        try {
            result.country = app.apple.accountSearchStorefront()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            result.country = null
            result.error = if (BuildConfig.DEBUG) error.message else null
            if (result.error == null) result.error = AppText.get(R.string.settings_apple_region_account_unavailable)
        } finally {
            result.loading = false
        }
    }
    return result
}

@Composable
internal fun appleRegionName(country: String): String {
    val locale = LocalConfiguration.current.locales[0]
    return Locale("", country.uppercase(Locale.ROOT)).getDisplayCountry(locale)
}

@Composable
internal fun AppleRegionPicker(app: FantasticApp, accountCountry: String?, onDismiss: () -> Unit) {
    val override by app.prefs.appleSearchRegionOverrideState.collectAsStateWithLifecycle()
    val server = app.prefs.baseUrl
    var countries by remember(server) { mutableStateOf<List<String>>(emptyList()) }
    var loading by remember(server) { mutableStateOf(true) }
    var failed by remember(server) { mutableStateOf(false) }
    var request by remember(server) { mutableIntStateOf(0) }
    LaunchedEffect(server, request) {
        loading = true
        failed = false
        try {
            val status = SourceStatus.wrapper(app.api.client, server)
            if (status.serverReachable && status.httpCode in 200..299) countries = status.regions
            else failed = true
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            failed = true
        } finally {
            loading = false
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(AppText.get(R.string.settings_apple_region)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(AppText.get(R.string.settings_apple_region_summary), style = MaterialTheme.typography.bodySmall)
                RegionChoice(
                    title = AppText.get(R.string.settings_apple_region_follow),
                    summary = accountCountry?.let { AppText.get(R.string.settings_apple_region_account, appleRegionName(it)) },
                    selected = override == null,
                ) {
                    app.prefs.appleSearchRegionOverride = null
                    onDismiss()
                }
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (failed || !loading && countries.isEmpty()) {
                    Text(AppText.get(R.string.settings_apple_region_list_unavailable), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { request++ }) { Text(AppText.get(R.string.catalog_retry)) }
                }
                LazyColumn {
                    items(countries, key = { it }) { country ->
                        RegionChoice(appleRegionName(country), country.uppercase(Locale.ROOT), override == country) {
                            app.prefs.appleSearchRegionOverride = country
                            onDismiss()
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(AppText.get(R.string.settings_apple_runtime_cancel)) }
        },
    )
}

@Composable
private fun RegionChoice(title: String, summary: String?, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onClick).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, onClick = null)
        Column {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            summary?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}
