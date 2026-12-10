package io.github.kid141252010.fantastic.ui.theme

import android.content.Context
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import android.os.Build
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kid141252010.fantastic.data.FontWeights
import io.github.kid141252010.fantastic.data.Prefs
import io.github.kid141252010.fantastic.fonts.FontSnapshot

/** Apple Music 的品牌红。 */
val AppleRed = Color(0xFFFA2D48)

private val Light = lightColorScheme(
    primary = AppleRed,
    onPrimary = Color.White,
    background = Color.White,
    surface = Color.White,
    surfaceVariant = Color(0xFFF2F2F7),
    onSurfaceVariant = Color(0xFF8A8A8E),
    outlineVariant = Color(0xFFE5E5EA),
)

private val Dark = darkColorScheme(
    primary = AppleRed,
    onPrimary = Color.White,
    background = Color.Black,
    surface = Color.Black,
    surfaceVariant = Color(0xFF1C1C1E),
    onSurfaceVariant = Color(0xFF8D8D93),
    outlineVariant = Color(0xFF38383A),
)

internal enum class FontWeightRole { Body, Title }

internal val LocalFontWeights = staticCompositionLocalOf { FontWeights() }
internal val LocalFontSnapshot = staticCompositionLocalOf { FontSnapshot.System }
internal val LocalAccentColors = staticCompositionLocalOf { Light }

internal fun TextStyle.withLocalAmFont(context: Context, snapshot: FontSnapshot, customWeight: Int = 0): TextStyle {
    val weight = if (customWeight == 0) fontWeight?.weight ?: 400 else customWeight
    val face = LocalAmFonts.typeface(context, fontSize.value, weight, snapshot, exactWeight = customWeight != 0)
        ?: return if (customWeight == 0) this else copy(fontWeight = FontWeight(weight))
    val resolvedWeight = if (customWeight == 0) LocalAmFonts.resolvedWeight(weight) else weight
    return copy(fontFamily = FontFamily(face), fontWeight = FontWeight(resolvedWeight))
}

@Composable
internal fun TextStyle.withLocalAmFont(): TextStyle {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val weight = LocalFontWeights.current.body
    val snapshot = LocalFontSnapshot.current
    return remember(this, context, configuration, weight, snapshot.generation) { withLocalAmFont(context, snapshot, weight) }
}

/** Apply an override after a screen's explicit weight without changing its default appearance. */
@Composable
internal fun TextStyle.withUserFontWeight(role: FontWeightRole = FontWeightRole.Body, defaultWeight: Int? = null): TextStyle {
    val weights = LocalFontWeights.current
    val weight = if (role == FontWeightRole.Title) weights.title else weights.body
    if (weights.body == 0 && weights.title == 0) return this
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val snapshot = LocalFontSnapshot.current
    return remember(this, context, configuration, weight, defaultWeight, snapshot.generation) {
        val base = if (weight == 0 && defaultWeight != null) copy(fontWeight = FontWeight(defaultWeight)) else this
        base.withLocalAmFont(context, snapshot, weight)
    }
}

@Composable
internal fun FantasticTheme(prefs: Prefs, snapshot: FontSnapshot, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val dark = isSystemInDarkTheme()
    val colors = if (dark) Dark else Light
    val accentColors = remember(context, configuration, dark) {
        if (Build.VERSION.SDK_INT >= 31) {
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        } else colors
    }
    val weights by prefs.fontWeightsState.collectAsStateWithLifecycle()
    val typography = remember(context.assets, configuration.locales, configuration.fontScale,
        configuration.densityDpi, weights.body, weights.title, snapshot.generation) {
        val defaults = Typography()
        defaults.copy(
            displayLarge = defaults.displayLarge.withLocalAmFont(context, snapshot, weights.title),
            displayMedium = defaults.displayMedium.withLocalAmFont(context, snapshot, weights.title),
            displaySmall = defaults.displaySmall.withLocalAmFont(context, snapshot, weights.title),
            headlineLarge = defaults.headlineLarge.withLocalAmFont(context, snapshot, weights.title),
            headlineMedium = defaults.headlineMedium.withLocalAmFont(context, snapshot, weights.title),
            headlineSmall = defaults.headlineSmall.withLocalAmFont(context, snapshot, weights.title),
            titleLarge = defaults.titleLarge.withLocalAmFont(context, snapshot, weights.title),
            titleMedium = defaults.titleMedium.withLocalAmFont(context, snapshot, weights.title),
            titleSmall = defaults.titleSmall.withLocalAmFont(context, snapshot, weights.title),
            bodyLarge = defaults.bodyLarge.withLocalAmFont(context, snapshot, weights.body),
            bodyMedium = defaults.bodyMedium.withLocalAmFont(context, snapshot, weights.body),
            bodySmall = defaults.bodySmall.withLocalAmFont(context, snapshot, weights.body),
            labelLarge = defaults.labelLarge.withLocalAmFont(context, snapshot, weights.body),
            labelMedium = defaults.labelMedium.withLocalAmFont(context, snapshot, weights.body),
            labelSmall = defaults.labelSmall.withLocalAmFont(context, snapshot, weights.body),
        )
    }
    CompositionLocalProvider(LocalFontWeights provides weights, LocalFontSnapshot provides snapshot, LocalAccentColors provides accentColors) {
        MaterialTheme(colorScheme = colors, typography = typography, content = content)
    }
}

/** Shared system accent; page surfaces remain on the neutral theme. */
@Composable
internal fun appAccentColors(): ColorScheme = LocalAccentColors.current
