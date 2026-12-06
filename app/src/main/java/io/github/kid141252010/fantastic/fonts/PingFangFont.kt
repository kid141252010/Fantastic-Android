package io.github.kid141252010.fantastic.fonts

import android.annotation.TargetApi
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import java.io.File
import java.io.FileInputStream
import java.nio.channels.FileChannel

/** Created on the repository's IO owner from the verified, immutable original TTC. */
@TargetApi(29)
internal class PingFangFont(file: File) {
    private val data = FileInputStream(file).use { stream ->
        stream.channel.map(FileChannel.MapMode.READ_ONLY, 0, stream.channel.size())
    }
    // SC / TC / HK (also Macau). Every derived font shares these mapped sources.
    private val sources = Array(3) { index -> Font.Builder(data).setTtcIndex(index).build() }
    private val families = object : LinkedHashMap<Int, FontFamily>(32, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, FontFamily>?): Boolean = size > 32
    }

    init {
        // Reject unusable faces before the repository can publish Ready or activate this snapshot.
        for (index in sources.indices) {
            family(index, 400)
            family(index, 700)
        }
    }

    @Synchronized
    fun family(index: Int, weight: Int): FontFamily {
        require(index in sources.indices)
        val resolved = weight.coerceIn(100, 900)
        val key = (index shl 10) or resolved
        families[key]?.let { return it }
        fun font(value: Int) = Font.Builder(sources[index]).setWeight(value)
            .setFontVariationSettings("'wght' $value, 'wdth' 100").build()
        val builder = FontFamily.Builder(font(resolved))
        // StyleSpan must select real normal/bold variable instances instead of synthetic bold.
        if (resolved != 400) builder.addFont(font(400))
        if (resolved != 700) builder.addFont(font(700))
        return builder.build().also { families[key] = it }
    }
}
