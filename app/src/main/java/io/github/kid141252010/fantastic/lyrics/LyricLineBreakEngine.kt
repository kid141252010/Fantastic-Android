package io.github.kid141252010.fantastic.lyrics

import android.icu.text.BreakIterator
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.TextPaint
import java.util.Locale
import java.util.TreeSet

/** Plans Unicode-safe soft wraps before StaticLayout renders lyric text. */
internal object LyricLineBreakEngine {
    private val thaiLocale = Locale.forLanguageTag("th")
    internal data class RowRange(val start: Int, val endExclusive: Int)

    /**
     * Wraps with locale-aware Unicode break opportunities, balancing all rows by measured width.
     * Overwide unbreakable runs fall back to grapheme boundaries. A one-word tail is rebalanced
     * only when the preceding row does not become an orphan.
     */
    fun wrap(text: CharSequence, paint: TextPaint, width: Int): CharSequence {
        if (text.isEmpty() || width <= 0) return text
        val source = text.toString()
        val available = width.toFloat()
        var needsWrap = false
        var paragraphStart = 0
        while (paragraphStart <= source.length) {
            val newline = source.indexOf('\n', paragraphStart)
            val paragraphEnd = if (newline < 0) source.length else newline
            if (desiredWidth(text, paint, paragraphStart, paragraphEnd) > available) {
                needsWrap = true
                break
            }
            if (newline < 0) break
            paragraphStart = newline + 1
        }
        if (!needsWrap) return text
        val locale = breakLocale(source)

        val output = SpannableStringBuilder()
        var insertedWrap = false
        paragraphStart = 0
        var cursor = 0
        while (cursor < source.length) {
            if (source[cursor] == '\n') {
                insertedWrap = appendWrappedParagraph(
                    output, text, source, paragraphStart, cursor, paint, available, locale,
                ) || insertedWrap
                output.append(text, cursor, cursor + 1)
                paragraphStart = cursor + 1
            }
            cursor++
        }
        insertedWrap = appendWrappedParagraph(
            output, text, source, paragraphStart, source.length, paint, available, locale,
        ) || insertedWrap
        return if (insertedWrap) output else text
    }

    /** Partitions already-measured word/ruby columns without changing their internal order. */
    fun planRows(
        widths: FloatArray,
        gapsAfter: FloatArray,
        wordCounts: IntArray,
        available: Float,
    ): List<RowRange> {
        if (widths.isEmpty()) return emptyList()
        val widthPrefix = FloatArray(widths.size + 1)
        val gapPrefix = FloatArray(widths.size + 1)
        val wordPrefix = IntArray(widths.size + 1)
        for (index in widths.indices) {
            widthPrefix[index + 1] = widthPrefix[index] + widths[index]
            gapPrefix[index + 1] = gapPrefix[index] + gapsAfter[index]
            wordPrefix[index + 1] = wordPrefix[index] + wordCounts[index]
        }
        val ends = chooseEnds(widths.size, available,
            measure = { start, end ->
                val itemWidth = widthPrefix[end] - widthPrefix[start]
                val betweenGaps = if (end - start > 1) gapPrefix[end - 1] - gapPrefix[start] else 0f
                itemWidth + betweenGaps
            },
            wordCount = { start, end -> wordPrefix[end] - wordPrefix[start] },
        )
        val rows = ArrayList<RowRange>(ends.size)
        var start = 0
        for (end in ends) {
            rows += RowRange(start, end)
            start = end
        }
        return rows
    }

    fun wordCount(text: CharSequence): Int {
        val source = text.toString()
        return countWords(source, 0, source.length, breakLocale(source))
    }

    private fun appendWrappedParagraph(
        output: SpannableStringBuilder,
        text: CharSequence,
        source: String,
        start: Int,
        end: Int,
        paint: TextPaint,
        available: Float,
        locale: Locale,
    ): Boolean {
        if (start == end) {
            output.append(text, start, end)
            return false
        }
        val offsets = lineBreakOffsets(text, source, start, end, paint, available, locale)
        val itemCount = offsets.size - 1
        val rowEnds = chooseEnds(itemCount, available,
            measure = { first, last -> desiredWidth(text, paint, offsets[first], offsets[last]) },
            wordCount = { first, last -> countWords(source, offsets[first], offsets[last], locale) },
        )
        var rowStart = 0
        for ((rowIndex, rowEnd) in rowEnds.withIndex()) {
            output.append(text, offsets[rowStart], offsets[rowEnd])
            if (rowIndex < rowEnds.lastIndex) output.append('\n')
            rowStart = rowEnd
        }
        return rowEnds.size > 1
    }

    private fun lineBreakOffsets(
        text: CharSequence,
        source: String,
        start: Int,
        end: Int,
        paint: TextPaint,
        available: Float,
        locale: Locale,
    ): IntArray {
        val offsets = TreeSet<Int>()
        offsets += start
        offsets += end
        val lineBreaks = BreakIterator.getLineInstance(locale).apply { setText(source) }
        var boundary = lineBreaks.first()
        while (boundary != BreakIterator.DONE) {
            if (boundary > start && boundary < end) offsets += boundary
            boundary = lineBreaks.next()
        }

        // Preserve words by default; split an overwide unbreakable run only at grapheme boundaries.
        val legalOffsets = offsets.toIntArray()
        val graphemes = BreakIterator.getCharacterInstance(locale).apply { setText(source) }
        for (index in 0 until legalOffsets.lastIndex) {
            val segmentStart = legalOffsets[index]
            val segmentEnd = legalOffsets[index + 1]
            if (desiredWidth(text, paint, segmentStart, segmentEnd) <= available) continue
            var graphemeEnd = graphemes.following(segmentStart)
            while (graphemeEnd != BreakIterator.DONE && graphemeEnd < segmentEnd) {
                offsets += graphemeEnd
                graphemeEnd = graphemes.next()
            }
        }
        return offsets.toIntArray()
    }

    /** Minimizes total squared row slack while preserving legal breaks and avoiding a new orphan. */
    private fun chooseEnds(
        itemCount: Int,
        available: Float,
        measure: (Int, Int) -> Float,
        wordCount: (Int, Int) -> Int,
    ): IntArray {
        if (itemCount == 0) return intArrayOf()
        val costs = DoubleArray(itemCount + 1) { Double.POSITIVE_INFINITY }
        val rowCounts = IntArray(itemCount + 1) { Int.MAX_VALUE }
        val previous = IntArray(itemCount + 1) { -1 }
        costs[0] = 0.0
        rowCounts[0] = 0

        for (end in 1..itemCount) {
            for (start in end - 1 downTo 0) {
                val width = measure(start, end)
                if (width > available && start < end - 1) break
                val prefixCost = costs[start]
                if (!prefixCost.isFinite()) continue

                val slack = (available - width).coerceAtLeast(0f).toDouble()
                val candidateCost = prefixCost + slack * slack
                val candidateRows = rowCounts[start] + 1
                if (candidateCost < costs[end] ||
                    (candidateCost == costs[end] &&
                        (candidateRows < rowCounts[end] ||
                            (candidateRows == rowCounts[end] && start < previous[end]))
                    )
                ) {
                    costs[end] = candidateCost
                    rowCounts[end] = candidateRows
                    previous[end] = start
                }
            }
        }

        val reversedEnds = ArrayList<Int>(rowCounts[itemCount])
        var end = itemCount
        while (end > 0) {
            reversedEnds += end
            end = previous[end]
        }
        reversedEnds.reverse()

        if (reversedEnds.size >= 2) {
            val finalStart = reversedEnds[reversedEnds.lastIndex - 1]
            if (wordCount(finalStart, itemCount) == 1) {
                val previousStart = if (reversedEnds.size == 2) 0 else reversedEnds[reversedEnds.lastIndex - 2]
                val previousWordCount = wordCount(previousStart, finalStart)
                var bestSplit = -1
                var bestRaggedness = Double.POSITIVE_INFINITY
                for (split in previousStart + 1 until finalStart) {
                    val wordsBefore = wordCount(previousStart, split)
                    if (wordsBefore < minOf(2, previousWordCount)) continue
                    if (wordCount(split, itemCount) < 2) continue
                    val previousWidth = measure(previousStart, split)
                    val finalWidth = measure(split, itemCount)
                    if (previousWidth > available || finalWidth > available) continue
                    val previousSlack = (available - previousWidth).toDouble()
                    val finalSlack = (available - finalWidth).toDouble()
                    val raggedness = previousSlack * previousSlack + finalSlack * finalSlack
                    if (raggedness < bestRaggedness ||
                        (raggedness == bestRaggedness && split > bestSplit)
                    ) {
                        bestRaggedness = raggedness
                        bestSplit = split
                    }
                }
                if (bestSplit >= 0) reversedEnds[reversedEnds.lastIndex - 1] = bestSplit
            }
        }
        return reversedEnds.toIntArray()
    }

    private fun desiredWidth(text: CharSequence, paint: TextPaint, start: Int, end: Int): Float =
        Layout.getDesiredWidth(text, start, end, paint).coerceAtLeast(0f)

    private fun countWords(source: String, start: Int, end: Int, locale: Locale): Int {
        if (start >= end) return 0
        val words = BreakIterator.getWordInstance(locale).apply { setText(source) }
        var count = 0
        var wordStart = words.first()
        var wordEnd = words.next()
        while (wordEnd != BreakIterator.DONE && wordStart < end) {
            val overlapStart = maxOf(start, wordStart)
            val overlapEnd = minOf(end, wordEnd)
            if (overlapStart < overlapEnd && containsWordCharacter(source, overlapStart, overlapEnd)) count++
            wordStart = wordEnd
            wordEnd = words.next()
        }
        return count
    }

    private fun breakLocale(source: String): Locale {
        var hasHan = false
        var hasKana = false
        var hasHangul = false
        var hasThai = false
        var index = 0
        while (index < source.length) {
            val codePoint = source.codePointAt(index)
            when (Character.UnicodeScript.of(codePoint)) {
                Character.UnicodeScript.HAN -> hasHan = true
                Character.UnicodeScript.HIRAGANA,
                Character.UnicodeScript.KATAKANA -> hasKana = true
                Character.UnicodeScript.HANGUL -> hasHangul = true
                Character.UnicodeScript.THAI -> hasThai = true
                else -> Unit
            }
            index += Character.charCount(codePoint)
        }
        return when {
            hasKana -> Locale.JAPANESE
            hasHangul -> Locale.KOREAN
            hasThai -> thaiLocale
            hasHan -> Locale.CHINESE
            else -> Locale.ROOT
        }
    }

    private fun containsWordCharacter(source: String, start: Int, end: Int): Boolean {
        var index = start
        while (index < end) {
            val codePoint = source.codePointAt(index)
            if (Character.isLetterOrDigit(codePoint)) return true
            index += Character.charCount(codePoint)
        }
        return false
    }
}
