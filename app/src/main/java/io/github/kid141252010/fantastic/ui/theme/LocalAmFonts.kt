package io.github.kid141252010.fantastic.ui.theme

import android.annotation.TargetApi
import android.content.Context
import android.content.res.AssetManager
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.FontStyle
import android.os.Build
import android.util.Log
import android.util.TypedValue
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.Locale
import io.github.kid141252010.fantastic.fonts.FontSnapshot
import kotlin.math.roundToInt

/** Optional assets supplied only by the developer's ignored local font directory. */
internal object LocalAmFonts {
    private const val directory = "am-fonts"
    private const val typefaceCacheSize = 128
    private const val cjkFamilyCacheSize = 32
    private val cjkCollections = arrayOf("hiragino_sans.ttc", "apple_sd_gothic_neo.ttc")
    private var availableFonts: Set<String>? = null
    private data class TypefaceKey(val generation: Long, val style: Long)
    private val typefaces = FontCache<TypefaceKey, Typeface?>(typefaceCacheSize)
    private val fontSources = HashMap<String, Font>()
    private val cjkData = arrayOfNulls<ByteBuffer>(cjkCollections.size)
    private val cjkFamilies = FontCache<Long, FontFamily>(cjkFamilyCacheSize)
    private val cjkFaceIndices = arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), // Hiragino Sans W0–W9
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8), // Apple SD Gothic Neo 100–900
    )
    private val fallbackFiles = arrayOf(
        "sf_armenian.ttf", "sf_georgian.ttf", "sf_hebrew.ttf", "sf_bangla.ttf",
        "sf_devanagari.ttf", "sf_gujarati.ttf", "sf_gurmukhi.ttf", "sf_kannada.ttf",
        "sf_malayalam.ttf", "sf_odia.ttf", "sf_tamil.ttf", "sf_telugu.ttf", "sf_arabic.ttf",
    )

    private class FontCache<K, T>(private val limit: Int) : LinkedHashMap<K, T>(limit, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, T>?): Boolean = size > limit
    }

    fun resolvedWeight(weight: Int): Int = when (weight) {
        500 -> 510
        600 -> 590
        900 -> 1000
        else -> weight
    }

    @Synchronized
    fun typeface(
        context: Context, sizeSp: Float, weight: Int, snapshot: FontSnapshot,
        rounded: Boolean = false, exactWeight: Boolean = false,
    ): Typeface? {
        val assets = context.applicationContext.assets
        val files = availableFonts ?: try {
            (assets.list(directory)?.toSet() ?: emptySet()).also { availableFonts = it }
        } catch (error: IOException) {
            Log.w("LocalAmFonts", "Cannot list optional local fonts; using Android fonts.", error)
            emptySet<String>().also { availableFonts = it }
        }
        val primary = if (rounded) "sf_pro_rounded_android_ui.ttf" else "sf_pro_android_ui.ttf"
        if (primary !in files && (Build.VERSION.SDK_INT < 29 || snapshot.pingfang == null)) return null

        val metrics = context.resources.displayMetrics
        val opticalSize = (TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sizeSp, metrics) /
            metrics.density).roundToInt().coerceAtLeast(1)
        val resolvedWeight = if (exactWeight) weight else resolvedWeight(weight)
        val locale = context.resources.configuration.locales[0]
        val nastaliq = locale.language == "ur"
        val cjkIndex = if (Build.VERSION.SDK_INT >= 29) cjkFamilyIndex(locale) else -1
        val key = TypefaceKey(snapshot.generation,
            (opticalSize.toLong() shl 15) or (resolvedWeight.toLong() shl 5) or
                ((cjkIndex + 1L) shl 2) or (if (rounded) 1L else 0L) or (if (nastaliq) 2L else 0L))
        val cached = typefaces[key]
        // Cache failed loads too; otherwise every recomposition would retry the same invalid font.
        if (cached != null || typefaces.containsKey(key)) return cached

        val variations = "'wght' $resolvedWeight, 'opsz' $opticalSize"
        val typeface = try {
            if (Build.VERSION.SDK_INT >= 29) {
                buildFallbackChain(assets, files, primary, variations, resolvedWeight, rounded, nastaliq, cjkIndex, snapshot)
            } else {
                Typeface.Builder(assets, "$directory/$primary")
                    .setWeight(resolvedWeight)
                    .setFontVariationSettings(variations)
                    .setFallback("sans-serif")
                    .build()
            }
        } catch (error: IOException) {
            Log.w("LocalAmFonts", "Cannot load local font $primary; using Android fonts.", error)
            null
        } catch (error: RuntimeException) {
            Log.w("LocalAmFonts", "Invalid local font $primary; using Android fonts.", error)
            null
        }
        typefaces.put(key, typeface)
        return typeface
    }

    // Apple Pages' CJK recommendation: PingFang SC/TC/HK, Hiragino Sans and Apple SD Gothic Neo.
    private fun cjkFamilyIndex(locale: Locale): Int = when {
        locale.language == "ja" -> 3
        locale.language == "ko" -> 4
        locale.language != "zh" || locale.script == "Hans" -> 0
        locale.country == "HK" || locale.country == "MO" -> 2
        locale.country == "TW" || locale.script == "Hant" -> 1
        else -> 0
    }

    @TargetApi(29)
    private fun cjkFamily(assets: AssetManager, index: Int): FontFamily {
        val key = index.toLong()
        cjkFamilies[key]?.let { return it }
        val buffer = cjkData[index] ?: assets.openFd("$directory/${cjkCollections[index]}").use { descriptor ->
            descriptor.createInputStream().use { stream ->
                stream.channel.map(FileChannel.MapMode.READ_ONLY, descriptor.startOffset, descriptor.length)
            }
        }.also { cjkData[index] = it }
        val indices = cjkFaceIndices[index]
        val builder = FontFamily.Builder(Font.Builder(buffer).setTtcIndex(indices[0]).build())
        for (i in 1 until indices.size) builder.addFont(Font.Builder(buffer).setTtcIndex(indices[i]).build())
        return builder.build().also { cjkFamilies[key] = it }
    }

    @TargetApi(29)
    private fun fontSource(assets: AssetManager, file: String): Font =
        fontSources[file] ?: Font.Builder(assets, "$directory/$file").build().also { fontSources[file] = it }

    @TargetApi(29)
    private fun buildFallbackChain(
        assets: AssetManager, files: Set<String>, primary: String, variations: String,
        weight: Int, rounded: Boolean, nastaliq: Boolean, cjkIndex: Int, snapshot: FontSnapshot,
    ): Typeface {
        fun family(file: String, variable: Boolean = true): FontFamily {
            val source = fontSource(assets, file)
            val font = if (variable) {
                Font.Builder(source).setWeight(weight).setFontVariationSettings(variations).build()
            } else source
            return FontFamily.Builder(font).build()
        }

        val primaryFamily = if (primary in files) family(primary) else
            requireNotNull(snapshot.pingfang).family(if (cjkIndex in 0..2) cjkIndex else 0, weight)
        val builder = Typeface.CustomFallbackBuilder(primaryFamily)
        fun addCjk(index: Int) {
            if (index in 0..2) {
                if (primary in files) snapshot.pingfang?.let { builder.addCustomFallback(it.family(index, weight)) }
            } else {
                val collectionIndex = index - 3
                if (cjkCollections[collectionIndex] in files) builder.addCustomFallback(cjkFamily(assets, collectionIndex))
            }
        }
        // Without PingFang, non-JA/KO locales must reach Android's Chinese fallback before any
        // Japanese Han glyphs. Japanese/Korean primary locales retain their bundled family order.
        if (cjkIndex == 3 || cjkIndex == 4) addCjk(cjkIndex)
        addCjk(if (cjkIndex in 0..2) cjkIndex else 0)
        if (snapshot.pingfang != null || cjkIndex == 3 || cjkIndex == 4) {
            if (cjkIndex != 3) addCjk(3)
            if (cjkIndex != 4) addCjk(4)
        }
        for (file in fallbackFiles) {
            if (nastaliq && file == "sf_arabic.ttf") continue
            val selected = if (rounded) when (file) {
                "sf_armenian.ttf" -> "sf_armenian_rounded.ttf"
                "sf_georgian.ttf" -> "sf_georgian_rounded.ttf"
                "sf_hebrew.ttf" -> "sf_hebrew_rounded.ttf"
                "sf_arabic.ttf" -> "sf_arabic_rounded.ttf"
                else -> file
            } else file
            if (selected in files) builder.addCustomFallback(family(selected))
        }
        if (nastaliq) {
            val selected = if (weight == 700) "noto_nastaliq_urdu_ui_bold.ttf" else "noto_nastaliq_urdu_ui.ttf"
            if (selected in files) builder.addCustomFallback(family(selected, variable = false))
        }
        return builder.setStyle(FontStyle(weight, FontStyle.FONT_SLANT_UPRIGHT))
            .setSystemFallback("sans-serif")
            .build()
    }
}
