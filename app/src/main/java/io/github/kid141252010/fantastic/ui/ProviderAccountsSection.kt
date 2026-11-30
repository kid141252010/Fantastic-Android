package io.github.kid141252010.fantastic.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import io.github.kid141252010.fantastic.data.ProviderLoginPoll
import io.github.kid141252010.fantastic.data.ProviderQrChallenge
import io.github.kid141252010.fantastic.localization.AppText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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

    LaunchedEffect(summary?.sessionId, refresh) {
        val current = summary ?: return@LaunchedEffect
        try {
            withContext(Dispatchers.IO) { client.refreshMembership(current.accountId) }
            error = null
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (_: Exception) { error = AppText.get(R.string.provider_membership_failed) }
    }
    LaunchedEffect(challenge?.id) {
        val current = challenge ?: return@LaunchedEffect
        scanned = false
        image = null
        try {
            image = withContext(Dispatchers.Default) { qrImage(current) }
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (challenge?.id == current.id) {
                    delay(2_000L)
                    when (withContext(Dispatchers.IO) { client.pollLogin(current.id) }) {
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
        } catch (_: Exception) {
            error = AppText.get(R.string.settings_provider_login_failed)
            challenge = null
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { client.cancelLogin(current.id) }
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
            Button(enabled = !busy && challenge == null, onClick = {
                busy = true
                error = null
                scope.launch {
                    try {
                        if (summary == null) challenge = withContext(Dispatchers.IO) { client.beginLogin() }
                        else withContext(Dispatchers.IO) { app.providerAccounts.clear(provider) }
                    } catch (cancelled: CancellationException) { throw cancelled
                    } catch (_: Exception) { error = AppText.get(R.string.settings_provider_login_failed)
                    } finally { busy = false }
                }
            }) {
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Text(AppText.get(if (summary == null) R.string.settings_provider_sign_in else R.string.settings_provider_sign_out))
            }
        }
        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            if (summary != null) TextButton(onClick = { refresh++ }) { Text(AppText.get(R.string.provider_refresh)) }
        }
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
