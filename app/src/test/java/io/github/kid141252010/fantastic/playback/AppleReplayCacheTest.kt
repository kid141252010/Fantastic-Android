package io.github.kid141252010.fantastic.playback

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleReplayCacheTest {
    private val session = AppleReplaySession(1, 1, "account")
    private val selection = AppleReplaySelection("1", "lossless", "auto")
    private val first = AppleReplayBlock(100, 104, 0, 1_000)
    private val second = AppleReplayBlock(104, 108, 1_000, 2_000)
    private val third = AppleReplayBlock(108, 112, 2_000, 3_000)
    private val key = AppleReplayKey("1", "alac", "alac", 48_000, 24, "2", 800_000)

    @Test
    fun songSwitchAndNewConsumerReuseImmediatelyWithoutNetworkAuthorizationOrDecryption() = runBlocking {
        val cache = cache(64)
        val origin = Origin()
        val a = Consumer(cache, session, selection, origin)
        val initial = a.read(first)
        assertFalse(initial.hit)
        // The first interval is published before EOF, close or a complete-track export.
        val concurrentReader = Consumer(cache, session, selection, origin)
        assertSame(initial.bytes, concurrentReader.read(first).bytes)
        a.close()
        concurrentReader.close()
        val b = Consumer(cache, session, selection.copy(song = "2"), origin)
        assertFalse(b.read(first).hit)
        b.close()
        origin.reset()

        val returnedA = Consumer(cache, session, selection, origin)
        val replay = returnedA.read(first)
        assertTrue(replay.hit)
        assertSame(initial.bytes, replay.bytes)
        assertArrayEquals(byteArrayOf(100, 101, 102, 103), replay.bytes)
        assertEquals(listOf(0, 0, 0), origin.counts())
        assertEquals(2, cache.diagnostics().intervals)
        println("A->B->A hit=1 network=0 authorization=0 decryption=0 cachedBytes=${cache.diagnostics().cachedBytes}")
    }

    @Test
    fun smallLimitEvictsOnlyLeastRecentlyReadIntervalAndRefetchesItOnDemand() = runBlocking {
        val cache = cache(12)
        val origin = Origin()
        val a = Consumer(cache, session, selection, origin)
        a.read(first)
        a.read(second)
        assertTrue(a.read(first).hit)
        val b = Consumer(cache, session, selection.copy(song = "2"), origin)
        b.read(first)
        // Each song retains two bytes of decoder metadata; 12 bytes can retain only two intervals here.
        assertTrue(cache.contains(session, key, first))
        assertFalse(cache.contains(session, key, second))
        assertTrue(cache.contains(session, key.copy(song = "2"), first))
        assertEquals(1L, cache.diagnostics().evictions)
        assertEquals(12L, cache.diagnostics().cachedBytes)
        a.close()
        b.close()
        origin.reset()

        val returnedA = Consumer(cache, session, selection, origin)
        assertTrue(returnedA.read(first).hit)
        assertEquals(listOf(0, 0, 0), origin.counts())
        assertFalse(returnedA.read(second).hit)
        assertEquals(listOf(1, 1, 1), origin.counts())
        assertTrue(cache.contains(session, key, first))
        assertTrue(cache.contains(session, key, second))
        assertTrue(cache.diagnostics().cachedBytes <= 12L)
        println("evicted interval hit=0 network=1 authorization=1 decryption=1 evictions=${cache.diagnostics().evictions}")
    }

    @Test
    fun pauseAndSameSessionDoNotClearButQualityEpochGenerationAndAccountCannotReuse() = runBlocking {
        val cache = cache(64)
        val origin = Origin()
        val a = Consumer(cache, session, selection, origin)
        a.read(first)
        a.close()
        cache.updateSession(session.copy())
        origin.reset()
        assertTrue(Consumer(cache, session, selection, origin).read(first).hit)
        assertEquals(listOf(0, 0, 0), origin.counts())
        val higher = Consumer(cache, session, selection.copy(quality = "hires"), origin)
        assertFalse(higher.read(first).hit)
        assertTrue(cache.contains(session, key, first))
        for (next in listOf(session.copy(epoch = 2), session.copy(generation = 2), session.copy(account = "other"))) {
            cache.updateSession(next)
            assertEquals(0L, cache.diagnostics().cachedBytes)
            assertFalse(cache.contains(next, key, first))
            assertNull(cache.prepared(next, selection))
            cache.remember(session, key, first, byteArrayOf(1, 2, 3, 4))
            assertFalse(cache.contains(next, key, first))
            assertFalse(Consumer(cache, next, selection, origin).read(first).hit)
        }
    }

    @Test
    fun completedOldSessionLoadCannotPublishAfterAccountChange() = runBlocking {
        val cache = cache(16)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val next = session.copy(generation = 2)
        val old = async {
            try {
                cache.readOrLoad(session, key, first) {
                    started.complete(Unit)
                    release.await()
                    byteArrayOf(1, 2, 3, 4)
                }
                false
            } catch (_: kotlinx.coroutines.CancellationException) { true }
        }
        started.await()
        cache.updateSession(next)
        release.complete(Unit)
        assertTrue(old.await())
        assertFalse(cache.contains(next, key, first))
        assertEquals(0L, cache.diagnostics().cachedBytes)
    }

    @Test
    fun exactBoundariesAndValidLengthAreRequiredAndOversizeDoesNotFlushExistingIntervals() = runBlocking {
        val cache = cache(8)
        cache.remember(session, key, first, byteArrayOf(1, 2, 3))
        assertFalse(cache.contains(session, key, first))
        cache.remember(session, key, first, byteArrayOf(1, 2, 3, 4))
        assertFalse(cache.contains(session, key, first.copy(startByte = 101)))
        assertFalse(cache.contains(session, key, first.copy(endMs = 2_000)))
        cache.remember(session, key, AppleReplayBlock(104, 116, 1_000, 4_000), ByteArray(12))
        assertTrue(cache.contains(session, key, first))
        assertEquals(4L, cache.diagnostics().cachedBytes)
        val origin = Origin()
        val partial = AppleReplayBlock(102, 106, 500, 1_500)
        assertFalse(cache.readOrLoad(session, key, partial) { origin.load(partial) }.hit)
        assertEquals(listOf(1, 1, 1), origin.counts())
        assertEquals(0L, cache.diagnostics().evictions)
    }

    @Test
    fun clearMetadataOmitsCredentialsAndRejectsMismatchedRefetchedLayoutAndWidevine() {
        val remote = track()
        val prepared = remote.replayPreparation(selection)!!
        val safe = prepared.value
        assertNull(safe.variant.url)
        assertNull(safe.media.playlistUrl)
        assertNull(safe.media.resourceUrl)
        assertNull(safe.media.sourceText)
        assertNull(safe.media.segments.first().keyUri)
        assertNull(safe.media.segments.first().keyKind)
        assertNull(safe.widevineUri)
        assertNull(safe.widevinePssh)
        assertTrue(safe.matchesReplayLayout(remote))
        assertFalse(safe.matchesReplayLayout(remote.copy(initBytes = byteArrayOf(2))))
        assertFalse(safe.matchesReplayLayout(remote.copy(variant = remote.variant.copy(sampleRate = 96_000))))
        assertFalse(safe.matchesReplayLayout(remote.copy(media = remote.media.copy(segments = listOf(
            remote.media.segments.first().copy(range = AppleByteRange(101, 104)),
        )))))
        assertNull(remote.copy(variant = remote.variant.copy(widevine = true)).replayPreparation(selection))
    }

    @Test
    fun prefetchAndDownloadPublishToSameCacheBeforePlaybackAndOnlyRealReadsPromoteLru() = runBlocking {
        val cache = cache(8)
        val origin = Origin()
        // fetchSegment uses the same readOrLoad for playback, prefetch and explicit download.
        val bytes = cache.readOrLoad(session, key, first) { origin.load(first) }.bytes
        cache.readOrLoad(session, key, second) { origin.load(second) }
        assertTrue(cache.contains(session, key, first)) // Lookahead probes do not mark audio recently played.
        cache.readOrLoad(session, key, third) { origin.load(third) }
        assertFalse(cache.contains(session, key, first))
        origin.reset()
        val read = cache.readOrLoad(session, key, third) { origin.load(third) }
        assertTrue(read.hit)
        assertEquals(listOf(0, 0, 0), origin.counts())
        assertArrayEquals(byteArrayOf(100, 101, 102, 103), bytes)
    }

    private fun cache(bytes: Long) = AppleReplayCache<AppleResolvedTrack>(bytes).also { it.updateSession(session) }

    private inner class Consumer(
        private val cache: AppleReplayCache<AppleResolvedTrack>,
        private val session: AppleReplaySession,
        private val selection: AppleReplaySelection,
        private val origin: Origin,
    ) {
        private var preparation: AppleReplayPreparation<AppleResolvedTrack>? = null
        private var closed = false

        suspend fun read(block: AppleReplayBlock): AppleReplayRead {
            check(!closed)
            val prepared = preparation ?: (cache.prepared(session, selection)
                ?: origin.prepare(selection)).also { preparation = it }
            return cache.readOrLoad(session, prepared.key, block, prepared) { origin.load(block) }
        }

        fun close() { closed = true; preparation = null }
    }

    private fun track(song: String = "1", quality: String = "lossless"): AppleResolvedTrack = AppleResolvedTrack(
        AppleVariant("https://example.invalid/media?token=fixture", if (quality == "hires") "hires" else "alac",
            "alac", 800_000, "2", 48_000, 24),
        AppleMediaPlaylist("https://example.invalid/playlist".toHttpUrl(), "https://example.invalid/audio".toHttpUrl(),
            song, AppleByteRange(0, 0), listOf(first, second, third).map { block ->
                AppleMediaSegment(AppleByteRange(block.startByte, block.endByte - 1L), block.startMs,
                    block.endMs - block.startMs, "fixture-key-uri", KeyKind.TRACK)
            }, 3_000, 112, "fixture remote playlist"),
        byteArrayOf(1), byteArrayOf(1), AppleAlacConfig(2, 24, 4096), null, null,
    )

    private inner class Origin {
        private var network = 0
        private var authorization = 0
        private var decryption = 0

        fun prepare(selection: AppleReplaySelection): AppleReplayPreparation<AppleResolvedTrack> {
            network++
            authorization++
            return track(selection.song, selection.quality).replayPreparation(selection)!!
        }

        fun load(block: AppleReplayBlock): ByteArray {
            network++
            authorization++
            val bytes = ByteArray((block.endByte - block.startByte).toInt()) { (block.startByte.toInt() + it xor 7).toByte() }
            decryption++
            for (i in bytes.indices) bytes[i] = (bytes[i].toInt() xor 7).toByte()
            return bytes
        }

        fun counts() = listOf(network, authorization, decryption)
        fun reset() { network = 0; authorization = 0; decryption = 0 }
    }
}
