package io.github.kid141252010.fantastic.ui.player

import io.github.kid141252010.fantastic.R
import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.kid141252010.fantastic.lyrics.LyricCandidate
import io.github.kid141252010.fantastic.lyrics.LyricCandidateTag
import io.github.kid141252010.fantastic.ui.ActionSheetColors
import io.github.kid141252010.fantastic.ui.GlassSheet
import io.github.kid141252010.fantastic.ui.SheetAction
import io.github.kid141252010.fantastic.ui.SheetDivider
import io.github.kid141252010.fantastic.ui.actionSheetColors
import io.github.kid141252010.fantastic.ui.formatTime
import kotlin.math.abs

/** 时长差绝对值超过该阈值时用警示色提示。 */
private const val DurationDeltaWarningMs = 5_000L

/**
 * 歌词候选列表面板：整行点击即应用该候选，存在手动选择时可在底部恢复自动匹配。
 * 面板表面、标题栏与配色沿用 [GlassSheet]，不做关键词搜索与歌词预览。
 */
@Composable
internal fun LyricCandidateSheet(
    candidates: List<LyricCandidate> = emptyList(),
    loading: Boolean = false,
    manualSelection: Boolean = false,
    onApply: (LyricCandidate) -> Unit = {},
    onRestoreAuto: () -> Unit = {},
    onDismiss: () -> Unit = {},
) {
    val palette = actionSheetColors()
    GlassSheet(
        title = stringResource(R.string.player_lyrics_candidates_title),
        onDismissRequest = onDismiss,
    ) {
        when {
            loading -> {
                val loadingDescription = stringResource(R.string.player_lyrics_candidate_loading)
                Box(
                    Modifier.fillMaxWidth().heightIn(min = 96.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        Modifier.size(24.dp).semantics { contentDescription = loadingDescription },
                        color = palette.secondary,
                        strokeWidth = 2.dp,
                    )
                }
            }
            candidates.isEmpty() -> Text(
                stringResource(R.string.player_lyrics_candidate_empty),
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp),
                color = palette.secondary,
                fontSize = 15.sp,
            )
            else -> candidates.forEachIndexed { index, candidate ->
                if (index > 0) SheetDivider()
                CandidateRow(candidate, palette) {
                    onApply(candidate)
                    onDismiss()
                }
            }
        }
        if (manualSelection) {
            SheetDivider()
            SheetAction(
                title = stringResource(R.string.player_lyrics_candidate_restore_auto),
                onClick = {
                    onRestoreAuto()
                    onDismiss()
                },
            )
        }
    }
}

@Composable
private fun CandidateRow(candidate: LyricCandidate, palette: ActionSheetColors, onClick: () -> Unit) {
    val platform = when (candidate.platform) {
        "qq" -> stringResource(R.string.player_lyrics_candidate_platform_qq)
        "ncm" -> stringResource(R.string.player_lyrics_candidate_platform_ncm)
        else -> candidate.platform
    }
    val format = when (candidate.format) {
        "qrc" -> stringResource(R.string.player_lyrics_candidate_format_qrc)
        "yrc" -> stringResource(R.string.player_lyrics_candidate_format_yrc)
        "lrc" -> stringResource(R.string.player_lyrics_candidate_format_lrc)
        else -> null
    }
    val subtitle = listOf(candidate.artist, candidate.album).filter { it.isNotBlank() }.joinToString(" · ")
    val deltaSeconds = abs(candidate.durationDeltaMs) / 1000
    val delta = if (candidate.durationDeltaMs < 0) "(-${deltaSeconds}s)" else "(+${deltaSeconds}s)"
    // 警示色沿用操作面板的破坏性操作色调。
    val deltaColor = if (abs(candidate.durationDeltaMs) > DurationDeltaWarningMs) Color(0xFFFF3B30) else palette.secondary
    val tags = candidate.tags
    Column(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CandidateBadge(platform, palette)
            Spacer(Modifier.width(8.dp))
            Text(
                candidate.name,
                Modifier.weight(1f),
                color = palette.label,
                fontSize = 17.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (candidate.isCurrent) {
                Spacer(Modifier.width(8.dp))
                CandidateBadge(stringResource(R.string.player_lyrics_candidate_current), palette, emphasized = true)
            }
        }
        Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                subtitle,
                Modifier.weight(1f),
                color = palette.secondary,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(formatTime(candidate.durationMs), color = palette.secondary, fontSize = 13.sp, maxLines = 1)
            Text(delta, Modifier.padding(start = 4.dp), color = deltaColor, fontSize = 13.sp, maxLines = 1)
        }
        if (format != null || candidate.isBest || tags.isNotEmpty()) {
            Row(
                Modifier.padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (format != null) CandidateBadge(format, palette)
                if (LyricCandidateTag.Name in tags) CandidateBadge(stringResource(R.string.player_lyrics_candidate_tag_name), palette)
                if (LyricCandidateTag.Artist in tags) CandidateBadge(stringResource(R.string.player_lyrics_candidate_tag_artist), palette)
                if (LyricCandidateTag.Duration in tags) CandidateBadge(stringResource(R.string.player_lyrics_candidate_tag_duration), palette)
                if (candidate.isBest) CandidateBadge(stringResource(R.string.player_lyrics_candidate_best), palette, emphasized = true)
            }
        }
    }
}

@Composable
private fun CandidateBadge(text: String, palette: ActionSheetColors, emphasized: Boolean = false) {
    Text(
        text,
        Modifier.clip(RoundedCornerShape(4.dp)).background(palette.divider).padding(horizontal = 6.dp, vertical = 2.dp),
        color = if (emphasized) palette.label else palette.secondary,
        fontSize = 11.sp,
        maxLines = 1,
    )
}
