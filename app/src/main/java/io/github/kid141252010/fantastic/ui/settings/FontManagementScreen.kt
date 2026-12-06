package io.github.kid141252010.fantastic.ui.settings

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.fonts.FontMessage
import io.github.kid141252010.fantastic.fonts.FontMode
import io.github.kid141252010.fantastic.fonts.FontPackageState
import io.github.kid141252010.fantastic.fonts.FontPhase
import io.github.kid141252010.fantastic.fonts.FontProblem
import io.github.kid141252010.fantastic.fonts.FontRoute
import io.github.kid141252010.fantastic.fonts.FontRouteMode
import io.github.kid141252010.fantastic.fonts.FontState
import io.github.kid141252010.fantastic.localization.AppText
import io.github.kid141252010.fantastic.ui.LocalBarsPadding
import io.github.kid141252010.fantastic.ui.Md3PreferenceRow
import io.github.kid141252010.fantastic.ui.Md3SectionHeader
import java.net.URI
import java.text.NumberFormat

/** Only the optional PingFang family is managed here; all other font assets stay bundled. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FontManagementScreen(app: FantasticApp, onBack: () -> Unit) {
    val repository = app.fonts
    val state by repository.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val fontPackage = state.catalog?.packages?.firstOrNull { it.id == PINGFANG }
    val status = state.packages[PINGFANG] ?: FontPackageState()
    val supported = PINGFANG in repository.supportedPackages()
    val network = fontNetworkStatus()
    var detail by rememberSaveable { mutableStateOf(false) }
    var routes by rememberSaveable { mutableStateOf(false) }
    var downloadDialog by rememberSaveable { mutableStateOf(false) }
    var resumeTask by rememberSaveable { mutableStateOf(false) }
    var enableAfterDownload by rememberSaveable { mutableStateOf(false) }
    var allowMetered by rememberSaveable { mutableStateOf(false) }
    var proxyConsent by rememberSaveable { mutableStateOf(false) }
    var pendingMode by rememberSaveable { mutableStateOf<FontRouteMode?>(null) }
    var pendingRoute by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmation by rememberSaveable { mutableStateOf<String?>(null) }
    var diagnosticsCopied by rememberSaveable { mutableStateOf(false) }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(repository::importFile)
    }

    fun requestDownload(enable: Boolean, resume: Boolean = false) {
        resumeTask = resume
        enableAfterDownload = enable
        allowMetered = false
        proxyConsent = false
        downloadDialog = true
    }
    fun pauseForRoute() {
        when (status.phase) {
            FontPhase.Downloading, FontPhase.Queued, FontPhase.WaitingNetwork -> repository.pause(PINGFANG)
            else -> Unit
        }
    }
    fun back() {
        when {
            routes -> routes = false
            detail -> detail = false
            else -> onBack()
        }
    }

    BackHandler(onBack = ::back)
    Scaffold(topBar = {
        TopAppBar(
            title = { Text(AppText.get(if (routes) R.string.fonts_routes else if (detail) R.string.fonts_source else R.string.fonts_title)) },
            navigationIcon = {
                IconButton(onClick = ::back) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = AppText.get(R.string.settings_back))
                }
            },
        )
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            item {
                if (routes) {
                    Md3SectionHeader(AppText.get(R.string.fonts_routes))
                    FontNote(AppText.get(R.string.fonts_route_change_notice))
                    Md3PreferenceRow(
                        AppText.get(R.string.fonts_route_follow),
                        summary = routeModeLabel(state.preferences.routeMode),
                        onClick = { pendingRoute = FOLLOW_ROUTE; proxyConsent = false },
                        trailing = { RadioButton(state.preferences.routes[PINGFANG] == null, onClick = null) },
                    )
                    FontRoute.entries.forEach { route ->
                        Md3PreferenceRow(
                            routeLabel(route),
                            summary = if (route == FontRoute.Direct) fontPackage?.files?.map { URI(it.transport.url).host.orEmpty() }?.distinct()?.joinToString() else routeLabel(route),
                            onClick = { pendingRoute = route.name; proxyConsent = false },
                            trailing = { RadioButton(state.preferences.routes[PINGFANG] == route, onClick = null) },
                        )
                    }
                    FontNote(AppText.get(R.string.fonts_proxy_alias))
                } else if (detail) {
                    Md3SectionHeader(AppText.get(R.string.fonts_status))
                    FontNote(fontSettingsSummary(state, context))
                    status.installedVersion?.let { Md3PreferenceRow(AppText.get(R.string.fonts_installed_version), summary = it) }
                    Md3PreferenceRow(
                        AppText.get(R.string.fonts_routes),
                        summary = state.preferences.routes[PINGFANG]?.let(::routeLabel) ?: AppText.get(R.string.fonts_route_follow),
                        enabled = fontPackage != null,
                        onClick = { pauseForRoute(); routes = true },
                    )
                    Md3PreferenceRow(
                        AppText.get(R.string.fonts_delete),
                        summary = fontBytes(context, status.installedBytes),
                        enabled = status.installedVersion != null,
                        onClick = { confirmation = DELETE_PACKAGE },
                    )
                    fontPackage?.let { pack ->
                        Md3SectionHeader(AppText.get(R.string.fonts_source))
                        Md3PreferenceRow(AppText.get(R.string.fonts_version), summary = pack.version)
                        Md3PreferenceRow(AppText.get(R.string.fonts_original_source), summary = pack.source)
                        Md3PreferenceRow(AppText.get(R.string.fonts_origin), summary = pack.origin)
                        Md3PreferenceRow(AppText.get(R.string.fonts_license), summary = pack.licenses.joinToString("\n"))
                        Md3PreferenceRow(AppText.get(R.string.fonts_package_sizes), summary = AppText.get(R.string.fonts_sizes, fontBytes(context, pack.downloadBytes), fontBytes(context, pack.installedBytes)))
                        FontNote(AppText.get(R.string.fonts_api, pack.minApi, Build.VERSION.SDK_INT))
                        Md3SectionHeader(AppText.get(R.string.fonts_files))
                        pack.files.forEach { file ->
                            Md3PreferenceRow(file.id, summary = AppText.get(R.string.fonts_file_details,
                                fontIdentitySize(file.transport.size), fontIdentitySize(file.size), file.sha256,
                                file.faces.joinToString { AppText.get(R.string.fonts_face, it.index, it.weight) }))
                        }
                    }
                    FontNote(AppText.get(R.string.fonts_faces_notice))
                } else {
                    Md3SectionHeader(AppText.get(R.string.fonts_mode))
                    FontNote(AppText.get(R.string.fonts_bundled_notice))
                    FontNote(fontSettingsSummary(state, context))
                    Md3PreferenceRow(
                        AppText.get(R.string.fonts_system),
                        summary = AppText.get(R.string.fonts_system_notice),
                        onClick = { repository.setMode(FontMode.System) },
                        trailing = { RadioButton(state.preferences.mode == FontMode.System, onClick = null) },
                    )
                    Md3PreferenceRow(
                        AppText.get(R.string.fonts_downloaded),
                        summary = AppText.get(R.string.fonts_downloaded_notice),
                        enabled = supported && !state.initializing && fontPackage != null,
                        onClick = {
                            if (status.installedVersion == fontPackage?.version) repository.setMode(FontMode.Downloaded)
                            else requestDownload(true)
                        },
                        trailing = { RadioButton(state.preferences.mode == FontMode.Downloaded, onClick = null) },
                    )
                    if (!supported && !state.initializing) FontNote(AppText.get(R.string.fonts_unsupported_notice))
                    Md3SectionHeader(AppText.get(R.string.fonts_overview))
                    Md3PreferenceRow(
                        AppText.get(R.string.fonts_status),
                        summary = if (state.initializing) AppText.get(R.string.fonts_initializing) else phaseLabel(if (supported) status.phase else FontPhase.Unsupported),
                    )
                    FontProgress(status, context)
                    status.message?.let { FontNote(problemText(it)) }
                    state.message?.takeUnless { it == status.message }?.let { FontNote(problemText(it)) }
                    if (status.updateAvailable) FontNote(AppText.get(R.string.fonts_update_available))
                    if (status.phase == FontPhase.Failed && status.installedVersion != null) FontNote(AppText.get(R.string.fonts_old_retained))
                    Md3PreferenceRow(
                        AppText.get(R.string.fonts_storage),
                        summary = AppText.get(R.string.fonts_storage_values, fontBytes(context, status.installedBytes), fontBytes(context, state.incompleteBytes), fontBytes(context, state.pendingCleanupBytes)),
                    )
                    Md3SectionHeader(AppText.get(R.string.fonts_actions))
                    when (status.phase) {
                        FontPhase.Downloading, FontPhase.Queued, FontPhase.WaitingNetwork -> {
                            Md3PreferenceRow(AppText.get(R.string.fonts_pause), onClick = { repository.pause(PINGFANG) })
                            if (status.phase == FontPhase.WaitingNetwork) Md3PreferenceRow(AppText.get(R.string.fonts_resume), onClick = { requestDownload(false, resume = true) })
                            Md3PreferenceRow(AppText.get(R.string.fonts_cancel_task), onClick = { confirmation = CANCEL_TASK })
                        }
                        FontPhase.Verifying -> Md3PreferenceRow(AppText.get(R.string.fonts_cancel_task), onClick = { confirmation = CANCEL_TASK })
                        FontPhase.Paused -> {
                            Md3PreferenceRow(AppText.get(R.string.fonts_resume), onClick = { requestDownload(false, resume = true) })
                            Md3PreferenceRow(AppText.get(R.string.fonts_cancel_task), onClick = { confirmation = CANCEL_TASK })
                        }
                        else -> if (supported && fontPackage != null && (status.installedVersion != fontPackage.version || status.phase == FontPhase.Failed || status.updateAvailable)) {
                            Md3PreferenceRow(
                                AppText.get(if (status.phase == FontPhase.Failed) R.string.fonts_retry else if (status.updateAvailable) R.string.fonts_update else R.string.fonts_download),
                                summary = AppText.get(R.string.fonts_sizes, fontIdentitySize(fontPackage.downloadBytes), fontIdentitySize(fontPackage.installedBytes)),
                                onClick = { requestDownload(state.preferences.mode == FontMode.Downloaded || (status.installedVersion == null && status.phase != FontPhase.Failed)) },
                            )
                        }
                    }
                    Md3PreferenceRow(AppText.get(R.string.fonts_source), summary = fontPackage?.let { AppText.get(R.string.fonts_source_version, it.name, it.version) }, onClick = { detail = true })
                    Md3SectionHeader(AppText.get(R.string.fonts_network))
                    Md3PreferenceRow(
                        AppText.get(R.string.fonts_unmetered),
                        summary = AppText.get(R.string.fonts_unmetered_notice),
                        trailing = { Switch(state.preferences.unmeteredOnly, onCheckedChange = repository::setUnmeteredOnly) },
                    )
                    FontNote(AppText.get(R.string.fonts_current_network, networkLabel(network)))
                    FontNote(AppText.get(R.string.fonts_proxy_scope))
                    FontRouteMode.entries.forEach { mode ->
                        Md3PreferenceRow(
                            routeModeLabel(mode),
                            summary = AppText.get(when (mode) {
                                FontRouteMode.Automatic -> R.string.fonts_route_auto_notice
                                FontRouteMode.Direct -> R.string.fonts_route_direct_notice
                                FontRouteMode.Accelerated -> R.string.fonts_route_accelerated_notice
                            }),
                            onClick = {
                                if (mode != state.preferences.routeMode || (mode != FontRouteMode.Direct && !state.preferences.acceleratorConsent)) {
                                    if (state.preferences.routes[PINGFANG] == null) pauseForRoute()
                                    pendingMode = mode
                                    proxyConsent = false
                                }
                            },
                            trailing = { RadioButton(state.preferences.routeMode == mode, onClick = null) },
                        )
                    }
                    Md3SectionHeader(AppText.get(R.string.fonts_maintenance))
                    Md3PreferenceRow(
                        AppText.get(if (state.checkingUpdates) R.string.fonts_checking else R.string.fonts_check_updates),
                        summary = AppText.get(R.string.fonts_signed_updates),
                        enabled = !state.checkingUpdates,
                        onClick = repository::checkUpdates,
                    )
                    Md3PreferenceRow(
                        AppText.get(R.string.fonts_import), summary = AppText.get(R.string.fonts_import_notice),
                        onClick = { importer.launch(arrayOf("font/collection", "application/x-font-ttf", "application/octet-stream", "*/*")) },
                    )
                    Md3PreferenceRow(AppText.get(R.string.fonts_clean_incomplete), summary = fontBytes(context, state.incompleteBytes), onClick = { confirmation = CLEAN_INCOMPLETE })
                    Md3PreferenceRow(AppText.get(R.string.fonts_clean_old), summary = fontBytes(context, state.pendingCleanupBytes), onClick = { confirmation = CLEAN_OLD })
                    Md3PreferenceRow(
                        AppText.get(R.string.fonts_diagnostics),
                        summary = AppText.get(if (diagnosticsCopied) R.string.fonts_copied else R.string.fonts_diagnostics_notice),
                        onClick = { clipboard.setText(AnnotatedString(repository.diagnostics())); diagnosticsCopied = true },
                    )
                    FontNote(AppText.get(R.string.fonts_lifecycle_notice))
                }
            }
            item { Spacer(Modifier.height(LocalBarsPadding.current.calculateBottomPadding())) }
        }
    }

    if (downloadDialog) {
        val needsConsent = !state.preferences.acceleratorConsent && state.usesProxy()
        FontDialog(
            title = AppText.get(if (resumeTask) R.string.fonts_resume else R.string.fonts_confirm_download),
            confirm = AppText.get(if (resumeTask) R.string.fonts_resume else R.string.fonts_download),
            enabled = fontPackage != null && supported && (!needsConsent || proxyConsent),
            onDismiss = { downloadDialog = false },
            onConfirm = {
                if (needsConsent) repository.setRouteMode(state.preferences.routeMode, consent = true)
                if (resumeTask) repository.resume(PINGFANG, allowMetered = allowMetered)
                else repository.download(setOf(PINGFANG), allowMetered = allowMetered, enableAfterDownload = enableAfterDownload)
                downloadDialog = false
            },
        ) {
            Text(AppText.get(R.string.fonts_download_confirmation, fontPackage?.name.orEmpty(), fontBytes(context, repository.missingDownloadBytes(setOf(PINGFANG))), networkLabel(network)))
            Text(AppText.get(if (enableAfterDownload) R.string.fonts_enable_after else R.string.fonts_keep_mode))
            Text(AppText.get(if (state.preferences.unmeteredOnly) R.string.fonts_policy_unmetered else R.string.fonts_policy_any))
            Md3PreferenceRow(AppText.get(R.string.fonts_allow_metered), summary = AppText.get(R.string.fonts_metered_once), trailing = { Checkbox(allowMetered, onCheckedChange = { allowMetered = it }) })
            if (needsConsent) ProxyConsent(proxyConsent) { proxyConsent = it }
        }
    }
    val modeChoice = pendingMode
    val routeChoice = pendingRoute
    if (modeChoice != null || routeChoice != null) {
        val chosenRoute = routeChoice?.takeUnless { it == FOLLOW_ROUTE }?.let(FontRoute::valueOf)
        val proxy = modeChoice?.let { it != FontRouteMode.Direct } ?: chosenRoute?.let { it != FontRoute.Direct } ?: (state.preferences.routeMode != FontRouteMode.Direct)
        val needsConsent = proxy && !state.preferences.acceleratorConsent
        FontDialog(
            title = AppText.get(R.string.fonts_routes), enabled = !needsConsent || proxyConsent,
            onDismiss = { pendingMode = null; pendingRoute = null },
            onConfirm = {
                if (modeChoice != null) repository.setRouteMode(modeChoice, consent = proxyConsent)
                else {
                    if (needsConsent) repository.setRouteMode(state.preferences.routeMode, consent = true)
                    repository.setPackageRoute(PINGFANG, chosenRoute)
                }
                pendingMode = null
                pendingRoute = null
                routes = false
            },
        ) {
            Text(modeChoice?.let(::routeModeLabel) ?: chosenRoute?.let(::routeLabel) ?: AppText.get(R.string.fonts_route_follow))
            Text(AppText.get(R.string.fonts_route_change_notice))
            if (needsConsent) ProxyConsent(proxyConsent) { proxyConsent = it }
        }
    }
    confirmation?.let { action ->
        FontDialog(
            title = AppText.get(when (action) {
                DELETE_PACKAGE -> R.string.fonts_delete
                CLEAN_INCOMPLETE -> R.string.fonts_clean_incomplete
                CLEAN_OLD -> R.string.fonts_clean_old
                else -> R.string.fonts_cancel_task
            }),
            onDismiss = { confirmation = null },
            onConfirm = {
                when (action) {
                    DELETE_PACKAGE -> repository.delete(PINGFANG)
                    CANCEL_TASK -> repository.cancel(PINGFANG)
                    CLEAN_INCOMPLETE -> repository.cleanIncomplete()
                    CLEAN_OLD -> repository.cleanOldVersions()
                }
                confirmation = null
            },
        ) {
            Text(when (action) {
                DELETE_PACKAGE -> AppText.get(R.string.fonts_delete_confirmation, fontBytes(context, status.installedBytes))
                CLEAN_INCOMPLETE -> AppText.get(R.string.fonts_clean_incomplete_confirmation, fontBytes(context, state.incompleteBytes))
                CLEAN_OLD -> AppText.get(R.string.fonts_clean_old_confirmation, fontBytes(context, state.pendingCleanupBytes))
                else -> AppText.get(R.string.fonts_cancel_confirmation)
            })
        }
    }
}

@Composable
private fun FontDialog(title: String, onDismiss: () -> Unit, onConfirm: () -> Unit, confirm: String = AppText.get(R.string.fonts_confirm), enabled: Boolean = true, content: @Composable () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() } },
        confirmButton = { TextButton(onClick = onConfirm, enabled = enabled) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(AppText.get(R.string.fonts_dismiss)) } },
    )
}

@Composable
private fun ProxyConsent(checked: Boolean, onChange: (Boolean) -> Unit) {
    Text(AppText.get(R.string.fonts_proxy_privacy))
    Md3PreferenceRow(AppText.get(R.string.fonts_proxy_consent), trailing = { Checkbox(checked, onCheckedChange = onChange) })
}

@Composable
private fun FontNote(text: String) {
    Text(text, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun FontProgress(status: FontPackageState, context: Context) {
    if (status.phase == FontPhase.Idle || status.phase == FontPhase.Ready || status.phase == FontPhase.Unsupported) return
    val progress = progressText(status, context)
    val description = AppText.get(R.string.fonts_accessible_progress, phaseLabel(status.phase), progress)
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp).semantics(mergeDescendants = true) { contentDescription = description }) {
        Text(progress, style = MaterialTheme.typography.bodySmall)
        if (status.phase == FontPhase.Downloading && status.totalBytes > 0) {
            LinearProgressIndicator(progress = { (status.downloadedBytes.toDouble() / status.totalBytes).coerceIn(0.0, 1.0).toFloat() }, modifier = Modifier.fillMaxWidth())
        } else if (status.phase == FontPhase.Verifying) LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

private fun fontIdentitySize(bytes: Long): String {
    val mib = NumberFormat.getNumberInstance().apply { minimumFractionDigits = 2; maximumFractionDigits = 2 }.format(bytes / 1_048_576.0)
    return AppText.get(R.string.fonts_identity_size, mib, NumberFormat.getIntegerInstance().format(bytes))
}

internal fun fontSettingsSummary(state: FontState, context: Context): String {
    if (state.initializing) return AppText.get(R.string.fonts_initializing)
    val status = state.packages[PINGFANG]
    val applied = when {
        PINGFANG in state.activePackages -> AppText.get(R.string.fonts_applied, fontBytes(context, status?.installedBytes ?: 0))
        state.preferences.mode == FontMode.Downloaded -> AppText.get(R.string.fonts_waiting_dependencies)
        status?.installedVersion == null -> AppText.get(R.string.fonts_system_empty)
        else -> AppText.get(R.string.fonts_system_installed)
    }
    return when (status?.phase) {
        FontPhase.Downloading, FontPhase.Verifying, FontPhase.WaitingNetwork, FontPhase.Queued, FontPhase.Paused ->
            applied + AppText.get(R.string.fonts_summary_join, AppText.get(R.string.fonts_task_summary, phaseLabel(status.phase), progressText(status, context)))
        else -> applied
    }
}

private fun progressText(status: FontPackageState, context: Context): String {
    val bytes = AppText.get(R.string.fonts_progress_bytes, fontBytes(context, status.downloadedBytes), fontBytes(context, status.totalBytes))
    val percent = if (status.phase == FontPhase.Downloading && status.totalBytes > 0) NumberFormat.getPercentInstance().format((status.downloadedBytes.toDouble() / status.totalBytes).coerceIn(0.0, 1.0)) else AppText.get(R.string.fonts_progress_pending)
    return AppText.get(R.string.fonts_progress, bytes, percent,
        if (status.phase == FontPhase.Downloading && status.bytesPerSecond > 0) AppText.get(R.string.fonts_speed, fontBytes(context, status.bytesPerSecond)) else AppText.get(R.string.fonts_speed_pending),
        status.route?.let(::routeLabel) ?: AppText.get(R.string.fonts_route_not_started))
}

private fun phaseLabel(phase: FontPhase): String = AppText.get(when (phase) {
    FontPhase.Idle -> R.string.fonts_phase_idle
    FontPhase.Queued -> R.string.fonts_phase_queued
    FontPhase.WaitingNetwork -> R.string.fonts_phase_waiting
    FontPhase.Downloading -> R.string.fonts_phase_downloading
    FontPhase.Paused -> R.string.fonts_phase_paused
    FontPhase.Verifying -> R.string.fonts_phase_verifying
    FontPhase.Ready -> R.string.fonts_phase_ready
    FontPhase.Failed -> R.string.fonts_phase_failed
    FontPhase.Unsupported -> R.string.fonts_phase_unsupported
})

private fun routeModeLabel(mode: FontRouteMode): String = AppText.get(when (mode) {
    FontRouteMode.Automatic -> R.string.fonts_route_auto
    FontRouteMode.Direct -> R.string.fonts_route_direct
    FontRouteMode.Accelerated -> R.string.fonts_route_accelerated
})

private fun routeLabel(route: FontRoute): String = when (route) {
    FontRoute.Direct -> AppText.get(R.string.fonts_route_direct)
    FontRoute.GhProxy -> "gh-proxy.com"
    FontRoute.GhFast -> "ghfast.top"
    FontRoute.GhProxyOrg -> "gh-proxy.org"
}

private fun FontState.usesProxy(): Boolean = preferences.routes[PINGFANG]?.let { it != FontRoute.Direct } ?: (preferences.routeMode != FontRouteMode.Direct)
private fun fontBytes(context: Context, bytes: Long): String = Formatter.formatShortFileSize(context, bytes)

private fun problemText(message: FontMessage): String = buildString {
    append(AppText.get(when (message.problem) {
        FontProblem.Network -> R.string.fonts_problem_network
        FontProblem.Offline -> R.string.fonts_problem_offline
        FontProblem.Metered -> R.string.fonts_problem_metered
        FontProblem.Background -> R.string.fonts_problem_background
        FontProblem.Http -> R.string.fonts_problem_http
        FontProblem.RateLimited -> R.string.fonts_problem_rate_limited
        FontProblem.Range -> R.string.fonts_problem_range
        FontProblem.Integrity -> R.string.fonts_problem_integrity
        FontProblem.InvalidFont -> R.string.fonts_problem_invalid_font
        FontProblem.Space -> R.string.fonts_problem_space
        FontProblem.Io -> R.string.fonts_problem_io
        FontProblem.ImportUnknown -> R.string.fonts_problem_import
        FontProblem.CatalogSignature -> R.string.fonts_problem_signature
        FontProblem.CatalogVersion -> R.string.fonts_problem_catalog_version
        FontProblem.CatalogUnchanged -> R.string.fonts_problem_catalog_unchanged
        FontProblem.CatalogUpdated -> R.string.fonts_problem_catalog_updated
        FontProblem.CatalogUnavailable -> R.string.fonts_problem_catalog_unavailable
        FontProblem.AcceleratorConsent -> R.string.fonts_problem_consent
    }))
    if (message.host.matches(Regex("[A-Za-z0-9.-]+"))) append(AppText.get(R.string.fonts_problem_host, message.host))
    if (message.httpCode in 100..599) append(AppText.get(R.string.fonts_problem_http_code, message.httpCode))
    if (message.retryAfterSeconds > 0) append(AppText.get(R.string.fonts_problem_retry_after, message.retryAfterSeconds))
}

private enum class FontNetwork { Offline, Metered, Unmetered }
private fun networkLabel(network: FontNetwork): String = AppText.get(when (network) {
    FontNetwork.Offline -> R.string.fonts_network_offline
    FontNetwork.Metered -> R.string.fonts_network_metered
    FontNetwork.Unmetered -> R.string.fonts_network_unmetered
})

@Composable
private fun fontNetworkStatus(): FontNetwork {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(ConnectivityManager::class.java) }
    fun current(): FontNetwork = when {
        manager.activeNetwork == null -> FontNetwork.Offline
        manager.isActiveNetworkMetered -> FontNetwork.Metered
        else -> FontNetwork.Unmetered
    }
    var value by remember(manager) { mutableStateOf(current()) }
    DisposableEffect(manager) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { value = current() }
            override fun onLost(network: Network) { value = current() }
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) { value = current() }
        }
        manager.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))
        onDispose { manager.unregisterNetworkCallback(callback) }
    }
    return value
}

private const val PINGFANG = "pingfang"
private const val FOLLOW_ROUTE = "follow"
private const val DELETE_PACKAGE = "delete"
private const val CANCEL_TASK = "cancel"
private const val CLEAN_INCOMPLETE = "incomplete"
private const val CLEAN_OLD = "old"
