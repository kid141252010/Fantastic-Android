package io.github.kid141252010.fantastic.lyrics

import android.icu.text.BreakIterator
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.TextPaint
import java.util.Locale
import java.util.TreeSet

/** Plans Unicode-safe soft wraps before StaticLayout renders lyric text. */
internal object LyricLineBreakEngine {
    internal data class RowRange(val start: Int, val endExclusive: Int)

    /**
     * Wraps paragraph text at Unicode line-break opportunities. If a single unbreakable run is
     * wider than the row, extended grapheme boundaries are used only as an emergency fallback.
     * A one-word final row is rebalanced with the preceding row when both rows still fit.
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

        val output = SpannableStringBuilder()
        var insertedWrap = false
        paragraphStart = 0
        var cursor = 0
        while (cursor < source.length) {
            if (source[cursor] == '\n') {
                insertedWrap = appendWrappedParagraph(
                    output, text, source, paragraphStart, cursor, paint, available,
                ) || insertedWrap
                output.append(text, cursor, cursor + 1)
                paragraphStart = cursor + 1
            }
            cursor++
        }
        insertedWrap = appendWrappedParagraph(
            output, text, source, paragraphStart, source.length, paint, available,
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
        return countWords(source, 0, source.length)
    }

    private fun appendWrappedParagraph(
        output: SpannableStringBuilder,
        text: CharSequence,
        source: String,
        start: Int,
        end: Int,
        paint: TextPaint,
        available: Float,
    ): Boolean {
        if (start == end) {
            output.append(text, start, end)
            return false
        }
        val offsets = lineBreakOffsets(text, source, start, end, paint, available)
        val itemCount = offsets.size - 1
        val rowEnds = chooseEnds(itemCount, available,
            measure = { first, last -> desiredWidth(text, paint, offsets[first], offsets[last]) },
            wordCount = { first, last -> countWords(source, offsets[first], offsets[last]) },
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
    ): IntArray {
        val offsets = TreeSet<Int>()
        offsets += start
        offsets += end
        val lineBreaks = BreakIterator.getLineInstance(Locale.ROOT).apply { setText(source) }
        var boundary = lineBreaks.first()
        while (boundary != BreakIterator.DONE) {
            if (boundary > start && boundary < end) offsets += boundary
            boundary = lineBreaks.next()
        }

        // Preserve words by default; split an overwide unbreakable run only at grapheme boundaries.
        val legalOffsets = offsets.toIntArray()
        val graphemes = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(source) }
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

    private fun chooseEnds(
        itemCount: Int,
        available: Float,
        measure: (Int, Int) -> Float,
        wordCount: (Int, Int) -> Int,
    ): IntArray {
        if (itemCount == 0) return intArrayOf()
        val ends = ArrayList<Int>()
        var start = 0
        while (start < itemCount) {
            var end = start + 1
            var lastFit = start
            while (end <= itemCount && measure(start, end) <= available) {
                lastFit = end
                end++
            }
            if (lastFit == start) lastFit = start + 1
            ends += lastFit
            start = lastFit
        }

        if (ends.size >= 2) {
            val finalStart = ends[ends.lastIndex - 1]
            if (wordCount(finalStart, itemCount) == 1) {
                val previousStart = if (ends.size == 2) 0 else ends[ends.lastIndex - 2]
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
                if (bestSplit >= 0) ends[ends.lastIndex - 1] = bestSplit
            }
        }
        return ends.toIntArray()
    }

    private fun desiredWidth(text: CharSequence, paint: TextPaint, start: Int, end: Int): Float =
        Layout.getDesiredWidth(text, start, end, paint).coerceAtLeast(0f)

    private fun countWords(source: String, start: Int, end: Int): Int {
        if (start >= end) return 0
        val words = BreakIterator.getWordInstance(Locale.ROOT).apply { setText(source) }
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
