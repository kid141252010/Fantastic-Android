package io.github.kid141252010.fantastic.lyrics

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class NativeTtmlParserTest {
    @Test
    fun rubyVoiceRetainsUntimedPlainTextAroundRubyContainers() = runBlocking {
        val parsed = parseNativeTtml(document(
            """
                <p>君の<span s:ruby="container"><span s:ruby="base">声</span><span s:ruby="textContainer"><span s:ruby="text">こえ</span></span></span>が聞こえる<span ttm:role="x-translation">I can hear you</span></p>
            """.trimIndent(),
        ), "ja")
        val line = parsed.lines.single()
        assertEquals("君の声が聞こえる", line.main.text)
        assertEquals(listOf("君の", "声", "が聞こえる"), line.main.tokens.map { it.text })
        assertEquals(ParsedToken(0L, 0L, "君の"), line.main.tokens.first())
        assertEquals(listOf(LyricRubySegment(0L, 0L, "こえ")), line.main.tokens[1].ruby)
        assertEquals("None", parsed.timing)
    }

    @Test
    fun rubyBaseContainerPreservesBaseTextInTextAndToken() = runBlocking {
        val parsed = parseNativeTtml(document(
            """
                <p><span s:ruby="container"><span s:ruby="baseContainer"><span s:ruby="base">東</span><span s:ruby="base">京</span></span><span s:ruby="textContainer"><span s:ruby="text">とうきょう</span></span></span></p>
            """.trimIndent(),
        ), "ja")
        val line = parsed.lines.single()
        assertEquals("東京", line.main.text)
        assertEquals("東京", line.main.tokens.single().text)
        assertEquals("とうきょう", line.main.tokens.single().ruby.single().text)
    }

    @Test
    fun untimedRubyWithoutParagraphTimingDoesNotInferWordTiming() = runBlocking {
        val parsed = parseNativeTtml(document(
            """
                <p><span s:ruby="container"><span s:ruby="base">恋</span><span s:ruby="textContainer"><span s:ruby="text">こい</span></span></span></p>
            """.trimIndent(),
        ), "ja")
        assertEquals("None", parsed.timing)
    }

    @Test
    fun untimedRubyWithParagraphTimingInfersLineTiming() = runBlocking {
        val parsed = parseNativeTtml(document(
            """
                <p begin="2" end="4"><span s:ruby="container"><span s:ruby="base">恋</span><span s:ruby="textContainer"><span s:ruby="text">こい</span></span></span></p>
            """.trimIndent(),
        ), "ja")
        assertEquals("Line", parsed.timing)
    }

    @Test
    fun rubyReadingWithOwnTimingInfersWordTiming() = runBlocking {
        val parsed = parseNativeTtml(document(
            """
                <p><span s:ruby="container"><span s:ruby="base">恋</span><span s:ruby="textContainer"><span s:ruby="text" begin="1.2" end="1.8">こい</span></span></span></p>
            """.trimIndent(),
        ), "ja")
        assertEquals("Word", parsed.timing)
    }

    @Test
    fun rubyContainersWithOwnTimingInferWordTiming() = runBlocking {
        val parsed = parseNativeTtml(document(
            """
                <p begin="2" end="8"><span s:ruby="container" begin="3" end="4"><span s:ruby="base">恋</span><span s:ruby="textContainer"><span s:ruby="text">こい</span></span></span><span s:ruby="container" begin="5" end="6"><span s:ruby="base">文</span><span s:ruby="textContainer"><span s:ruby="text">ぶみ</span></span></span></p>
            """.trimIndent(),
        ), "ja")
        assertEquals("Word", parsed.timing)
        assertEquals(listOf(
            ParsedToken(3_000L, 4_000L, "恋", ruby = listOf(LyricRubySegment(3_000L, 4_000L, "こい"))),
            ParsedToken(5_000L, 6_000L, "文", ruby = listOf(LyricRubySegment(5_000L, 6_000L, "ぶみ"))),
        ), parsed.lines.single().main.tokens)
    }

    @Test
    fun rubyReadingAndContainerCanSupplyOppositeTimingBounds() = runBlocking {
        for ((containerTiming, readingTiming) in listOf("end=\"4\"" to "begin=\"3\"", "begin=\"3\"" to "end=\"4\"")) {
            val parsed = parseNativeTtml(document(
                """
                    <p begin="2" end="8"><span s:ruby="container" $containerTiming><span s:ruby="base">恋</span><span s:ruby="textContainer"><span s:ruby="text" $readingTiming>こい</span></span></span></p>
                """.trimIndent(),
            ), "ja")
            assertEquals("Word", parsed.timing)
            assertEquals(listOf(ParsedToken(3_000L, 4_000L, "恋", ruby = listOf(LyricRubySegment(3_000L, 4_000L, "こい")))),
                parsed.lines.single().main.tokens)
        }
    }

    @Test
    fun rubySamplePreservesBaseTextWordTimingAndLineAnnotations() = runBlocking {
        val parsed = parseNativeTtml(document(
            """
                <p begin="29.573" end="35.568" itunes:key="L1"><span tts:ruby="container"><span tts:ruby="base">手</span><span tts:ruby="textContainer"><span tts:ruby="text" begin="29.573" end="29.980">て</span></span></span><span begin="29.980" end="30.753">を</span><span begin="30.753" end="31.593">つ</span><span begin="31.593" end="32.000">な</span><span begin="32.000" end="32.403">い</span><span begin="32.403" end="32.780">で</span><span tts:ruby="container"><span tts:ruby="base">歩</span><span tts:ruby="textContainer"><span tts:ruby="text" begin="32.780" end="34.053">ある</span></span></span><span begin="34.053" end="34.443">く</span><span begin="34.443" end="34.703">こ</span><span begin="34.703" end="35.568">と</span><span ttm:role="x-translation">牵着手并肩同行</span><span ttm:role="x-roman">te o tsunaide aruku koto</span></p>
            """.trimIndent(),
        ), "zh-Hans")
        val expected = listOf(
            ParsedToken(29_573L, 29_980L, "手", ruby = listOf(LyricRubySegment(29_573L, 29_980L, "て"))),
            ParsedToken(29_980L, 30_753L, "を"),
            ParsedToken(30_753L, 31_593L, "つ"),
            ParsedToken(31_593L, 32_000L, "な"),
            ParsedToken(32_000L, 32_403L, "い"),
            ParsedToken(32_403L, 32_780L, "で"),
            ParsedToken(32_780L, 34_053L, "歩", ruby = listOf(LyricRubySegment(32_780L, 34_053L, "ある"))),
            ParsedToken(34_053L, 34_443L, "く"),
            ParsedToken(34_443L, 34_703L, "こ"),
            ParsedToken(34_703L, 35_568L, "と"),
        )
        val line = parsed.lines.single()
        assertEquals("Word", parsed.timing)
        assertEquals(29_573L, line.begin)
        assertEquals(35_568L, line.end)
        assertEquals(10, line.main.tokens.size)
        assertEquals(expected, line.main.tokens)
        assertEquals("手をつないで歩くこと", line.main.tokens.joinToString("") { it.text })
        assertEquals("手をつないで歩くこと", line.main.text)
        assertEquals("牵着手并肩同行", line.main.translation)
        assertEquals("te o tsunaide aruku koto", line.main.pronunciation)

        val rendered = parsed.toLyricSong().lines.single()
        assertEquals("手をつないで歩くこと", rendered.main.text)
        assertEquals(expected.map { LyricToken(it.begin, it.end, it.text, ruby = it.ruby) }, rendered.main.tokens)
        assertEquals("牵着手并肩同行", rendered.main.translation)
        assertEquals("te o tsunaide aruku koto", rendered.main.pronunciation)
    }

    @Test
    fun ordinaryWordSpansKeepExistingTimingWhitespaceAndNestedText() = runBlocking {
        val parsed = parseNativeTtml(document(
            """
                <p begin="1" end="4"><span begin="1.000" end="1.500">Hello</span> <span begin="1.500" end="2.000">wor<span>ld</span></span><span>!</span><span ttm:role="x-translation">你好世界</span><span ttm:role="x-roman">hello world</span></p>
            """.trimIndent(),
        ), "zh-Hans")
        val line = parsed.lines.single()
        assertEquals(listOf(
            ParsedToken(1_000L, 1_500L, "Hello"),
            ParsedToken(0L, 0L, " ", whitespace = true),
            ParsedToken(1_500L, 2_000L, "world"),
            ParsedToken(0L, 0L, "!"),
        ), line.main.tokens)
        assertEquals("Hello world!", line.main.text)
        assertEquals("你好世界", line.main.translation)
        assertEquals("hello world", line.main.pronunciation)

        val rendered = parsed.toLyricSong().lines.single()
        assertEquals(listOf(
            LyricToken(1_000L, 1_500L, "Hello "),
            LyricToken(1_500L, 2_000L, "world"),
            LyricToken(0L, 0L, "!"),
        ), rendered.main.tokens)
        assertEquals("Hello world!", rendered.main.text)
        assertEquals("你好世界", rendered.main.translation)
        assertEquals("hello world", rendered.main.pronunciation)
    }

    @Test
    fun multipleRubySegmentsRetainOrderAndDefineTheWholeWordInterval() = runBlocking {
        val parsed = parseNativeTtml(document(
            """
                <p begin="1" end="5"><span s:ruby="container" begin="1" end="5"><span s:ruby="base">今日</span><span s:ruby="textContainer"><span s:ruby="text" begin="3" end="3.4">きょ</span><span s:ruby="text" begin="2" end="4">う</span></span></span></p>
            """.trimIndent(),
        ), "ja")
        val expected = ParsedToken(2_000L, 4_000L, "今日", ruby = listOf(
            LyricRubySegment(3_000L, 3_400L, "きょ"),
            LyricRubySegment(2_000L, 4_000L, "う"),
        ))
        assertEquals(listOf(expected), parsed.lines.single().main.tokens)
        assertEquals("今日", parsed.lines.single().main.text)
        assertEquals(listOf(LyricToken(expected.begin, expected.end, expected.text, ruby = expected.ruby)),
            parsed.toLyricSong().lines.single().main.tokens)
    }

    @Test
    fun backgroundRubyUsesContainerThenLineTimingForMissingSegmentBounds() = runBlocking {
        val parsed = parseNativeTtml(document(
            """
                <p begin="10" end="20"><span begin="10" end="11">声</span><span ttm:role="x-bg"><span tts:ruby="container" begin="11" end="13"><span tts:ruby="base">音</span><span tts:ruby="textContainer"><span tts:ruby="text">おと</span></span></span><span tts:ruby="container"><span tts:ruby="base">空</span><span tts:ruby="textContainer"><span tts:ruby="text">そら</span></span></span><span tts:ruby="container" end="18"><span tts:ruby="base">海</span><span tts:ruby="textContainer"><span tts:ruby="text" begin="16">うみ</span></span></span></span></p>
            """.trimIndent(),
        ), "ja")
        val expected = listOf(
            ParsedToken(11_000L, 13_000L, "音", ruby = listOf(LyricRubySegment(11_000L, 13_000L, "おと"))),
            ParsedToken(10_000L, 20_000L, "空", ruby = listOf(LyricRubySegment(10_000L, 20_000L, "そら"))),
            ParsedToken(16_000L, 18_000L, "海", ruby = listOf(LyricRubySegment(16_000L, 18_000L, "うみ"))),
        )
        val line = parsed.lines.single()
        assertEquals("声", line.main.text)
        assertEquals(listOf(ParsedToken(10_000L, 11_000L, "声")), line.main.tokens)
        assertEquals("音空海", line.background.text)
        assertEquals(expected, line.background.tokens)
        assertEquals(expected.map { LyricToken(it.begin, it.end, it.text, ruby = it.ruby) },
            parsed.toLyricSong().lines.single().background.tokens)
    }

    @Test
    fun serializedTokensDefaultMissingRubyToEmptyAndPreserveTimedSegments() {
        val legacy = Json.decodeFromString<LyricToken>("""{"begin":1000,"end":2000,"text":"音"}""")
        assertEquals(LyricToken(1_000L, 2_000L, "音"), legacy)
        assertEquals(emptyList<LyricRubySegment>(), legacy.ruby)

        val token = legacy.copy(ruby = listOf(LyricRubySegment(1_000L, 2_000L, "おと")))
        assertEquals(token, Json.decodeFromString<LyricToken>(Json.encodeToString(token)))
    }

    private fun document(paragraphs: String): String = """
        <tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" xmlns:ttm="http://www.w3.org/ns/ttml#metadata" xmlns:tts="http://www.w3.org/ns/ttml#styling" xmlns:s="http://www.w3.org/ns/ttml#styling"><body><div>$paragraphs</div></body></tt>
    """.trimIndent()
}
