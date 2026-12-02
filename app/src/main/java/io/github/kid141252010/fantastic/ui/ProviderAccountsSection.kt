package io.github.kid141252010.fantastic.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.data.MembershipState
import io.github.kid141252010.fantastic.data.MusicProvider
import io.github.kid141252010.fantastic.data.ProviderAccountSummary
import io.github.kid141252010.fantastic.data.ProviderLoginException
import io.github.kid141252010.fantastic.data.PlaybackDebugDiagnostics
import io.github.kid141252010.fantastic.data.ProviderLoginFailure
import io.github.kid141252010.fantastic.data.ProviderPhoneChallenge
import io.github.kid141252010.fantastic.data.ProviderSmsAccountClient
import io.github.kid141252010.fantastic.data.ProviderQrAccountClient
import io.github.kid141252010.fantastic.data.ProviderWebAccountClient
import io.github.kid141252010.fantastic.data.ProviderWebLoginChallenge
import io.github.kid141252010.fantastic.data.ProviderWebLoginMode
import io.github.kid141252010.fantastic.data.ProviderLoginPoll
import io.github.kid141252010.fantastic.data.ProviderQrChallenge
import io.github.kid141252010.fantastic.localization.AppText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ProviderAccountsSection(app: FantasticApp) {
    val summaries by app.providerAccounts.summaries.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxWidth()) {
        Md3SectionHeader(AppText.get(R.string.settings_provider_accounts))
        MusicProvider.entries.forEach { ProviderAccountRow(app, it, summaries[it]) }
        Text(AppText.get(R.string.settings_provider_account_notice), Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ProviderAccountRow(app: FantasticApp, provider: MusicProvider, summary: ProviderAccountSummary?) {
    val client = app.providerClient(provider)
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var challenge by remember { mutableStateOf<ProviderQrChallenge?>(null) }
    var busy by remember { mutableStateOf(false) }
    var scanned by remember { mutableStateOf(false) }
    var image by remember { mutableStateOf<ImageBitmap?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var phoneDialog by remember { mutableStateOf(false) }
    var webLoginMode by remember { mutableStateOf<ProviderWebLoginMode?>(null) }

    LaunchedEffect(summary?.sessionId, refresh) {
        if (summary != null) { phoneDialog = false; webLoginMode = null }
        val current = summary ?: return@LaunchedEffect
        try {
            withContext(Dispatchers.IO) { client.refreshMembership(current.accountId) }
            error = null
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (_: Exception) { error = AppText.get(R.string.provider_membership_failed) }
    }
    LaunchedEffect(challenge?.id) {
        val current = challenge ?: return@LaunchedEffect
        val qrClient = client as ProviderQrAccountClient
        scanned = false
        image = null
        try {
            image = withContext(Dispatchers.Default) { qrImage(current) }
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (challenge?.id == current.id) {
                    delay(2_000L)
                    when (withContext(Dispatchers.IO) { qrClient.pollLogin(current.id) }) {
                        ProviderLoginPoll.Waiting -> Unit
                        ProviderLoginPoll.Scanned -> scanned = true
                        ProviderLoginPoll.Expired -> {
                            error = AppText.get(R.string.settings_provider_login_expired)
                            challenge = null
                        }
                        is ProviderLoginPoll.Complete -> { error = null; challenge = null }
                    }
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (failure: Exception) {
            error = providerLoginError(failure)
            challenge = null
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { qrClient.cancelLogin(current.id) }
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(provider.label(), style = MaterialTheme.typography.bodyLarge)
                Text(summary?.let { AppText.get(R.string.settings_provider_signed_in, it.displayName) }
                    ?: AppText.get(R.string.settings_provider_signed_out),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                if (summary != null) Text(AppText.get(when (summary.membership) {
                    MembershipState.Active -> R.string.provider_membership_active
                    MembershipState.Inactive -> R.string.provider_membership_inactive
                    MembershipState.Unknown -> R.string.settings_provider_membership_unknown
                }), style = MaterialTheme.typography.bodySmall)
            }
            Button(enabled = !busy && challenge == null && !phoneDialog && webLoginMode == null, onClick = {
                busy = true
                error = null
                scope.launch {
                    try {
                        if (summary == null) when (client) {
                            is ProviderWebAccountClient -> webLoginMode = ProviderWebLoginMode.Qr
                            is ProviderQrAccountClient -> challenge = withContext(Dispatchers.IO) { client.beginLogin() }
                            else -> throw IllegalStateException("Unsupported provider sign-in capability")
                        } else withContext(Dispatchers.IO) { app.providerAccounts.clear(provider) }
                    } catch (cancelled: CancellationException) { throw cancelled
                    } catch (failure: Exception) { error = providerLoginError(failure)
                    } finally { busy = false }
                }
            }) {
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Text(AppText.get(if (summary == null) R.string.settings_provider_sign_in else R.string.settings_provider_sign_out))
            }
        }
        if (summary == null) TextButton(enabled = !busy && challenge == null && webLoginMode == null, onClick = {
            error = null
            if (client is ProviderWebAccountClient) webLoginMode = ProviderWebLoginMode.Phone else phoneDialog = true
        }) { Text(AppText.get(R.string.provider_use_phone)) }
        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            if (summary != null) TextButton(onClick = { refresh++ }) { Text(AppText.get(R.string.provider_refresh)) }
        }
    }
    if (phoneDialog && summary == null && client is ProviderSmsAccountClient) {
        ProviderPhoneLoginDialog(client, onDismiss = { phoneDialog = false })
    }
    if (summary == null && client is ProviderWebAccountClient) webLoginMode?.let { mode ->
        ProviderWebLoginDialog(client, mode, onDismiss = { webLoginMode = null })
    }
    if (challenge != null) AlertDialog(
        onDismissRequest = { challenge = null },
        title = { Text(provider.label()) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                image?.let {
                    Image(it, AppText.get(R.string.settings_provider_qr), Modifier.size(220.dp).background(Color.White))
                } ?: CircularProgressIndicator()
                Text(AppText.get(if (scanned) R.string.provider_login_scanned
                    else if (provider == MusicProvider.QQ) R.string.provider_scan_qq else R.string.settings_provider_scan_qr))
            }
        },
        confirmButton = { TextButton(onClick = { challenge = null }) { Text(AppText.get(R.string.provider_cancel)) } },
    )
}

@Composable
private fun ProviderPhoneLoginDialog(client: ProviderSmsAccountClient, onDismiss: () -> Unit) {
    val provider = client.provider
    val scope = rememberCoroutineScope()
    // Deliberately not saveable: phone numbers, codes and challenges stay only in memory.
    var phone by remember { mutableStateOf("") }
    var countryCode by remember { mutableStateOf("86") }
    var code by remember { mutableStateOf("") }
    var challenge by remember { mutableStateOf<ProviderPhoneChallenge?>(null) }
    var verification by remember { mutableStateOf<ProviderWebLoginChallenge?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var resendDeadline by remember { mutableStateOf(0L) }
    var remaining by remember { mutableIntStateOf(0) }

    LaunchedEffect(resendDeadline) {
        do {
            remaining = ((resendDeadline - SystemClock.elapsedRealtime() + 999L) / 1_000L).toInt().coerceAtLeast(0)
            if (remaining > 0) delay(1_000L)
        } while (remaining > 0)
    }
    val pendingId = challenge?.id ?: verification?.id
    LaunchedEffect(pendingId) {
        val currentId = pendingId ?: return@LaunchedEffect
        try { awaitCancellation()
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { client.cancelPhoneLogin(currentId) }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(provider.label()) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(AppText.get(R.string.provider_phone_notice), style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(countryCode, { value ->
                        if (value.length <= 4 && value.all { it in '0'..'9' }) countryCode = value
                    }, Modifier.weight(0.3f), enabled = !busy && challenge == null,
                        label = { Text(AppText.get(R.string.provider_country_code)) }, prefix = { Text("+") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone), singleLine = true)
                    OutlinedTextField(phone, { value ->
                        if (value.length <= 18 && value.all { it in '0'..'9' }) phone = value
                    }, Modifier.weight(0.7f), enabled = !busy && challenge == null,
                        label = { Text(AppText.get(R.string.provider_phone_number)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone), singleLine = true)
                }
                OutlinedTextField(code, { value ->
                    if (value.length <= 12 && value.all { it in '0'..'9' }) code = value
                }, Modifier.fillMaxWidth(), enabled = !busy && challenge != null,
                    label = { Text(AppText.get(R.string.provider_sms_code)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    visualTransformation = PasswordVisualTransformation(), singleLine = true)
                TextButton(enabled = !busy && remaining == 0 && phone.length >= 5 && countryCode.isNotBlank(), onClick = {
                    busy = true
                    error = null
                    code = ""
                    scope.launch {
                        try {
                            val previous = challenge
                            challenge = null
                            val current = withContext(Dispatchers.IO) {
                                previous?.let { client.cancelPhoneLogin(it.id) }
                                client.beginPhoneLogin(phone, countryCode)
                            }
                            challenge = current
                            resendDeadline = SystemClock.elapsedRealtime() + current.resendAfterSeconds.coerceAtLeast(1) * 1_000L
                        } catch (cancelled: CancellationException) { throw cancelled
                        } catch (failure: Exception) {
                            error = providerLoginError(failure)
                            verification = (failure as? ProviderLoginException)?.verification
                        } finally { busy = false }
                    }
                }) {
                    Text(if (remaining > 0) AppText.get(R.string.provider_sms_countdown, remaining)
                        else AppText.get(R.string.provider_send_sms))
                }
                if (challenge != null) TextButton(enabled = !busy, onClick = {
                    challenge = null
                    code = ""
                    error = null
                }) { Text(AppText.get(R.string.provider_change_phone)) }
                if (busy) CircularProgressIndicator(Modifier.size(24.dp))
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && challenge != null && code.isNotBlank(), onClick = {
                val current = challenge ?: return@TextButton
                busy = true
                error = null
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { client.completePhoneLogin(current.id, code) }
                        onDismiss()
                    } catch (cancelled: CancellationException) { throw cancelled
                    } catch (failure: Exception) { error = providerLoginError(failure)
                    } finally { busy = false }
                }
            }) { Text(AppText.get(R.string.provider_verify_phone)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(AppText.get(R.string.provider_cancel)) } },
    )
    verification?.let { current ->
        ProviderOfficialLoginDialog(current, busy, error,
            completeLabel = AppText.get(R.string.provider_web_retry_sms),
            onComplete = {
                busy = true
                error = null
                scope.launch {
                    try {
                        val resumed = withContext(Dispatchers.IO) { client.resumePhoneLogin(current.id) }
                        challenge = resumed
                        verification = null
                        resendDeadline = SystemClock.elapsedRealtime() + resumed.resendAfterSeconds.coerceAtLeast(1) * 1_000L
                    } catch (cancelled: CancellationException) { throw cancelled
                    } catch (failure: Exception) {
                        error = providerLoginError(failure)
                        verification = (failure as? ProviderLoginException)?.verification
                    } finally { busy = false }
                }
            },
            onDismiss = { verification = null; challenge = null; code = "" },
        )
    }
}

internal fun providerLoginError(error: Exception): String {
    val failure = error as? ProviderLoginException
        ?: return AppText.get(R.string.provider_login_local_error, error.javaClass.simpleName)
    PlaybackDebugDiagnostics.login(
        provider = failure.provider.storageKey,
        stage = failure.step,
        failure = failure.failure.name,
        httpStatus = failure.httpStatus,
        businessCode = failure.businessCode,
        transport = failure.networkIssue?.name,
    )
    val reason = if (failure.failure == ProviderLoginFailure.VerificationRequired &&
        failure.verification == null && failure.verificationHost != null
    ) AppText.get(R.string.provider_login_verification_unavailable, failure.verificationHost) else AppText.get(when (failure.failure) {
        ProviderLoginFailure.Network -> R.string.provider_login_network_error
        ProviderLoginFailure.Http -> R.string.provider_login_http_error
        ProviderLoginFailure.Protocol -> R.string.provider_login_protocol_error
        ProviderLoginFailure.Rejected -> R.string.provider_login_rejected
        ProviderLoginFailure.VerificationRequired -> R.string.provider_login_verification_required
        ProviderLoginFailure.Expired -> R.string.provider_login_challenge_expired
        ProviderLoginFailure.InvalidInput -> R.string.provider_login_invalid_input
    })
    return buildString {
        append(reason).append("\n").append(failure.step)
        failure.httpStatus?.let { append(" · HTTP ").append(it) }
        failure.businessCode?.let { append(" · code ").append(it) }
    }
}


private fun qrImage(challenge: ProviderQrChallenge): ImageBitmap {
    challenge.imageBytes?.let { bytes ->
        return (BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("Invalid QR image")).asImageBitmap()
    }
    require(challenge.qrContent.isNotBlank())
    val matrix = QRCodeWriter().encode(challenge.qrContent, BarcodeFormat.QR_CODE, 660, 660,
        mapOf(EncodeHintType.MARGIN to 4, EncodeHintType.CHARACTER_SET to "UTF-8"))
    val pixels = IntArray(matrix.width * matrix.height)
    for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
        pixels[y * matrix.width + x] = if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    }
    return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888).asImageBitmap()
}

internal fun MusicProvider.label(): String = AppText.get(when (this) {
    MusicProvider.QQ -> R.string.settings_provider_qq
    MusicProvider.Netease -> R.string.settings_provider_netease
})
