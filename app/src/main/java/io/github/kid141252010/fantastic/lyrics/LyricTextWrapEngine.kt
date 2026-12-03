package io.github.kid141252010.fantastic.lyrics

import android.icu.text.BreakIterator
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.TextPaint
import java.util.Locale
import java.util.TreeSet

/** CSS text-wrap: wrap/pretty-inspired paragraph planning for native lyric text. */
internal object LyricTextWrapEngine {
    internal data class RowRange(val start: Int, val endExclusive: Int)

    internal data class Column(
        val width: Float,
        val gapAfter: Float,
        val wordCount: Int,
    )

    private data class Plan(
        val rowCount: Int,
        val orphanTail: Boolean,
        val raggedness: Double,
        val lastLineWordCount: Int,
        val nextEnd: Int,
        val firstLineWidth: Float,
    )

    /** Inserts deterministic soft breaks after scoring complete paragraph layouts. */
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
        for (cursor in source.indices) {
            if (source[cursor] == '\n') {
                insertedWrap = appendWrappedParagraph(
                    output, text, source, paragraphStart, cursor, paint, available,
                ) || insertedWrap
                output.append(text, cursor, cursor + 1)
                paragraphStart = cursor + 1
            }
        }
        insertedWrap = appendWrappedParagraph(
            output, text, source, paragraphStart, source.length, paint, available,
        ) || insertedWrap
        return if (insertedWrap) output else text
    }

    /** Plans rows from premeasured, indivisible lyric/ruby column groups. */
    fun planRows(columns: List<Column>, available: Float): List<RowRange> {
        if (columns.isEmpty()) return emptyList()
        val widthPrefix = FloatArray(columns.size + 1)
        val gapPrefix = FloatArray(columns.size + 1)
        val wordPrefix = IntArray(columns.size + 1)
        for (index in columns.indices) {
            widthPrefix[index + 1] = widthPrefix[index] + columns[index].width
            gapPrefix[index + 1] = gapPrefix[index] + columns[index].gapAfter
            wordPrefix[index + 1] = wordPrefix[index] + columns[index].wordCount
        }
        val ends = chooseEnds(
            itemCount = columns.size,
            available = available,
            totalWords = wordPrefix[columns.size],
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
        return countWordsStartedIn(source, 0, source.length)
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
        val totalWords = countWordsStartedIn(source, start, end)
        val rowEnds = chooseEnds(
            itemCount = itemCount,
            available = available,
            totalWords = totalWords,
            measure = { first, last -> desiredWidth(text, paint, offsets[first], offsets[last]) },
            wordCount = { first, last ->
                countWordsStartedIn(source, offsets[first], offsets[last])
            },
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

    /** Chooses a minimum-row paragraph layout, then scores all equally compact layouts. */
    private fun chooseEnds(
        itemCount: Int,
        available: Float,
        totalWords: Int,
        measure: (Int, Int) -> Float,
        wordCount: (Int, Int) -> Int,
    ): IntArray {
        if (itemCount == 0) return intArrayOf()
        val plans = arrayOfNulls<Plan>(itemCount + 1)
        plans[itemCount] = Plan(
            rowCount = 0,
            orphanTail = false,
            raggedness = 0.0,
            lastLineWordCount = 0,
            nextEnd = itemCount,
            firstLineWidth = 0f,
        )
        val scoreWidth = available.coerceAtLeast(1f)

        for (start in itemCount - 1 downTo 0) {
            var best: Plan? = null
            var end = start + 1
            while (end <= itemCount) {
                val lineWidth = measure(start, end)
                val fits = lineWidth <= available
                if (!fits && end > start + 1) break
                val suffix = checkNotNull(plans[end])
                val lineWords = wordCount(start, end)
                val lastLineWords = if (end == itemCount) lineWords else suffix.lastLineWordCount
                val remaining = (available - lineWidth) / scoreWidth
                val candidate = Plan(
                    rowCount = suffix.rowCount + 1,
                    orphanTail = totalWords > 1 && lastLineWords == 1,
                    raggedness = suffix.raggedness + remaining.toDouble() * remaining.toDouble(),
                    lastLineWordCount = lastLineWords,
                    nextEnd = end,
                    firstLineWidth = lineWidth,
                )
                if (best == null || isBetter(candidate, best)) best = candidate
                if (!fits) break
                end++
            }
            plans[start] = checkNotNull(best)
        }

        val ends = IntArray(checkNotNull(plans[0]).rowCount)
        var start = 0
        for (row in ends.indices) {
            val end = checkNotNull(plans[start]).nextEnd
            ends[row] = end
            start = end
        }
        return ends
    }

    private fun isBetter(candidate: Plan, current: Plan): Boolean = when {
        candidate.rowCount != current.rowCount -> candidate.rowCount < current.rowCount
        candidate.orphanTail != current.orphanTail -> !candidate.orphanTail
        candidate.raggedness != current.raggedness -> candidate.raggedness < current.raggedness
        candidate.firstLineWidth != current.firstLineWidth -> candidate.firstLineWidth > current.firstLineWidth
        else -> candidate.nextEnd > current.nextEnd
    }

    private fun desiredWidth(text: CharSequence, paint: TextPaint, start: Int, end: Int): Float =
        Layout.getDesiredWidth(text, start, end, paint).coerceAtLeast(0f)

    private fun countWordsStartedIn(source: String, start: Int, end: Int): Int {
        if (start >= end) return 0
        val words = BreakIterator.getWordInstance(Locale.ROOT).apply { setText(source) }
        var count = 0
        var wordStart = words.first()
        var wordEnd = words.next()
        while (wordEnd != BreakIterator.DONE && wordStart < end) {
            if (wordStart >= start && containsWordCharacter(source, wordStart, wordEnd)) count++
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
