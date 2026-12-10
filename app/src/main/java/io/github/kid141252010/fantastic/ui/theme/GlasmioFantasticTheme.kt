package io.github.kid141252010.fantastic.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.data.Prefs
import io.github.kid141252010.fantastic.fonts.FontSnapshot
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.defaultGlassColors
import io.github.neoruaa.glasmio.core.glasmioColorScheme
import io.github.neoruaa.glasmio.core.glasmioTypography

/**
 * Glasmio 设计底座（Phase 1）：以 [GlasmioTheme] 为内核，保留 Fantastic 的品牌红、
 * SF Pro 字体系统、用户字重覆盖与系统动态强调色。
 *
 * - 色板：Glasmio iOS 语义色（浅色分组底 #F2F2F6 / 深色纯黑），accent 固定 [AppleRed]（决策 D8）。
 * - 字号：Glasmio iOS 语义字号表，逐槽位套用现有 SF Pro 字体与用户字重。
 * - 形状：Glasmio 连续曲率 8/16/26/38/44，同时映射到 Material shapes。
 *
 * 兼容层：[FantasticTheme] 保留不删；`Glass()` 仍走 Haze，Phase 2 换 GlassSurface +
 * GlasmioBackdropHost（见 docs/ui-refactor-plan.md）。
 */
@Composable
internal fun GlasmioFantasticTheme(prefs: Prefs, snapshot: FontSnapshot, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val dark = isSystemInDarkTheme()
    // minSdk 31：动态色始终可用；仅供标签栏等强调位使用，页面保持中性色板。
    val accentColors = remember(context, configuration, dark) {
        if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    }
    val weights by prefs.fontWeightsState.collectAsStateWithLifecycle()
    val typography = remember(context.assets, configuration.locales, configuration.fontScale,
        configuration.densityDpi, weights.body, weights.title, snapshot.generation) {
        val ios = glasmioTypography()
        ios.copy(
            displayLarge = ios.displayLarge.withLocalAmFont(context, snapshot, weights.title),
            displayMedium = ios.displayMedium.withLocalAmFont(context, snapshot, weights.title),
            displaySmall = ios.displaySmall.withLocalAmFont(context, snapshot, weights.title),
            headlineLarge = ios.headlineLarge.withLocalAmFont(context, snapshot, weights.title),
            headlineMedium = ios.headlineMedium.withLocalAmFont(context, snapshot, weights.title),
            headlineSmall = ios.headlineSmall.withLocalAmFont(context, snapshot, weights.title),
            titleLarge = ios.titleLarge.withLocalAmFont(context, snapshot, weights.title),
            titleMedium = ios.titleMedium.withLocalAmFont(context, snapshot, weights.title),
            titleSmall = ios.titleSmall.withLocalAmFont(context, snapshot, weights.title),
            bodyLarge = ios.bodyLarge.withLocalAmFont(context, snapshot, weights.body),
            bodyMedium = ios.bodyMedium.withLocalAmFont(context, snapshot, weights.body),
            bodySmall = ios.bodySmall.withLocalAmFont(context, snapshot, weights.body),
            labelLarge = ios.labelLarge.withLocalAmFont(context, snapshot, weights.body),
            labelMedium = ios.labelMedium.withLocalAmFont(context, snapshot, weights.body),
            labelSmall = ios.labelSmall.withLocalAmFont(context, snapshot, weights.body),
        )
    }
    val colorScheme = remember(dark) { glasmioColorScheme(dark, accent = AppleRed) }
    val glassColors = remember(dark) { defaultGlassColors(dark, accent = AppleRed) }
    CompositionLocalProvider(
        LocalFontWeights provides weights,
        LocalFontSnapshot provides snapshot,
        LocalAccentColors provides accentColors,
    ) {
        GlasmioTheme(
            isDark = dark,
            colorScheme = colorScheme,
            typography = typography,
            colors = glassColors,
            content = content,
        )
    }
}