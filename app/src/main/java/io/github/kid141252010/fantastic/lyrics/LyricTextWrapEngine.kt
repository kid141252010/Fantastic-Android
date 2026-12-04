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

/** Greedy wrapping at ICU word and BudouX phrase boundaries, without paragraph balancing. */
internal object LyricTextWrapEngine {
    internal data class RowRange(val start: Int, val endExclusive: Int)

    /** Source offsets are UTF-16 positions in the complete, unmodified voice text. */
    internal data class Column(val width: Float, val gapAfter: Float, val endOffset: Int)

    private class Boundaries(
        val lines: IntArray,
        val characters: IntArray,
        val words: BooleanArray,
        val preferred: BooleanArray,
        val spaceEnds: IntArray?,
    ) {
        val cacheUnits: Int get() = 2 * (lines.size + characters.size + (spaceEnds?.size ?: 0)) + words.size + preferred.size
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

    /** Timed/ruby groups remain atomic and use the same greedy source-text boundaries. */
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
        val ends = chooseEnds(
            offsets = offsets,
            available = available,
            analysis = analysis,
            allowed = allowed,
            forced = forced,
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

    /** Fill each row independently; only an overlong phrase or word needs a weaker boundary. */
    private fun chooseEnds(
        offsets: IntArray,
        available: Float,
        analysis: Boundaries,
        allowed: BooleanArray? = null,
        forced: BooleanArray? = null,
        measure: (Int, Int) -> Float,
    ): IntArray {
        val itemCount = offsets.lastIndex
        if (itemCount == 0) return IntArray(0)
        // Measure each source-space group once per layout, never once per row candidate or frame.
        val fittingSpaces = analysis.spaceEnds?.let { spaceEnds ->
            BooleanArray(offsets.size) { index ->
                val sourceEnd = spaceEnds[offsets[index]]
                if (sourceEnd == 0 || allowed?.get(index) == false) false else {
                    val found = offsets.binarySearch(sourceEnd)
                    val end = if (found >= 0) found else -found - 1
                    measure(index, end) <= available
                }
            }
        }
        val ends = ArrayList<Int>()
        var start = 0
        while (start < itemCount) {
            var firstAllowed = 0
            var lastFit = start
            var lastWord = start
            var lastPreferred = start
            var lastSpace = start
            var hardEnd = start
            for (end in start + 1..itemCount) {
                if (allowed?.get(end) == false) continue
                if (firstAllowed == 0) firstAllowed = end
                if (measure(start, end) > available) break
                lastFit = end
                if (analysis.words[offsets[end]]) lastWord = end
                if (analysis.preferred[offsets[end]]) lastPreferred = end
                if (fittingSpaces?.get(end) == true) lastSpace = end
                if (forced?.get(end) == true) {
                    hardEnd = end
                    break
                }
            }
            val end = when {
                hardEnd > start -> hardEnd
                lastFit == itemCount -> itemCount
                lastSpace > start -> lastSpace
                lastPreferred > start -> lastPreferred
                lastWord > start -> lastWord
                lastFit > start -> lastFit
                else -> firstAllowed // One over-wide grapheme/atomic column must still advance.
            }
            ends += end
            start = end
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
        // Real source spaces are preferred boundaries; render-only autospace never enters this text.
        for (offset in 1 until source.length) {
            if (Character.isWhitespace(source[offset - 1]) || Character.isWhitespace(source[offset])) {
                preferred[offset] = true
            }
        }
        return Boundaries(lines, characters, wordBreaks, preferred, spaceEnds(source))
            .also { boundaryCache.put(source, it) }
    }

    /** Map real breakable-space positions to the end of their following source-text group. */
    private fun spaceEnds(source: String): IntArray? {
        var result: IntArray? = null
        var offset = 0
        while (offset < source.length) {
            if (!Character.isWhitespace(source[offset]) || isHardBreak(source[offset])) {
                offset++
                continue
            }
            val start = offset
            while (offset < source.length && Character.isWhitespace(source[offset]) && !isHardBreak(source[offset])) offset++
            val spaceEnd = offset
            while (offset < source.length && !Character.isWhitespace(source[offset]) && !isHardBreak(source[offset])) offset++
            if (start > 0 && spaceEnd < offset && !isHardBreak(source[start - 1])) {
                val ends = result ?: IntArray(source.length + 1).also { result = it }
                ends.fill(offset, start, spaceEnd + 1)
            }
        }
        return result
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
