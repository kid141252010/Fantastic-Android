package io.github.kid141252010.fantastic.playback

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleReplayCacheTest {
    private val key = AppleReplayKey("song", "alac", "alac", 48_000, 24, "session-1")
    private val first = AppleReplayBlock(100, 104, 0, 1_000)
    private val second = AppleReplayBlock(104, 108, 1_000, 2_000)
    private val third = AppleReplayBlock(108, 112, 2_000, 3_000)

    @Test
    fun rewindSkipsNetworkAuthorizationAndDecryptionButUncoveredSeekLoads() = runBlocking {
        val diagnostics = mutableListOf<Pair<Int, AppleReplayBlock?>>()
        val cache = AppleReplayCache(key, 12) { reason, block -> diagnostics += reason to block }
        val origin = Origin()
        val blocks = listOf(first, second, third)
        fun reader(): suspend (Long) -> AppleReplayRead = { position ->
            val block = blocks.last { it.startMs <= position }
            cache.readOrLoad(key, block) { origin.load(block) }
        }

        val playback = reader()
        val initial = playback(0)
        assertArrayEquals(byteArrayOf(100, 101, 102, 103), initial.bytes)
        assertFalse(initial.hit)
        assertFalse(playback(1_500).hit)
        val beforeRewind = origin.counts()

        val afterSeek = reader()
        val replay = afterSeek(300)
        assertTrue(replay.hit)
        assertSame(initial.bytes, replay.bytes)
        assertEquals(beforeRewind, origin.counts())
        assertEquals(0 to first, diagnostics.last())

        val uncovered = afterSeek(2_000)
        assertFalse(uncovered.hit)
        assertArrayEquals(byteArrayOf(108, 109, 110, 111), uncovered.bytes)
        assertEquals(listOf(3, 3, 3), origin.counts())
        assertEquals(1 to null, diagnostics.last())
    }

    @Test
    fun differentSongQualityOrSessionCannotReuseOrPoisonExistingAudio() = runBlocking {
        val diagnostics = mutableListOf<Int>()
        val cache = AppleReplayCache(key, 8) { reason, _ -> diagnostics += reason }
        val origin = Origin()
        val expected = cache.readOrLoad(key, first) { origin.load(first) }.bytes

        for (other in listOf(key.copy(song = "other"), key.copy(group = "hires"), key.copy(session = "session-2"))) {
            val unrelated = cache.readOrLoad(other, first) { byteArrayOf(1, 2, 3, 4) }
            assertFalse(unrelated.hit)
            assertEquals(2, diagnostics.last())
            assertFalse(cache.contains(other, first))
        }
        assertSame(expected, cache.readOrLoad(key, first) { error("existing audio was overwritten") }.bytes)
    }

    @Test
    fun truncatedOrOverlappingBlocksCannotSatisfyAnUncoveredBoundary() = runBlocking {
        val diagnostics = mutableListOf<Pair<Int, AppleReplayBlock?>>()
        val cache = AppleReplayCache(key, 8) { reason, block -> diagnostics += reason to block }
        val origin = Origin()
        cache.readOrLoad(key, first) { byteArrayOf(1, 2, 3) }
        assertFalse(cache.readOrLoad(key, first) { origin.load(first) }.hit)
        val partialOverlap = AppleReplayBlock(102, 106, 500, 1_500)
        val loaded = cache.readOrLoad(key, partialOverlap) { origin.load(partialOverlap) }
        assertArrayEquals(byteArrayOf(102, 103, 104, 105), loaded.bytes)
        assertFalse(loaded.hit)
        assertEquals(4 to first, diagnostics.last())
        assertEquals(listOf(2, 2, 2), origin.counts())
    }

    @Test
    fun closingClearsOnlyThatPreparationAndPreventsLateWrites() = runBlocking {
        val diagnostics = mutableListOf<Int>()
        val cache = AppleReplayCache(key, 8) { reason, _ -> diagnostics += reason }
        val otherKey = key.copy(session = "session-2")
        val other = AppleReplayCache(otherKey, 8) { _, _ -> }
        val origin = Origin()
        val expected = other.readOrLoad(otherKey, first) { origin.load(first) }.bytes

        cache.readOrLoad(key, first) {
            cache.close()
            origin.load(first)
        }
        assertFalse(cache.contains(key, first))
        assertFalse(cache.readOrLoad(key, first) { origin.load(first) }.hit)
        assertEquals(3, diagnostics.last())
        assertFalse(cache.contains(key, first))
        assertSame(expected, other.readOrLoad(otherKey, first) { error("unrelated cache was cleared") }.bytes)
    }

    @Test
    fun overflowEvictsLeastRecentlyReplayedBlock() = runBlocking {
        val cache = AppleReplayCache(key, 8) { _, _ -> }
        val origin = Origin()
        cache.readOrLoad(key, first) { origin.load(first) }
        cache.readOrLoad(key, second) { origin.load(second) }
        assertTrue(cache.readOrLoad(key, first) { error("first block missing") }.hit)
        cache.readOrLoad(key, third) { origin.load(third) }

        assertTrue(cache.contains(key, first))
        assertTrue(cache.contains(key, third))
        assertFalse(cache.readOrLoad(key, second) { origin.load(second) }.hit)
        assertEquals(listOf(4, 4, 4), origin.counts())
    }

    private class Origin {
        private var network = 0
        private var authorization = 0
        private var decryption = 0

        fun load(block: AppleReplayBlock): ByteArray = decrypt(fetch(block), authorize())

        fun counts(): List<Int> = listOf(network, authorization, decryption)

        private fun fetch(block: AppleReplayBlock): ByteArray {
            network++
            return ByteArray((block.endByte - block.startByte).toInt()) { (block.startByte.toInt() + it xor 7).toByte() }
        }

        private fun authorize(): Int {
            authorization++
            return 7
        }

        private fun decrypt(bytes: ByteArray, fixtureMask: Int): ByteArray {
            decryption++
            for (i in bytes.indices) bytes[i] = (bytes[i].toInt() xor fixtureMask).toByte()
            return bytes
        }
    }
}
