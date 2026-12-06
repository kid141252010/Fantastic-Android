package io.github.kid141252010.fantastic.ui
import androidx.compose.ui.res.stringResource
import io.github.kid141252010.fantastic.R

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.AppleOrigin
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.playback.DownloadStatus
import io.github.kid141252010.fantastic.playback.OfflineDownload
import io.github.kid141252010.fantastic.playback.mediaId
import io.github.kid141252010.fantastic.playback.validSongId
import io.github.kid141252010.fantastic.ui.theme.appAccentColors
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton

internal data class CollectionDownloadRemoval(val title: String, val records: List<OfflineDownload>)

@Composable
internal fun CollectionDownloadRemovalDialog(
    request: CollectionDownloadRemoval,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.library_remove_all_downloads_title)) },
        text = { Text(stringResource(R.string.library_remove_all_downloads_body, request.title, request.records.size)) },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.library_cancel)) } },
        confirmButton = {
            TextButton(onClick = onConfirm, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                Text(stringResource(R.string.library_remove_all_downloads))
            }
        },
    )
}

/** A page-level projection of the existing manual-download records, not a download job. */
internal data class CollectionDownloads(
    val tracks: List<Track>,
    val records: Map<String, OfflineDownload>,
    val selectedStorefront: String?,
    val readyCount: Int,
    val activeCount: Int,
    val pendingCount: Int,
    val unavailableCount: Int,
    val downloadAllowed: Boolean,
) {
    fun status(track: Track): DownloadStatus? = matchingStatus(track, records, selectedStorefront)
    fun removalRequest(title: String): CollectionDownloadRemoval =
        CollectionDownloadRemoval(title, tracks.map { records.getValue(it.mediaId) })
}

private fun matchingStatus(
    track: Track,
    records: Map<String, OfflineDownload>,
    selectedStorefront: String?,
): DownloadStatus? {
    val record = records[track.mediaId] ?: return null
    if (track.source == Source.Apple && record.storefront !=
        (track.country.normalizedAppleCountry() ?: selectedStorefront)) return null
    return record.status
}

@Composable
internal fun rememberCollectionDownloads(
    app: FantasticApp,
    tracks: List<Track>,
    storefront: String = app.prefs.storefrontState.collectAsStateWithLifecycle().value,
): CollectionDownloads {
    val entries by app.downloads.currentEntries.collectAsStateWithLifecycle()
    val appleOrigin by app.prefs.appleOriginState.collectAsStateWithLifecycle()
    val selectedStorefront = storefront.normalizedAppleCountry()
    val records = remember(entries) { entries.associateBy { it.track.mediaId } }
    val unique = remember(tracks) { tracks.distinctBy { it.mediaId } }
    val eligible = remember(unique, selectedStorefront) {
        unique.filter { track -> track.source.validSongId(track.id) &&
            (track.source != Source.Apple || track.country.normalizedAppleCountry() != null || selectedStorefront != null) }
    }
    val unavailable = unique.size - eligible.size
    return remember(eligible, records, selectedStorefront, unavailable, appleOrigin) {
        var ready = 0
        var active = 0
        var pending = 0
        for (track in eligible) {
            when (matchingStatus(track, records, selectedStorefront)) {
                DownloadStatus.Ready -> ready++
                DownloadStatus.Queued, DownloadStatus.Downloading -> active++
                else -> pending++
            }
        }
        CollectionDownloads(eligible, records, selectedStorefront, ready, active, pending, unavailable,
            appleOrigin != AppleOrigin.Device || eligible.none { it.source == Source.Apple })
    }
}


@Composable
internal fun DownloadStatusMark(status: DownloadStatus?, modifier: Modifier = Modifier) {
    val description = when (status) {
        DownloadStatus.Queued -> stringResource(R.string.library_status_queued)
        DownloadStatus.Downloading -> DownloadStatus.Downloading.label
        else -> null
    }
    when (status) {
        DownloadStatus.Ready -> Icon(Icons.Rounded.DownloadForOffline, DownloadStatus.Ready.label, modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
        DownloadStatus.Queued, DownloadStatus.Downloading -> CircularProgressIndicator(
            modifier.size(16.dp).semantics { contentDescription = description.orEmpty() },
            color = appAccentColors().primary, strokeWidth = 2.dp)
        else -> Unit
    }
}
