package io.github.kid141252010.fantastic.lyrics

import android.icu.text.BreakIterator
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextDirectionHeuristics
import android.util.LruCache
import java.util.Locale
import java.util.TreeSet
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Prefer source spaces and phrases within the greedy line budget, without balancing row lengths. */
internal object LyricTextWrapEngine {
    internal data class RowRange(val start: Int, val endExclusive: Int)

    /** Source offsets are UTF-16 positions in the complete, unmodified voice text. */
    internal data class Column(val width: Float, val gapAfter: Float, val endOffset: Int, val mainLines: Int)

    private class Boundaries(
        val lines: IntArray,
        val characters: IntArray,
        val words: BooleanArray,
        val preferred: BooleanArray,
        val spaces: BooleanArray?,
    ) {
        val cacheUnits: Int get() = 2 * (lines.size + characters.size) + words.size + preferred.size + (spaces?.size ?: 0)
    }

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
        minimumFill: Float,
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
            insertedWrap = appendParagraph(output, text, slice(source, start, end), paint, available, minimumFill) {
                display(start + it)
            } || insertedWrap
            output.append(text, display(end), display(separatorEnd))
        }
        if (!insertedWrap) return text
        // Shaping and spans can make Android wrap again after our inserted breaks. In that case,
        // use the unchanged SIMPLE layout: preferences may never add actual visible lines.
        return if (lineCount(output, paint, width) <= lineCount(text, paint, width)) output else text
    }

    /** Atomic timed/ruby groups share the text planner; column-internal main lines also cost budget. */
    fun planRows(columns: List<Column>, available: Float, source: String, minimumFill: Float): List<RowRange> {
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
                (analysis.characters.binarySearch(offsets[index]) >= 0 &&
                    (analysis.lines.binarySearch(offsets[index]) >= 0 || analysis.spaces?.get(offsets[index]) == true))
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
        val ends = chooseEnds(
            offsets = offsets,
            available = available,
            minimumFill = minimumFill,
            analysis = analysis,
            allowed = allowed,
            forced = forced,
            rowLines = if (columns.any { it.mainLines > 1 }) { start, end ->
                var count = 1
                for (index in start until end) count = maxOf(count, columns[index].mainLines)
                count
            } else null,
            measure = ::measure,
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
        minimumFill: Float,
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
        val rowEnds = chooseEnds(
            offsets = offsets,
            available = available,
            minimumFill = minimumFill,
            analysis = analysis,
            measure = { start, end -> desiredWidth(text, paint, display(offsets[start]), display(offsets[end])) },
        )
        var start = 0
        for ((row, end) in rowEnds.withIndex()) {
            output.append(text, display(offsets[start]), display(offsets[end]))
            if (row < rowEnds.lastIndex) output.append('\n')
            start = end
        }
        return rowEnds.size > 1
    }

    /** A preferred cut is usable only when the greedy suffix still fits the remaining line budget. */
    private fun chooseEnds(
        offsets: IntArray,
        available: Float,
        minimumFill: Float,
        analysis: Boundaries,
        allowed: BooleanArray? = null,
        forced: BooleanArray? = null,
        rowLines: ((Int, Int) -> Int)? = null,
        measure: (Int, Int) -> Float,
    ): IntArray {
        if (offsets.lastIndex == 0) return IntArray(0)
        val candidates = allowed?.let { flags ->
            IntArray(flags.count { it }).also { indices ->
                var size = 0
                for (index in flags.indices) if (flags[index]) indices[size++] = index
            }
        }
        fun item(index: Int): Int = candidates?.get(index) ?: index
        fun lines(start: Int, end: Int): Int = rowLines?.invoke(item(start), item(end)) ?: 1
        val last = candidates?.lastIndex ?: offsets.lastIndex
        val minimumWidth = available * minimumFill
        val farthest = IntArray(last + 1)
        val suffixLines = IntArray(last + 1)
        var hardEnd = last
        // Each suffix's maximum-fill end and line count are computed once per layout. Column
        // widths use their existing prefixes; no paragraph copies or per-candidate layouts.
        for (start in last - 1 downTo 0) {
            if (forced?.get(item(start + 1)) == true) hardEnd = start + 1
            var low = start + 1
            var high = hardEnd
            var fit = low // An over-wide grapheme/atomic group must still advance.
            while (low <= high) {
                val end = (low + high) ushr 1
                if (measure(item(start), item(end)) <= available) {
                    fit = end
                    low = end + 1
                } else high = end - 1
            }
            farthest[start] = fit
            suffixLines[start] = lines(start, fit) + suffixLines[fit]
        }

        val ends = ArrayList<Int>()
        var remaining = suffixLines[0]
        var start = 0
        while (start < last) {
            val fit = farthest[start]
            var chosen = fit
            // Keep hard breaks and an already-fitting complete suffix. Preferred soft cuts must
            // also fill enough width; if none qualifies, retain the maximum-fill legal end.
            if (fit != last && forced?.get(item(fit)) != true) {
                var low = start + 1
                var high = fit
                while (low <= high) {
                    val end = (low + high) ushr 1
                    if (measure(item(start), item(end)) < minimumWidth) low = end + 1 else high = end - 1
                }
                var priority = 3
                for (end in fit downTo low) {
                    if (lines(start, end) + suffixLines[end] > remaining) continue
                    val offset = offsets[item(end)]
                    val candidatePriority = when {
                        analysis.spaces?.get(offset) == true -> 0
                        analysis.preferred[offset] -> 1
                        analysis.words[offset] -> 2
                        else -> 3
                    }
                    if (candidatePriority < priority) {
                        chosen = end
                        priority = candidatePriority
                        if (priority == 0) break
                    }
                }
            }
            ends += item(chosen)
            remaining -= lines(start, chosen)
            start = chosen
        }
        return ends.toIntArray()
    }

    private fun boundaries(source: String): Boundaries {
        boundaryCache.get(source)?.let { return it }
        val characters = offsets(BreakIterator.getCharacterInstance(Locale.ROOT), source)
        val lines = offsets(BreakIterator.getLineInstance(Locale.ROOT), source)
        val wordBreaks = BooleanArray(source.length + 1) { true }
        val words = BreakIterator.getWordInstance(Locale.ROOT).apply { setText(source) }
        var start = words.first()
        var end = words.next()
        while (end != BreakIterator.DONE) {
            if (words.ruleStatus != BreakIterator.WORD_NONE) wordBreaks.fill(false, start + 1, end)
            start = end
            end = words.next()
        }
        val preferred = wordBreaks.copyOf()
        val phrases = LyricPhraseSegmenter.spans(source)
        for (index in phrases.indices step 2) {
            preferred.fill(false, phrases[index] + 1, phrases[index + 1])
        }
        return Boundaries(lines, characters, wordBreaks, preferred, spaceBreaks(source, lines))
            .also { boundaryCache.put(source, it) }
    }

    /** Both sides of one breakable source-space run map to the same logical break. This also
     * admits right-aligned column seams before leading spaces without moving token content. */
    private fun spaceBreaks(source: String, lines: IntArray): BooleanArray? {
        var result: BooleanArray? = null
        var offset = 0
        while (offset < source.length) {
            if (!isBreakableSpace(source[offset])) {
                offset++
                continue
            }
            val start = offset
            while (offset < source.length && isBreakableSpace(source[offset])) offset++
            if (start > 0 && offset < source.length && !isHardBreak(source[start - 1]) &&
                !isHardBreak(source[offset]) && lines.binarySearch(offset) >= 0) {
                val spaces = result ?: BooleanArray(source.length + 1).also { result = it }
                spaces.fill(true, start, offset + 1)
            }
        }
        return result
    }

    private fun isBreakableSpace(char: Char): Boolean = Character.isWhitespace(char) && !isHardBreak(char)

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

    private fun lineCount(text: CharSequence, paint: TextPaint, width: Int): Int =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setTextDirection(TextDirectionHeuristics.ANYRTL_LTR)
            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .setIncludePad(false)
            .build().lineCount
}
