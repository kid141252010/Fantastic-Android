package io.github.kid141252010.fantastic.lyrics

import android.icu.text.BreakIterator
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.TextPaint
import android.util.LruCache
import java.util.Locale
import java.util.TreeSet
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** ICU legality and BudouX phrase preferences share one paragraph-wide row planner. */
internal object LyricTextWrapEngine {
    internal data class RowRange(val start: Int, val endExclusive: Int)

    /** Source offsets are UTF-16 positions in the complete, unmodified voice text. */
    internal data class Column(val width: Float, val gapAfter: Float, val endOffset: Int)

    private class Boundaries(
        val lines: IntArray,
        val characters: IntArray,
        val wordPrefix: IntArray,
        val words: IntArray,
        val phrases: IntArray,
    ) {
        fun wordCount(start: Int, end: Int): Int = wordPrefix[end] - wordPrefix[start]
        val cacheUnits: Int get() = 2 * (lines.size + characters.size + wordPrefix.size + words.size + phrases.size)
    }

    private data class Plan(
        val rowCount: Int,
        val orphanTail: Boolean,
        val cost: Double,
        val lastLineWordCount: Int,
        val nextEnd: Int,
        val firstLineWidth: Float,
    )

    // UTF-16-sized units: bounded text/offset storage, independent of width, font and playback frames.
    private val boundaryCache = object : LruCache<String, Boundaries>(256 * 1024) {
        override fun sizeOf(key: String, value: Boundaries): Int = key.length + value.cacheUnits
    }

    /** Warm actual lyric text on the parser/cache worker, including annotation-only languages. */
    suspend fun prepare(song: LyricSong) {
        for (line in song.lines) {
            currentCoroutineContext().ensureActive()
            prepareVoice(line.main)
            prepareVoice(line.background)
        }
    }

    private fun prepareVoice(voice: LyricVoice) {
        prepareText(voice.text)
        if (voice.tokens.isNotEmpty()) {
            val text = buildString {
                for (token in voice.tokens) {
                    append(token.text)
                    if (token.spaceAfter) append(' ')
                }
            }
            if (text != voice.text) prepareText(text)
        }
        prepareText(voice.translation)
        prepareText(voice.pronunciation)
        prepareText(voice.agentName)
    }

    private fun prepareText(text: String) {
        if (text.isBlank()) return
        paragraphs(text) { start, end, _ ->
            if (start < end) boundaries(slice(text, start, end))
        }
    }

    /** Soft breaks affect only the styled layout copy, never lyric text or token timings. */
    fun wrap(
        text: CharSequence,
        paint: TextPaint,
        width: Int,
        spacing: LyricTextAutospace.Result? = null,
    ): CharSequence {
        if (text.isEmpty() || width <= 0) return text
        val source = spacing?.source ?: text.toString()
        fun display(offset: Int): Int = spacing?.displayOffset(offset) ?: offset
        val available = width.toFloat()
        var needsWrap = false
        paragraphs(source) { start, end, _ ->
            if (!needsWrap && desiredWidth(text, paint, display(start), display(end)) > available) needsWrap = true
        }
        if (!needsWrap) return text

        val output = SpannableStringBuilder()
        var insertedWrap = false
        paragraphs(source) { start, end, separatorEnd ->
            insertedWrap = appendParagraph(output, text, slice(source, start, end), paint, available) {
                display(start + it)
            } || insertedWrap
            output.append(text, display(end), display(separatorEnd))
        }
        return if (insertedWrap) output else text
    }

    /** Timed/ruby groups remain atomic; score their real widths against original-text boundaries. */
    fun planRows(columns: List<Column>, available: Float, source: String): List<RowRange> {
        if (columns.isEmpty()) return emptyList()
        val offsets = IntArray(columns.size + 1)
        val widthPrefix = FloatArray(columns.size + 1)
        val gapPrefix = FloatArray(columns.size + 1)
        for (index in columns.indices) {
            offsets[index + 1] = columns[index].endOffset
            widthPrefix[index + 1] = widthPrefix[index] + columns[index].width
            gapPrefix[index + 1] = gapPrefix[index] + columns[index].gapAfter
        }
        fun measure(start: Int, end: Int): Float = widthPrefix[end] - widthPrefix[start] +
            if (end - start > 1) gapPrefix[end - 1] - gapPrefix[start] else 0f

        val analysis = boundaries(source)
        val allowed = BooleanArray(offsets.size) { index ->
            index == 0 || index == columns.size ||
                (analysis.lines.binarySearch(offsets[index]) >= 0 && analysis.characters.binarySearch(offsets[index]) >= 0)
        }
        val forced = BooleanArray(offsets.size)
        for (index in columns.indices) {
            for (offset in offsets[index] until offsets[index + 1]) {
                if (isHardBreak(source[offset])) {
                    forced[index + 1] = true
                    allowed[index + 1] = true
                    break
                }
            }
        }
        // Only an over-wide unbreakable run admits extra grapheme-safe column boundaries.
        var previous = 0
        for (end in 1..columns.size) {
            if (!allowed[end]) continue
            if (measure(previous, end) > available) {
                for (index in previous + 1 until end) {
                    if (analysis.characters.binarySearch(offsets[index]) >= 0) allowed[index] = true
                }
            }
            previous = end
        }
        val penalties = breakPenalties(analysis, available) { start, end ->
            val first = offsets.binarySearch(start).let { if (it >= 0) it else -it - 2 }
            val last = offsets.binarySearch(end).let { if (it >= 0) it else -it - 1 }
            measure(first, last)
        }
        val ends = chooseEnds(
            itemCount = columns.size,
            available = available,
            totalWords = analysis.wordCount(0, source.length),
            allowed = allowed,
            forced = forced,
            measure = ::measure,
            wordCount = { start, end -> analysis.wordCount(offsets[start], offsets[end]) },
            breakPenalty = { penalties[offsets[it]] },
        )
        val rows = ArrayList<RowRange>(ends.size)
        var start = 0
        for (end in ends) {
            rows += RowRange(start, end)
            start = end
        }
        return rows
    }

    private fun appendParagraph(
        output: SpannableStringBuilder,
        text: CharSequence,
        source: String,
        paint: TextPaint,
        available: Float,
        display: (Int) -> Int,
    ): Boolean {
        if (source.isEmpty() || desiredWidth(text, paint, display(0), display(source.length)) <= available) {
            output.append(text, display(0), display(source.length))
            return false
        }
        val analysis = boundaries(source)
        val candidates = TreeSet<Int>()
        for (offset in analysis.lines) {
            if (analysis.characters.binarySearch(offset) >= 0) candidates += offset
        }
        val legal = candidates.toIntArray()
        for (index in 0 until legal.lastIndex) {
            val start = legal[index]
            val end = legal[index + 1]
            if (desiredWidth(text, paint, display(start), display(end)) <= available) continue
            var character = analysis.characters.binarySearch(start) + 1
            while (character < analysis.characters.size && analysis.characters[character] < end) {
                candidates += analysis.characters[character++]
            }
        }
        val offsets = candidates.toIntArray()
        val penalties = breakPenalties(analysis, available) { start, end ->
            desiredWidth(text, paint, display(start), display(end))
        }
        val rowEnds = chooseEnds(
            itemCount = offsets.size - 1,
            available = available,
            totalWords = analysis.wordCount(0, source.length),
            allowed = BooleanArray(offsets.size) { true },
            measure = { start, end -> desiredWidth(text, paint, display(offsets[start]), display(offsets[end])) },
            wordCount = { start, end -> analysis.wordCount(offsets[start], offsets[end]) },
            breakPenalty = { penalties[offsets[it]] },
        )
        var start = 0
        for ((row, end) in rowEnds.withIndex()) {
            output.append(text, display(offsets[start]), display(offsets[end]))
            if (row < rowEnds.lastIndex) output.append('\n')
            start = end
        }
        return rowEnds.size > 1
    }

    /** A protected span costs its squared occupied-width fraction, like the existing raggedness. */
    private fun breakPenalties(
        analysis: Boundaries,
        available: Float,
        measure: (Int, Int) -> Float,
    ): DoubleArray {
        val penalties = DoubleArray(analysis.wordPrefix.size)
        fun add(spans: IntArray) {
            for (index in spans.indices step 2) {
                val start = spans[index]
                val end = spans[index + 1]
                val fraction = (measure(start, end) / available.coerceAtLeast(1f)).coerceIn(0f, 1f).toDouble()
                val cost = fraction * fraction
                for (offset in start + 1 until end) penalties[offset] += cost
            }
        }
        add(analysis.words)
        add(analysis.phrases)
        return penalties
    }

    /** Preserve the minimum-row/orphan policy; lexical preferences and unused width are finite costs. */
    private fun chooseEnds(
        itemCount: Int,
        available: Float,
        totalWords: Int,
        allowed: BooleanArray,
        forced: BooleanArray? = null,
        measure: (Int, Int) -> Float,
        wordCount: (Int, Int) -> Int,
        breakPenalty: (Int) -> Double,
    ): IntArray {
        if (itemCount == 0) return IntArray(0)
        val plans = arrayOfNulls<Plan>(itemCount + 1)
        plans[itemCount] = Plan(0, false, 0.0, 0, itemCount, 0f)
        val scoreWidth = available.coerceAtLeast(1f)
        for (start in itemCount - 1 downTo 0) {
            var best: Plan? = null
            for (end in start + 1..itemCount) {
                if (!allowed[end]) continue
                val lineWidth = measure(start, end)
                val fits = lineWidth <= available
                if (!fits && best != null) break
                val suffix = checkNotNull(plans[end])
                val lineWords = wordCount(start, end)
                val lastLineWords = if (end == itemCount) lineWords else suffix.lastLineWordCount
                val remaining = ((available - lineWidth) / scoreWidth).toDouble()
                val candidate = Plan(
                    rowCount = suffix.rowCount + 1,
                    orphanTail = totalWords > 1 && lastLineWords == 1,
                    cost = suffix.cost + remaining * remaining + if (end < itemCount) breakPenalty(end) else 0.0,
                    lastLineWordCount = lastLineWords,
                    nextEnd = end,
                    firstLineWidth = lineWidth,
                )
                if (best == null || isBetter(candidate, best)) best = candidate
                if (!fits || forced?.get(end) == true) break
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
        candidate.cost != current.cost -> candidate.cost < current.cost
        candidate.firstLineWidth != current.firstLineWidth -> candidate.firstLineWidth > current.firstLineWidth
        else -> candidate.nextEnd > current.nextEnd
    }

    private fun boundaries(source: String): Boundaries {
        boundaryCache.get(source)?.let { return it }
        val characters = offsets(BreakIterator.getCharacterInstance(Locale.ROOT), source)
        val lines = offsets(BreakIterator.getLineInstance(Locale.ROOT), source)
        val wordPrefix = IntArray(source.length + 1)
        val wordSpans = ArrayList<Int>()
        val words = BreakIterator.getWordInstance(Locale.ROOT).apply { setText(source) }
        var start = words.first()
        var end = words.next()
        while (end != BreakIterator.DONE) {
            if (words.ruleStatus != BreakIterator.WORD_NONE) {
                wordPrefix[start + 1]++
                wordSpans += start
                wordSpans += end
            }
            start = end
            end = words.next()
        }
        for (index in 1 until wordPrefix.size) wordPrefix[index] += wordPrefix[index - 1]
        return Boundaries(lines, characters, wordPrefix, wordSpans.toIntArray(), LyricPhraseSegmenter.spans(source))
            .also { boundaryCache.put(source, it) }
    }

    private fun offsets(iterator: BreakIterator, source: String): IntArray {
        iterator.setText(source)
        val result = ArrayList<Int>()
        var offset = iterator.first()
        while (offset != BreakIterator.DONE) {
            result += offset
            offset = iterator.next()
        }
        return result.toIntArray()
    }

    private inline fun paragraphs(source: String, visit: (Int, Int, Int) -> Unit) {
        var start = 0
        var offset = 0
        while (offset < source.length) {
            if (!isHardBreak(source[offset])) {
                offset++
                continue
            }
            val end = offset++
            if (source[end] == '\r' && offset < source.length && source[offset] == '\n') offset++
            visit(start, end, offset)
            start = offset
        }
        visit(start, source.length, source.length)
    }

    private fun isHardBreak(char: Char): Boolean =
        char == '\n' || char == '\r' || char == '\u0085' || char == '\u2028' || char == '\u2029'

    private fun slice(source: String, start: Int, end: Int): String =
        if (start == 0 && end == source.length) source else source.substring(start, end)

    private fun desiredWidth(text: CharSequence, paint: TextPaint, start: Int, end: Int): Float =
        Layout.getDesiredWidth(text, start, end, paint).coerceAtLeast(0f)
}
