package io.github.kid141252010.fantastic.ui

import android.annotation.SuppressLint
import android.net.Uri
import android.net.http.SslError
import android.webkit.ConsoleMessage
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.github.kid141252010.fantastic.data.PlaybackDebugDiagnostics
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.data.ProviderLoginException
import io.github.kid141252010.fantastic.data.ProviderLoginFailure
import io.github.kid141252010.fantastic.data.ProviderWebAccountClient
import io.github.kid141252010.fantastic.data.ProviderWebLoginChallenge
import io.github.kid141252010.fantastic.data.ProviderWebLoginMode
import io.github.kid141252010.fantastic.localization.AppText
import java.io.ByteArrayInputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ProviderWebLoginDialog(client: ProviderWebAccountClient, mode: ProviderWebLoginMode, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var challenge by remember(client, mode) { mutableStateOf<ProviderWebLoginChallenge?>(null) }
    var error by remember(client, mode) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(client, mode) {
        var active: ProviderWebLoginChallenge? = null
        try {
            val current = client.beginWebLogin(mode)
            active = current
            challenge = current
            awaitCancellation()
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (failure: Exception) { error = providerLoginError(failure)
        } finally {
            active?.let { current ->
                withContext(NonCancellable + Dispatchers.IO) { client.cancelWebLogin(current.id) }
            }
        }
    }
    val current = challenge
    if (current == null) {
        AlertDialog(onDismissRequest = onDismiss, title = { Text(client.provider.label()) },
            text = { error?.let { Text(it) } ?: CircularProgressIndicator() },
            confirmButton = { TextButton(onClick = onDismiss) { Text(AppText.get(R.string.provider_cancel)) } })
    } else {
        ProviderOfficialLoginDialog(current, busy, error,
            completeLabel = AppText.get(R.string.provider_web_finish),
            onComplete = { cookies ->
                busy = true
                error = null
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { client.completeWebLogin(current.id, cookies) }
                        onDismiss()
                    } catch (cancelled: CancellationException) { throw cancelled
                    } catch (failure: Exception) { error = providerLoginError(failure)
                    } finally { busy = false }
                }
            },
            onDismiss = onDismiss,
        )
    }
}

private const val LOGIN_PROFILE_PREFIX = "fantastic-provider-login-"
private val BLOCKED_RESOURCE_BODY = ByteArray(0)
private var staleProfilesRemoved = false
private val WEB_PLATFORM = Regex("\\([^)]*\\)")

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun ProviderOfficialLoginDialog(
    page: ProviderWebLoginChallenge,
    busy: Boolean,
    error: String?,
    completeLabel: String,
    onComplete: (Map<String, String>) -> Unit,
    onDismiss: () -> Unit,
) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
        AlertDialog(onDismissRequest = onDismiss, title = { Text(page.provider.label()) },
            text = { Text(AppText.get(R.string.provider_web_update_required)) },
            confirmButton = { TextButton(onClick = onDismiss) { Text(AppText.get(R.string.provider_cancel)) } })
        return
    }
    val profileName = remember(page.id, page.url) { LOGIN_PROFILE_PREFIX + UUID.randomUUID() }
    val profile = remember(profileName) {
        val profiles = ProfileStore.getInstance()
        // An interrupted process cannot run onRelease. Remove only our abandoned login profiles.
        if (!staleProfilesRemoved) {
            for (name in profiles.allProfileNames) {
                if (name.startsWith(LOGIN_PROFILE_PREFIX)) profiles.deleteProfile(name)
            }
            staleProfilesRemoved = true
        }
        profiles.getOrCreateProfile(profileName)
    }
    var webView by remember(profileName) { mutableStateOf<WebView?>(null) }
    var loading by remember(profileName) { mutableStateOf(true) }
    var pageError by remember(profileName) { mutableStateOf<String?>(null) }
    var currentHost by remember(profileName) { mutableStateOf(Uri.parse(page.url).host.orEmpty()) }
    var progressBucket by remember(profileName) { mutableStateOf(-1) }
    val allowedResources = remember(page) { page.resourceHosts + page.navigationHosts }

    fun allowed(url: Uri, mainFrame: Boolean): Boolean {
        if (!mainFrame && (url.scheme == "about" || url.scheme == "data" || url.scheme == "blob")) return true
        val port = url.port
        return url.scheme == "https" && (port == -1 || port == 443) && url.userInfo == null &&
            url.host in if (mainFrame) page.navigationHosts else allowedResources
    }
    fun failed(failure: ProviderLoginFailure, status: Int? = null) {
        loading = false
        pageError = providerLoginError(ProviderLoginException(page.provider, "web.load", failure, httpStatus = status))
    }

    fun recordWeb(
        event: String,
        url: Uri,
        mainFrame: Boolean? = null,
        method: String? = null,
        httpStatus: Int? = null,
        errorCode: Int? = null,
        progress: Int? = null,
    ) {
        PlaybackDebugDiagnostics.web(
            provider = page.provider.name, event = event, host = url.host, scheme = url.scheme, port = url.port,
            mainFrame = mainFrame, method = method, httpStatus = httpStatus, errorCode = errorCode, progress = progress,
        )
    }

    fun captchaRelated(url: Uri): Boolean = url.host?.let {
        it.contains("captcha", ignoreCase = true) || it.endsWith(".qcloud.com", ignoreCase = true)
    } == true
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth().fillMaxHeight(0.95f), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(page.provider.label(), style = MaterialTheme.typography.titleLarge)
                    TextButton(enabled = webView?.canGoBack() == true && !busy,
                        onClick = { webView?.goBack() }) { Text(AppText.get(R.string.provider_web_back)) }
                }
                Text(AppText.get(if (page.desktopMode) R.string.provider_web_qr_notice else R.string.provider_web_notice),
                    style = MaterialTheme.typography.bodySmall)
                Text(currentHost, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (allowed(Uri.parse(page.url), true)) {
                    key(profileName) {
                        AndroidView(
                            modifier = Modifier.fillMaxWidth().weight(1f),
                            factory = { context ->
                                WebView(context).apply {
                                    WebViewCompat.setProfile(this, profileName)
                                    webView = this
                                    profile.cookieManager.setAcceptCookie(true)
                                    // The official identity provider uses a cross-site HTTPS iframe.
                                    profile.cookieManager.setAcceptThirdPartyCookies(this, true)
                                    settings.javaScriptEnabled = true
                                    settings.domStorageEnabled = true
                                    settings.allowFileAccess = false
                                    settings.allowContentAccess = false
                                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                    settings.javaScriptCanOpenWindowsAutomatically = false
                                    settings.setSupportMultipleWindows(false)
                                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                                    if (page.desktopMode) {
                                        // Request desktop presentation without claiming an official native-device identity.
                                        // Keep the actual installed WebView engine version for the provider's own SDK.
                                        settings.userAgentString = WEB_PLATFORM.replaceFirst(settings.userAgentString, "(Desktop)")
                                            .replace(" Mobile", "").replace(" Version/4.0", "")
                                        settings.useWideViewPort = true
                                        settings.loadWithOverviewMode = true
                                        settings.builtInZoomControls = true
                                        settings.displayZoomControls = false
                                    }
                                    settings.saveFormData = false
                                    webChromeClient = object : WebChromeClient() {
                                        override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                                            if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                                                recordWeb("console-error", Uri.parse(message.sourceId()))
                                            }
                                            return true
                                        }

                                        override fun onProgressChanged(view: WebView, newProgress: Int) {
                                            val bucket = (newProgress / 25) * 25
                                            if (bucket != progressBucket) {
                                                progressBucket = bucket
                                                recordWeb("progress", Uri.parse(view.url.orEmpty()), mainFrame = true, progress = bucket)
                                            }
                                        }
                                    }
                                    webViewClient = object : WebViewClient() {
                                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                            if (request.url.scheme != "https" && request.url.scheme != "http") {
                                                recordWeb("blocked-navigation", request.url, request.isForMainFrame, request.method)
                                                return true
                                            }
                                            val blocked = !allowed(request.url, request.isForMainFrame)
                                            if (request.isForMainFrame || captchaRelated(request.url)) {
                                                recordWeb(if (blocked) "blocked-navigation" else "navigation", request.url,
                                                    request.isForMainFrame, request.method)
                                            }
                                            if (blocked && request.isForMainFrame) failed(ProviderLoginFailure.Protocol)
                                            return blocked
                                        }

                                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                                            val permitted = allowed(request.url, request.isForMainFrame)
                                            if (!permitted || captchaRelated(request.url)) {
                                                recordWeb(if (permitted) "captcha-resource" else "blocked-resource", request.url,
                                                    request.isForMainFrame, request.method)
                                            }
                                            if (permitted) return null
                                            return WebResourceResponse("text/plain", "UTF-8", 403, "Blocked",
                                                emptyMap(), ByteArrayInputStream(BLOCKED_RESOURCE_BODY))
                                        }

                                        override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                                            val uri = Uri.parse(url)
                                            loading = true
                                            currentHost = uri.host.orEmpty()
                                            pageError = null
                                            progressBucket = -1
                                            recordWeb("page-start", uri, mainFrame = true)
                                        }

                                        override fun onPageFinished(view: WebView, url: String) {
                                            loading = false
                                            recordWeb("page-finish", Uri.parse(url), mainFrame = true)
                                        }

                                        override fun onReceivedError(view: WebView, request: WebResourceRequest, failure: WebResourceError) {
                                            if (request.isForMainFrame || captchaRelated(request.url)) {
                                                recordWeb("load-error", request.url, request.isForMainFrame, request.method,
                                                    errorCode = failure.errorCode)
                                            }
                                            if (request.isForMainFrame) failed(ProviderLoginFailure.Network)
                                        }

                                        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                                            if (response.statusCode >= 400 || request.isForMainFrame || captchaRelated(request.url)) {
                                                recordWeb("http-error", request.url, request.isForMainFrame, request.method,
                                                    httpStatus = response.statusCode)
                                            }
                                            if (request.isForMainFrame) failed(ProviderLoginFailure.Http, response.statusCode)
                                        }

                                        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, failure: SslError) {
                                            handler.cancel()
                                            recordWeb("ssl-error", Uri.parse(failure.url), mainFrame = true, errorCode = failure.primaryError)
                                            failed(ProviderLoginFailure.Network)
                                        }
                                    }
                                    loadUrl(page.url)
                                }
                            },
                            onRelease = { view ->
                                webView = null
                                view.stopLoading()
                                view.clearHistory()
                                view.clearCache(true)
                                view.destroy()
                                profile.cookieManager.removeAllCookies {
                                    profile.webStorage.deleteAllData()
                                    profile.cookieManager.flush()
                                    ProfileStore.getInstance().deleteProfile(profileName)
                                }
                            },
                        )
                    }
                } else {
                    Text(AppText.get(R.string.provider_login_protocol_error), color = MaterialTheme.colorScheme.error)
                }
                if (loading || busy) CircularProgressIndicator()
                (error ?: pageError)?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = onDismiss) { Text(AppText.get(R.string.provider_cancel)) }
                    Button(enabled = webView != null && !loading && !busy && pageError == null, onClick = {
                        val cookies = LinkedHashMap<String, String>()
                        for (origin in page.cookieOrigins) {
                            if (!allowed(Uri.parse(origin), false)) {
                                failed(ProviderLoginFailure.Protocol)
                                return@Button
                            }
                            profile.cookieManager.getCookie(origin)?.let { cookies[origin] = it }
                        }
                        // Neither a page callback nor the presence of a cookie counts as authorization.
                        onComplete(cookies)
                    }) { Text(completeLabel) }
                }
            }
        }
    }
}
