package io.github.kid141252010.fantastic.playback

import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleSegmentWindowTest {
    @Test
    fun controlledTransferProcessingWorkloadOverlapsWithoutDelayingFirstSegment() = runBlocking {
        // c2f3f2c's initial playback read completed transport + processing before fill().
        // Two segments isolate that initial scheduling bubble; this is not a native/CDN benchmark.
        val before = Source(count = 2, transferMs = { 100L }, processMs = 120L)
        val startBefore = System.nanoTime()
        before.read(0, {}, {})
        val firstBefore = elapsedMs(startBefore)
        val tailBefore = async(Dispatchers.IO) { before.read(1, {}, {}) }
        val waitBefore = System.nanoTime()
        tailBefore.await()
        val secondBefore = elapsedMs(waitBefore)

        val after = Source(count = 2, transferMs = { 100L }, processMs = 120L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val window = AppleSegmentWindow(after, scope, AppleSegmentPriority.Playback)
        try {
            val startAfter = System.nanoTime()
            assertEquals(0, window.read(0)[0].toInt())
            val firstAfter = elapsedMs(startAfter)
            val waitAfter = System.nanoTime()
            assertEquals(1, window.read(1)[0].toInt())
            val secondAfter = elapsedMs(waitAfter)
            assertTrue(after.events.indexOf("transfer:1") < after.events.indexOf("processed:0"))
            assertEquals(listOf(0, 1), after.processingOrder.toList())
            assertEquals(1, after.peakProcessing.get())
            assertEquals(2, before.transfers.get())
            assertEquals(2, after.transfers.get())
            assertEquals(2, after.processed.get())
            assertTrue(after.peakWindowBytes <= APPLE_ALAC_SEGMENT_BUFFER_BYTES)
            println("SCHEDULING workload=2x(range100ms+process120ms) " +
                "beforeFirstMs=$firstBefore afterFirstMs=$firstAfter " +
                "beforeSecondWaitMs=$secondBefore afterSecondWaitMs=$secondAfter " +
                "beforeRanges=${before.transfers} afterRanges=${after.transfers} " +
                "beforeProcessing=${before.processed} afterProcessing=${after.processed} " +
                "peakWindowBytes=${after.peakWindowBytes} peakProcessing=${after.peakProcessing}")
        } finally {
            window.close()
            scope.cancel()
        }
    }

    @Test
    fun slowNonFirstRangeCannotHoldFirstAndFastLaterRangesCannotOvertakeProcessing() = runBlocking {
        val tail = CompletableDeferred<Unit>()
        val source = Source(count = 4, beforeTransfer = { if (it == 1) tail.await() })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val window = AppleSegmentWindow(source, scope, AppleSegmentPriority.Playback)
        try {
            assertEquals(0, withTimeout(2_000) { window.read(0) }[0].toInt())
            withTimeout(2_000) { source.transferred[2].await() }
            assertFalse(source.processingOrder.contains(2))
            tail.complete(Unit)
            for (index in 1..3) assertEquals(index, window.read(index)[0].toInt())
            assertEquals(listOf(0, 1, 2, 3), source.processingOrder.toList())
            assertEquals(1, source.peakProcessing.get())
        } finally {
            tail.complete(Unit)
            window.close()
            scope.cancel()
        }
    }

    @Test
    fun cacheReplayAcrossNewWindowsHasNoPrefetchAndPartialReplayLoadsOnlyMissingInterval() = runBlocking {
        val session = AppleReplaySession(1, 1, "account")
        val cache = AppleReplayCache<Unit>(1_024).also { it.updateSession(session) }
        suspend fun consume(song: String, indices: List<Int>): Pair<Source, List<ByteArray>> {
            val source = Source(count = 3, cache = cache, session = session, song = song)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val window = AppleSegmentWindow(source, scope, AppleSegmentPriority.Playback)
            try { return source to indices.map { window.read(it) } }
            finally { window.close(); scope.cancel() }
        }
        val (_, original) = consume("A", listOf(0, 1, 2))
        consume("B", listOf(0))
        val (replay, returned) = consume("A", listOf(0, 1, 2))
        original.indices.forEach { assertSame(original[it], returned[it]) }
        assertEquals(0, replay.preparations)
        assertEquals(0, replay.transfers.get())
        assertEquals(0, replay.processed.get())
        // Cache one interval only: a hit must not start remote work for its uncached neighbor.
        val small = AppleReplayCache<Unit>(1_024).also { it.updateSession(session) }
        val key = Source.key("P")
        small.remember(session, key, Source.block(0), ByteArray(4))
        val partial = Source(count = 2, cache = small, session = session, song = "P")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val window = AppleSegmentWindow(partial, scope, AppleSegmentPriority.Playback)
        try {
            window.read(0)
            assertEquals(0, partial.transfers.get())
            window.read(1)
            assertEquals(1, partial.transfers.get())
            assertEquals(1, partial.processed.get())
            println("REPLAY full ranges=${replay.transfers} processing=${replay.processed} preparation=${replay.preparations} " +
                "partialRanges=${partial.transfers} partialProcessing=${partial.processed}")
        } finally { window.close(); scope.cancel() }
    }

    @Test
    fun resetCancelsOldQueuedRangesAndReleasesBudgetBeforeDistantSeek() = runBlocking {
        val source = Source(count = 8, beforeTransfer = { if (it in 1..4) CompletableDeferred<Unit>().await() })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val window = AppleSegmentWindow(source, scope, AppleSegmentPriority.Playback)
        try {
            window.read(0)
            withTimeout(2_000) { source.started[1].await() }
            withTimeout(2_000) { window.reset() }
            assertEquals(6, window.read(6)[0].toInt())
            assertEquals(7, window.read(7)[0].toInt())
            assertFalse(source.processingOrder.any { it in 1..4 })
            assertTrue(source.cancelled.get() > 0)
            assertEquals(listOf(0, 6, 7), source.processingOrder.toList())
            println("CANCEL staleProcessed=0 cancelledRanges=${source.cancelled} seekIndex=6")
        } finally { window.close(); scope.cancel() }
    }

    @Test
    fun bufferFullDoesNotWaitForPrefetchAndSerialOriginDoesNotStartEarly() = runBlocking {
        for ((bytes, lookahead) in listOf(APPLE_ALAC_SEGMENT_BUFFER_BYTES to 4, 4L to 1)) {
            val source = Source(count = 2, bytes = bytes, lanes = lookahead)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val window = AppleSegmentWindow(source, scope, AppleSegmentPriority.Playback)
            try {
                withTimeout(2_000) { window.read(0) }
                if (bytes == APPLE_ALAC_SEGMENT_BUFFER_BYTES) assertEquals(1, source.transfers.get())
                if (lookahead == 1) {
                    withTimeout(2_000) { source.transferred[1].await() }
                    assertTrue(source.events.indexOf("processed:0") < source.events.indexOf("transfer:1"))
                }
                assertEquals(1, window.read(1)[0].toInt())
                assertTrue(source.peakWindowBytes <= APPLE_ALAC_SEGMENT_BUFFER_BYTES)
            } finally { window.close(); scope.cancel() }
        }
    }

    @Test
    fun media3ResourceReadsShareWindowAndClosingSourceCancelsPendingWork() = runBlocking {
        val source = Source(count = 3, beforeTransfer = { if (it == 2) CompletableDeferred<Unit>().await() })
        val segments = AppleMedia3Segments(source)
        try {
            assertEquals(0, segments.read(0)[0].toInt())
            assertEquals(1, segments.read(1)[0].toInt())
            assertEquals(1, source.processingOrder.count { it == 1 })
            withTimeout(2_000) { source.started[2].await() }
            val pending = async { runCatching { segments.read(2) } }
            segments.close()
            assertTrue(withTimeout(2_000) { pending.await() }.isFailure)
        } finally { segments.close() }
    }

    @Test
    fun saturatedExplicitDownloadQueueLeavesPlaybackPermitsAndCancelsQueuedTicket() = runBlocking {
        val held = CompletableDeferred<Unit>()
        val allDownloadsActive = CompletableDeferred<Unit>()
        val admitted = AtomicInteger()
        val downloads = (0 until APPLE_RANGE_REQUESTS_BACKGROUND_MAX).map {
            async(Dispatchers.IO) {
                appleRangeAdmission.withRequest(AppleSegmentPriority.Download) {
                    if (admitted.incrementAndGet() == APPLE_RANGE_REQUESTS_BACKGROUND_MAX) allDownloadsActive.complete(Unit)
                    held.await()
                }
            }
        }
        try {
            withTimeout(2_000) { allDownloadsActive.await() }
            var staleStarted = false
            val queued = async(Dispatchers.IO) {
                appleRangeAdmission.withRequest(AppleSegmentPriority.Download) { staleStarted = true }
            }
            // Playback is admitted without releasing any of the 12 download permits.
            val playback = withTimeout(2_000) {
                appleRangeAdmission.withRequest(AppleSegmentPriority.Playback) { "playback" }
            }
            assertEquals("playback", playback)
            queued.cancel()
            queued.join()
            held.complete(Unit)
            downloads.awaitAll()
            assertFalse(staleStarted)
            println("PRIORITY downloadActive=${admitted.get()} playbackAdmitted=1 staleQueuedAdmitted=0")
        } finally { held.complete(Unit); downloads.forEach { it.cancel() }; downloads.forEach { it.join() } }
    }

    @Test
    fun queuedExportsCannotFillSerialProcessorAheadOfPlaybackAndCancelledWorkNeverRuns() = runBlocking {
        suspend fun run(prioritized: Boolean): Pair<List<String>, Long> {
            val actor = Mutex()
            val releaseFirst = CompletableDeferred<Unit>()
            val order = mutableListOf<String>()
            suspend fun process(name: String, priority: AppleSegmentPriority) {
                suspend fun rpc() = actor.withLock {
                    if (name == "download0") releaseFirst.await()
                    delay(40)
                    order += name
                }
                if (prioritized) appleSampleProcessing.withRequest(priority) { rpc() } else rpc()
            }
            val downloads = (0..2).map { index ->
                async(start = CoroutineStart.UNDISPATCHED) { process("download$index", AppleSegmentPriority.Download) }
            }
            val stale = async(start = CoroutineStart.UNDISPATCHED) { process("stale", AppleSegmentPriority.Download) }
            stale.cancel()
            stale.join()
            val playback = async(start = CoroutineStart.UNDISPATCHED) { process("playback", AppleSegmentPriority.Playback) }
            val started = System.nanoTime()
            releaseFirst.complete(Unit)
            playback.await()
            val waitMs = elapsedMs(started)
            downloads.awaitAll()
            return order.toList() to waitMs
        }
        val (before, beforeWait) = run(false)
        val (after, afterWait) = run(true)
        assertEquals(listOf("download0", "download1", "download2", "playback"), before)
        assertEquals(listOf("download0", "playback", "download1", "download2"), after)
        assertFalse(after.contains("stale"))
        println("PROCESSING_PRIORITY workload=3downloads+playback process40ms " +
            "beforePlaybackWaitMs=$beforeWait afterPlaybackWaitMs=$afterWait " +
            "beforePrecedingExports=${before.indexOf("playback")} afterPrecedingExports=${after.indexOf("playback")} " +
            "staleProcessed=0 peakProcessing=1")
    }

    @Test
    fun media3SeekCancelsOldGenerationBeforeRequestingDistantFragment() = runBlocking {
        val source = Source(count = 8, beforeTransfer = { if (it in 1..4) CompletableDeferred<Unit>().await() })
        val segments = AppleMedia3Segments(source)
        try {
            segments.read(0)
            withTimeout(2_000) { source.started[1].await() }
            segments.seek()
            assertEquals(6, withTimeout(2_000) { segments.read(6) }[0].toInt())
            assertEquals(7, segments.read(7)[0].toInt())
            withTimeout(2_000) { source.firstCancellation.await() }
            assertFalse(source.processingOrder.any { it in 1..4 })
            assertTrue(source.cancelled.get() > 0)
        } finally { segments.close() }
    }

    private fun elapsedMs(start: Long) = (System.nanoTime() - start) / 1_000_000L

    private class Source(
        override val count: Int,
        private val transferMs: (Int) -> Long = { 0L },
        private val processMs: Long = 0L,
        private val beforeTransfer: suspend (Int) -> Unit = {},
        private val bytes: Long = 4L,
        private val lanes: Int = 4,
        private val cache: AppleReplayCache<Unit>? = null,
        private val session: AppleReplaySession = AppleReplaySession(1, 1, "account"),
        private val song: String = "A",
    ) : AppleSegmentSource {
        val transfers = AtomicInteger()
        val processed = AtomicInteger()
        val cancelled = AtomicInteger()
        val firstCancellation = CompletableDeferred<Unit>()
        val peakProcessing = AtomicInteger()
        private val processing = AtomicInteger()
        private val nativeActor = Mutex()
        val events = Collections.synchronizedList(mutableListOf<String>())
        val processingOrder = Collections.synchronizedList(mutableListOf<Int>())
        val started = List(count) { CompletableDeferred<Unit>() }
        val transferred = List(count) { CompletableDeferred<Unit>() }
        var peakWindowBytes = 0L
        private val selection = AppleReplaySelection(song, "lossless", "auto")
        val preparations = if (cache != null && cache.prepared(session, selection) == null) 1 else 0
        private val preparation = AppleReplayPreparation(selection, key(song), Unit, 0)

        override fun length(index: Int) = bytes
        override fun lookahead() = lanes
        override fun healthy() {}
        override fun cached(index: Int) = cache?.contains(session, key(song), block(index)) == true
        override fun prioritize(index: Int) {}
        override fun releasePriority(index: Int) {}
        override fun trace(index: Int, queued: Int, heldBytes: Long, queuedBytes: Long, waitNanos: Long) {
            peakWindowBytes = maxOf(peakWindowBytes, heldBytes + queuedBytes)
        }

        override suspend fun read(index: Int, beforeProcessing: suspend () -> Unit,
            transportReady: suspend () -> Unit): AppleReplayRead {
            suspend fun load(): ByteArray {
                transfers.incrementAndGet()
                started[index].complete(Unit)
                try {
                    beforeTransfer(index)
                    delay(transferMs(index))
                    events += "transfer:$index"
                    transferred[index].complete(Unit)
                    transportReady()
                    beforeProcessing()
                    return nativeActor.withLock {
                        val active = processing.incrementAndGet()
                        peakProcessing.updateAndGet { maxOf(it, active) }
                        try {
                            delay(processMs)
                            processed.incrementAndGet()
                            processingOrder += index
                            events += "processed:$index"
                            ByteArray(bytes.toInt()) { index.toByte() }
                        } finally { processing.decrementAndGet() }
                    }
                } catch (error: kotlinx.coroutines.CancellationException) {
                    cancelled.incrementAndGet()
                    firstCancellation.complete(Unit)
                    throw error
                }
            }
            return cache?.readOrLoad(session, key(song), block(index), preparation) { load() }
                ?: AppleReplayRead(load(), false)
        }

        companion object {
            fun key(song: String) = AppleReplayKey(song, "alac", "alac", 48_000, 24, "2", 800_000)
            fun block(index: Int) = AppleReplayBlock(index * 4L, (index + 1) * 4L, index * 1_000L, (index + 1) * 1_000L)
        }
    }
}
