package io.github.kid141252010.fantastic.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.apple.runtime.AppleLoginState
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeAvailability
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeSnapshot
import io.github.kid141252010.fantastic.data.AppleOrigin
import io.github.kid141252010.fantastic.localization.AppText

@Composable
internal fun AppleSourcePreference(origin: AppleOrigin, onChange: (AppleOrigin) -> Unit) {
    Md3SectionHeader(AppText.get(R.string.settings_apple_source))
    Text(
        AppText.get(R.string.settings_apple_source_summary),
        Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
        color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
        style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
    )
    AppleOrigin.entries.forEach { option ->
        Row(
            Modifier.fillMaxWidth().clickable { onChange(option) }.padding(horizontal = 12.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = origin == option, onClick = { onChange(option) })
            Column(Modifier.padding(start = 4.dp)) {
                Text(AppText.get(if (option == AppleOrigin.Server) R.string.settings_apple_source_server else R.string.settings_apple_source_device))
                Text(
                    AppText.get(if (option == AppleOrigin.Server) R.string.settings_apple_source_server_summary else R.string.settings_apple_source_device_summary),
                    color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
internal fun AppleRuntimeSection(app: FantasticApp) {
    val state by app.appleRuntime.state.collectAsStateWithLifecycle()
    Md3SectionHeader(AppText.get(R.string.settings_apple_runtime))
    Text(
        AppText.get(R.string.settings_apple_runtime_summary),
        Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
        color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
        style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
    )
    OutlinedCard(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp)) {
        Column(Modifier.padding(12.dp)) {
            Text(runtimeStateLabel(state), style = androidx.compose.material3.MaterialTheme.typography.bodyLarge)
            Text(
                when (state.login) {
                    AppleLoginState.SignedIn -> AppText.get(R.string.settings_apple_runtime_signed_in)
                    else -> AppText.get(R.string.settings_apple_runtime_signed_out)
                },
                color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
            )
            state.diagnostic?.let {
                Text(
                    AppText.get(R.string.settings_apple_runtime_diagnostic, it),
                    color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                )
            }
            TextButton(onClick = app.appleRuntime::probe) {
                Text(AppText.get(R.string.settings_apple_runtime_check))
            }
        }
    }
}

private fun runtimeStateLabel(state: AppleRuntimeSnapshot): String = AppText.get(when (state.availability) {
    AppleRuntimeAvailability.Unsupported -> R.string.settings_apple_runtime_unsupported
    AppleRuntimeAvailability.Starting -> R.string.settings_apple_runtime_starting
    AppleRuntimeAvailability.Ready -> R.string.settings_apple_runtime_ready
    AppleRuntimeAvailability.Disconnected -> R.string.settings_apple_runtime_disconnected
    AppleRuntimeAvailability.Failed -> R.string.settings_apple_runtime_failed
})
