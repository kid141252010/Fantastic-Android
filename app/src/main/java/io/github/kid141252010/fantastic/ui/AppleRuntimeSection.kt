package io.github.kid141252010.fantastic.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedCard
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.apple.runtime.AppleLoginState
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeAvailability
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeSnapshot
import io.github.kid141252010.fantastic.data.AppleOrigin
import io.github.kid141252010.fantastic.localization.AppText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.UUID

@Composable
internal fun rememberAppleSourceIdentity(app: FantasticApp, active: Boolean = true): String? {
    val origin by app.prefs.appleOriginState.collectAsStateWithLifecycle()
    val runtime by app.appleRuntime.state.collectAsStateWithLifecycle()
    val consumer = remember(app) { "ui:${UUID.randomUUID()}" }
    LaunchedEffect(origin, runtime.accountKey, runtime.login, app.prefs.baseUrl) {
        if (origin == AppleOrigin.Server ||
            (runtime.login == AppleLoginState.SignedIn && !runtime.accountKey.isNullOrBlank())
        ) app.appleRegions.start(app.prefs.baseUrl)
    }
    DisposableEffect(app.appleRuntime, origin, active, consumer) {
        if (active && origin == AppleOrigin.Device) app.appleRuntime.retainLease(consumer)
        onDispose {
            if (active && origin == AppleOrigin.Device) app.appleRuntime.releaseLease(consumer)
        }
    }
    return remember(origin, runtime, app.prefs.baseUrl) { app.apple.originCacheKey() }
}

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
    val runtime = app.appleRuntime
    val state by runtime.state.collectAsStateWithLifecycle()
    val challenge by runtime.challenge.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    // Credentials/challenge answers deliberately never use rememberSaveable or preferences.
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val authenticating = state.login == AppleLoginState.Authenticating || state.login == AppleLoginState.Challenge
    DisposableEffect(runtime) {
        runtime.retainLease("settings")
        onDispose { runtime.cancelInteractive(); runtime.releaseLease("settings") }
    }

    Md3SectionHeader(AppText.get(R.string.settings_apple_runtime))
    Text(AppText.get(R.string.settings_apple_runtime_summary),
        Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    OutlinedCard(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp)) {
        Column(Modifier.padding(12.dp)) {
            Text(runtimeStateLabel(state), style = MaterialTheme.typography.bodyLarge)
            Text(AppText.get(when (state.login) {
                AppleLoginState.SignedIn -> R.string.settings_apple_runtime_signed_in
                AppleLoginState.Authenticating -> R.string.settings_apple_runtime_authenticating
                AppleLoginState.Challenge -> R.string.settings_apple_runtime_challenge
                AppleLoginState.Invalidating -> R.string.settings_apple_runtime_invalidating
                else -> R.string.settings_apple_runtime_signed_out
            }), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            state.displayName?.let { Text(it) }
            state.accountKey?.let {
                Text(AppText.get(R.string.settings_apple_runtime_account_key, it), style = MaterialTheme.typography.bodySmall)
            }
            state.diagnostic?.let {
                Text(AppText.get(R.string.settings_apple_runtime_diagnostic, it),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            if (failed) Text(AppText.get(R.string.settings_apple_runtime_action_failed), color = MaterialTheme.colorScheme.error)
            if (state.login != AppleLoginState.SignedIn && !authenticating) {
                OutlinedTextField(value = username, onValueChange = { username = it },
                    modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                    label = { Text(AppText.get(R.string.settings_apple_runtime_username)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email))
                OutlinedTextField(value = password, onValueChange = { password = it },
                    modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                    label = { Text(AppText.get(R.string.settings_apple_runtime_password)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                TextButton(enabled = !busy && state.availability == AppleRuntimeAvailability.Ready &&
                    username.isNotBlank() && password.isNotEmpty(), onClick = {
                    val name = username.trim()
                    val secret = password
                    username = ""
                    password = ""
                    busy = true
                    failed = false
                    scope.launch {
                        try { runtime.login(name, secret) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { failed = true }
                        finally { busy = false }
                    }
                }) { Text(AppText.get(R.string.settings_apple_runtime_login)) }
            }
            if (authenticating || busy) {
                TextButton(onClick = { scope.launch {
                    try { runtime.cancelLogin() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { failed = true }
                } }) { Text(AppText.get(R.string.settings_apple_runtime_cancel)) }
            }
            if (state.login == AppleLoginState.SignedIn) {
                TextButton(enabled = !busy, onClick = {
                    busy = true
                    failed = false
                    scope.launch {
                        try { runtime.logoutAccount() }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { failed = true }
                        finally { busy = false }
                    }
                }) { Text(AppText.get(R.string.settings_apple_runtime_logout)) }
            }
            TextButton(enabled = !busy && !authenticating, onClick = runtime::probe) {
                Text(AppText.get(R.string.settings_apple_runtime_check))
            }
        }
    }
    challenge?.let { pending ->
        var response by remember(pending.id) { mutableStateOf("") }
        var answering by remember(pending.id) { mutableStateOf(false) }
        fun answer(value: String) {
            answering = true
            response = ""
            scope.launch {
                try { if (!runtime.answerChallenge(pending.id, value)) failed = true }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { failed = true }
                finally { answering = false }
            }
        }
        fun cancel() {
            response = ""
            scope.launch {
                try { runtime.cancelLogin() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { failed = true }
            }
        }
        AlertDialog(onDismissRequest = { cancel() },
            title = { Text(pending.title.ifBlank { AppText.get(R.string.settings_apple_runtime_challenge) }) },
            text = { Column {
                Text(pending.message)
                if (pending.choices.isEmpty()) OutlinedTextField(value = response, onValueChange = { response = it },
                    singleLine = true, enabled = !answering,
                    label = { Text(AppText.get(R.string.settings_apple_runtime_response)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            } },
            confirmButton = { Column {
                if (pending.choices.isEmpty()) {
                    TextButton(enabled = !answering && response.isNotBlank(), onClick = { answer(response) }) {
                        Text(AppText.get(R.string.settings_apple_runtime_submit))
                    }
                } else pending.choices.forEachIndexed { index, choice ->
                    TextButton(enabled = !answering, onClick = { answer(index.toString()) }) { Text(choice) }
                }
            } },
            dismissButton = { TextButton(onClick = { cancel() }) { Text(AppText.get(R.string.settings_apple_runtime_cancel)) } })
    }
}

private fun runtimeStateLabel(state: AppleRuntimeSnapshot): String = AppText.get(when (state.availability) {
    AppleRuntimeAvailability.Unsupported -> R.string.settings_apple_runtime_unsupported
    AppleRuntimeAvailability.Starting -> R.string.settings_apple_runtime_starting
    AppleRuntimeAvailability.Ready -> R.string.settings_apple_runtime_ready
    AppleRuntimeAvailability.Disconnected -> R.string.settings_apple_runtime_disconnected
    AppleRuntimeAvailability.Failed -> R.string.settings_apple_runtime_failed
})
