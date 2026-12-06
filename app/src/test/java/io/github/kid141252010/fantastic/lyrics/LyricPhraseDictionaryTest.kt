package io.github.kid141252010.fantastic.lyrics

import io.github.kid141252010.fantastic.data.LyricPhraseDictionaryCodec
import io.github.kid141252010.fantastic.data.LyricPhraseFile
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricPhraseDictionaryTest {
    @Test
    fun aFittingPhraseMovesWholeToTheNextRowEvenWhenItCostsAnotherRow() {
        assertEquals(listOf("前", "星辰大海", "后"), textRows("前星辰大海后", listOf("星辰大海"), 4f))
    }

    @Test
    fun multiplePhrasesRemainAtomicInTheSameSentence() {
        assertEquals(listOf("看", "星辰大海", "与月光"), textRows("看星辰大海与月光", listOf("星辰大海", "月光"), 4f))
    }

    @Test
    fun overlappingPhrasesChooseTheLongestMatchAtTheSameStart() {
        val matcher = LyricPhraseMatcher.build(listOf("世界", "世界尽头", "尽头世界"))
        assertArrayEquals(intArrayOf(0, 4, 4, 6), matcher.spans("世界尽头世界"))
        assertEquals(listOf("去", "世界尽头", "世界"), textRows("去世界尽头世界", listOf("世界", "世界尽头"), 4f))
    }

    @Test
    fun phraseWiderThanTheLineFallsBackWithoutOverflowOrStalling() {
        assertEquals(listOf("星辰", "大海"), textRows("星辰大海", listOf("星辰大海"), 2f))
    }

    @Test
    fun overwidePhraseFallbackNeverCutsAnEmojiGrapheme() {
        val text = "A👩‍🚀海"
        val characters = intArrayOf(0, 1, 6, 7)
        val cuts = LyricPhraseWrapPlanner.lineBreakOffsets(
            text, intArrayOf(0, 1, 7), characters, LyricPhraseMatcher.build(listOf("👩‍🚀海")).spans(text),
        ) { start, end -> characters.binarySearch(end) - characters.binarySearch(start) <= 1 }
        assertArrayEquals(characters, cuts)
    }

    @Test
    fun latinPhrasesRequireUnicodeWordBoundariesAndMatchCaseInsensitively() {
        val matcher = LyricPhraseMatcher.build(listOf("in"))
        assertArrayEquals(intArrayOf(7, 9), matcher.spans("inside in"))
        assertArrayEquals(intArrayOf(13, 15), matcher.spans("begin inside IN."))
        assertArrayEquals(intArrayOf(4, 6), matcher.spans("in\u0301 in"))
        assertTrue(matcher.spans("within in2 in_").isEmpty())
    }

    @Test
    fun disablingPhraseProtectionRestoresOrdinaryGreedyRows() {
        assertEquals(listOf("前星辰大", "海后"), textRows("前星辰大海后", emptyList(), 4f))
    }

    @Test
    fun explicitNewlinesRemainMandatory() {
        assertEquals(listOf("星辰\n", "大海"), textRows("星辰\n大海", listOf("星辰", "大海"), 10f))
    }

    @Test
    fun timedColumnsKeepTheOriginalTokensTimingsPronunciationAndRuby() {
        val tokens = listOf(
            LyricToken(5, 10, "前"), LyricToken(10, 20, "星", pronunciation = "xing"),
            LyricToken(20, 30, "辰"), LyricToken(30, 40, "大"),
            LyricToken(40, 50, "海", ruby = listOf(LyricRubySegment(40, 50, "hai"))), LyricToken(50, 60, "后"),
        )
        val source = "前星辰大海后"
        val rows = LyricLineBreakPlanner.planRows(
            tokens.mapIndexed { index, _ -> LyricLineBreakPlanner.Column(1f, 0f, index + 1) },
            4f, source, .55f, cjkBoundaries(source), LyricPhraseMatcher.build(listOf("星辰大海")).spans(source),
        ).map { tokens.subList(it.start, it.endExclusive) }
        assertEquals(listOf("前", "星辰大海", "后"), rows.map { row -> row.joinToString("") { it.text } })
        val laidOut = rows.flatten()
        assertEquals(listOf(5L to 10L, 10L to 20L, 20L to 30L, 30L to 40L, 40L to 50L, 50L to 60L),
            laidOut.map { it.begin to it.end })
        assertEquals("xing", laidOut[1].pronunciation)
        assertEquals(listOf(LyricRubySegment(40, 50, "hai")), laidOut[4].ruby)
        for (index in tokens.indices) assertSame(tokens[index], laidOut[index])
    }

    @Test
    fun annotationColumnWidthsAlsoTriggerTheOverwideFallback() {
        val source = "前星辰大海后"
        val widths = listOf(1f, 2f, 2f, 2f, 2f, 1f)
        val rows = LyricLineBreakPlanner.planRows(
            widths.mapIndexed { index, width -> LyricLineBreakPlanner.Column(width, 0f, index + 1) },
            4f, source, .55f, cjkBoundaries(source), LyricPhraseMatcher.build(listOf("星辰大海")).spans(source),
        )
        assertEquals(listOf("前星", "辰大", "海后"), rows.map { source.substring(it.start, it.endExclusive) })
        assertTrue(rows.all { row -> widths.subList(row.start, row.endExclusive).sum() <= 4f })
    }

    @Test
    fun plainTextUsesTheSameMandatoryCutsAndOverwideFallback() {
        assertEquals(listOf("前", "星辰大海", "后"), plainRows("前星辰大海后", listOf("星辰大海"), 4))
        assertEquals(listOf("星辰", "大海"), plainRows("星辰大海", listOf("星辰大海"), 2))
    }

    @Test
    fun preparedMatchesCoverLongSongsAndRebuildFromTheNewDictionary() = runBlocking {
        val song = LyricSong(lines = (0..299).map { index ->
            LyricLine(index * 10L, index * 10L + 10L, LyricVoice(text = "第${index}星辰大海"))
        })
        val first = LyricPhraseMatcher.build(listOf("星辰大海")).prepare(song)
        assertArrayEquals(intArrayOf(2, 6), first.spans("第0星辰大海"))
        assertArrayEquals(intArrayOf(4, 8), first.spans("第299星辰大海"))
        val updated = LyricPhraseMatcher.build(listOf("大海")).prepare(song)
        assertArrayEquals(intArrayOf(4, 6), updated.spans("第0星辰大海"))
    }

    @Test
    fun preparedTokenSlicesKeepSourceRelativeOffsets() = runBlocking {
        val song = LyricSong(lines = listOf(LyricLine(0, 100, LyricVoice(tokens = listOf(
            LyricToken(0, 50, "前星", pronunciation = "front star"), LyricToken(50, 100, "辰大海后"),
        )))))
        val prepared = LyricPhraseMatcher.build(listOf("星辰大海")).prepare(song)
        assertArrayEquals(intArrayOf(1, 5), prepared.spans("前星辰大海后"))
        assertArrayEquals(intArrayOf(0, 3), prepared.spans("前星辰大海后", 2, 6))
    }

    @Test
    fun textStorageTrimsDeduplicatesAndSkipsBomBlankAndCommentLines() {
        assertEquals(listOf("星辰大海", "Moon light"), LyricPhraseDictionaryCodec.parseText(
            "\uFEFF# comment\r\n  星辰大海  \r\n\r\n星辰大海\n Moon light \n",
        ))
        val (added, duplicates) = LyricPhraseDictionaryCodec.appendUnique(
            listOf("Hello"), listOf(" hello ", "World", "WORLD", "  "),
        )
        assertEquals(listOf("World"), added)
        assertEquals(2, duplicates)
        assertThrows(IllegalArgumentException::class.java) { LyricPhraseDictionaryCodec.validatePhrase("a\nb") }
    }

    @Test
    fun jsonImportsRoundTripAndRejectMalformedOrUnsupportedDocuments() {
        assertEquals(listOf("星辰大海", "hello"), LyricPhraseDictionaryCodec.parseImport(
            LyricPhraseDictionaryCodec.exportJson(listOf("星辰大海", "hello"), 123L),
        ))
        assertThrows(IllegalArgumentException::class.java) { LyricPhraseDictionaryCodec.parseImport("{broken") }
        assertThrows(IllegalArgumentException::class.java) {
            LyricPhraseDictionaryCodec.parseImport("""{"version":2,"updatedAt":0,"phrases":[]}""")
        }
    }

    @Test
    fun atomicStorageDeduplicatesAndARejectedWritePreservesTheExistingFile() = withTemporaryDirectory { parent ->
        val file = File(parent, "custom_phrase_dict.txt")
        LyricPhraseFile.write(file, listOf("星辰大海", "星辰大海", "hello"))
        assertEquals(listOf("星辰大海", "hello"), LyricPhraseFile.read(file).phrases)
        assertThrows(IllegalArgumentException::class.java) { LyricPhraseFile.write(file, listOf("broken\nphrase")) }
        assertEquals(listOf("星辰大海", "hello"), LyricPhraseFile.read(file).phrases)
        assertFalse(File(parent, "custom_phrase_dict.txt.tmp").exists())
        LyricPhraseFile.write(file, listOf("新的短语"))
        assertEquals(listOf("新的短语"), LyricPhraseFile.read(file).phrases)
    }

    @Test
    fun malformedUtf8AndUnreadableFilesAreReportedWithoutChangingTheSource() = withTemporaryDirectory { parent ->
        val malformed = File(parent, "broken.txt")
        val original = byteArrayOf(0xc3.toByte(), 0x28)
        malformed.writeBytes(original)
        val read = LyricPhraseFile.read(malformed)
        assertTrue(read.phrases.isEmpty())
        assertNotNull(read.failure)
        assertArrayEquals(original, malformed.readBytes())
        assertNotNull(LyricPhraseFile.read(parent).failure)
        assertEquals(emptyList<String>(), LyricPhraseFile.read(File(parent, "missing.txt")).phrases)
    }

    private fun cjkBoundaries(source: String): LyricLineBreakPlanner.Boundaries {
        val cuts = IntArray(source.length + 1) { it }
        return LyricLineBreakPlanner.Boundaries(cuts, cuts, BooleanArray(cuts.size), BooleanArray(cuts.size), null)
    }

    private fun textRows(source: String, phrases: List<String>, width: Float): List<String> =
        LyricLineBreakPlanner.planRows(
            source.mapIndexed { index, char -> LyricLineBreakPlanner.Column(if (char == '\n') 0f else 1f, 0f, index + 1) },
            width, source, .55f, cjkBoundaries(source), LyricPhraseMatcher.build(phrases).spans(source),
        ).map { source.substring(it.start, it.endExclusive) }

    private fun plainRows(source: String, phrases: List<String>, width: Int): List<String> {
        val analysis = cjkBoundaries(source)
        val offsets = LyricPhraseWrapPlanner.lineBreakOffsets(
            source, analysis.lines, analysis.characters, LyricPhraseMatcher.build(phrases).spans(source),
        ) { start, end -> end - start <= width }
        val ends = LyricLineBreakPlanner.chooseEnds(offsets, width.toFloat(), .55f, analysis) { start, end ->
            (offsets[end] - offsets[start]).toFloat()
        }
        var start = 0
        return ends.map { end -> source.substring(offsets[start], offsets[end]).also { start = end } }
    }

    private fun withTemporaryDirectory(block: (File) -> Unit) {
        val parent = java.nio.file.Files.createTempDirectory("lyric-phrase-dictionary").toFile()
        try { block(parent) } finally { parent.deleteRecursively() }
    }
}
