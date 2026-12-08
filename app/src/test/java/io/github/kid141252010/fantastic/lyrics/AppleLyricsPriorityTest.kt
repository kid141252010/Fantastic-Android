package io.github.kid141252010.fantastic.lyrics

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleLyricsPriorityTest {
    @Test
    fun valid1412IsTheOnlyRequestedAndPublishedSource() = runBlocking {
        val primary = parsed("1412")
        val load = Load { source -> if (source == "1412") primary else error("Backup started before failure") }

        assertSame(primary, load.run())
        assertEquals(listOf("1412"), load.calls)
        assertEquals(listOf("1412"), load.published)
        assertEquals(listOf(primary), load.stored)
        assertEquals(listOf(Diagnostic("1412", 1)), load.diagnostics)
    }

    @Test
    fun primaryExceptionStartsIndependentBackupsAndCancelsTheLosers() = runBlocking {
        assertFallbackCancelsLosers(timeout = false)
    }

    @Test
    fun primaryTimeoutStartsIndependentBackupsAndCancelsTheLosers() = runBlocking {
        assertFallbackCancelsLosers(timeout = true)
    }

    @Test
    fun empty1412EnablesBackups() = runBlocking { assertInvalidPrimary("") }

    @Test
    fun blank1412EnablesBackups() = runBlocking { assertInvalidPrimary(" \n\t") }

    @Test
    fun nonTtml1412EnablesBackups() = runBlocking { assertInvalidPrimary("<html><body>not lyrics</body></html>") }

    @Test
    fun malformed1412EnablesBackups() = runBlocking { assertInvalidPrimary("<tt><body><div><p>broken</div>") }

    @Test
    fun ttmlWithoutLyricsEnablesBackups() = runBlocking { assertInvalidPrimary("<tt><body><div/></body></tt>") }

    @Test
    fun backupCacheNeverFlashesBeforeAvailable1412() = runBlocking {
        for (source in listOf("qq", "ncm", "AMLL", "apple")) {
            val primary = parsed("1412")
            lateinit var load: Load
            load = Load { requested ->
                assertTrue("No backup cache may be visible during 1412", load.published.isEmpty())
                if (requested == "1412") primary else error("Backup must not start")
            }
            assertSame(primary, load.run(CachedLyrics(source, parsed(source).song)))
            assertEquals(listOf("1412"), load.calls)
            assertEquals(listOf("1412"), load.published)
            assertEquals(listOf(primary), load.stored)
        }
    }

    @Test
    fun backupCacheIsPublishedOnlyAfterPrimaryFailureAndCanRefresh() = runBlocking {
        val events = mutableListOf<String>()
        val backup = parsed("qq")
        val loader = LyricsSourceLoader(5_000, request = { source ->
            events += "request:$source"
            if (source == "1412") null else if (source == "qq") backup else null
        }, report = { source, result, _ -> events += "result:$source:$result" })

        assertSame(backup, loader.loadApple(CachedLyrics("ncm", parsed("ncm").song),
            publishCached = { events += "publish:${it.source}" },
            publishResolved = { events += "publish:${it.source}" }))
        assertTrue(events.indexOf("result:1412:2") < events.indexOf("publish:ncm"))
        assertTrue(events.indexOf("publish:ncm") < events.indexOf("request:community"))
        assertEquals(listOf("publish:ncm", "publish:qq"), events.filter { it.startsWith("publish:") })
    }

    @Test
    fun backupTimeoutDoesNotBlockAnotherBackupSuccess() = runBlocking {
        val timedOut = CompletableDeferred<Unit>()
        val backup = parsed("ncm")
        val load = Load { source ->
            when (source) {
                "1412" -> null
                "community" -> try {
                    withTimeout(1) { awaitCancellation() }
                } finally {
                    timedOut.complete(Unit)
                }
                "ncm" -> { timedOut.await(); backup }
                else -> awaitCancellation()
            }
        }

        assertSame(backup, load.run())
        assertEquals(listOf("ncm"), load.published)
        assertTrue(Diagnostic("community", 4) in load.diagnostics)
        assertTrue(Diagnostic("ncm", 1) in load.diagnostics)
    }

    @Test
    fun allSourcesMissingReturnsNoLyricsWithoutAnError() = runBlocking {
        val load = Load { null }

        assertNull(load.run())
        assertTrue(load.published.isEmpty())
        assertEquals(5, load.diagnostics.count { it.result == 2 })
    }

    @Test
    fun authoritativeCacheIsDisplayedImmediatelyAndRefreshedOnlyBy1412() = runBlocking {
        val cached = CachedLyrics("1412", parsed("1412", "cached").song)
        val refreshed = parsed("1412", "fresh")
        val load = Load { source -> if (source == "1412") refreshed else error("Backup requested") }

        assertSame(refreshed, load.run(cached))
        assertEquals(listOf("1412"), load.calls)
        assertEquals(listOf(cached.song, refreshed.song), load.songs)
        assertEquals(listOf(refreshed), load.stored)
    }

    @Test
    fun failedAuthoritativeCacheRefreshNeverStartsOrPublishesBackups() = runBlocking {
        for (failure in listOf("missing", "exception", "timeout")) {
            val cached = CachedLyrics("1412", parsed("1412").song)
            val load = Load(timeoutMs = 100) { source ->
                check(source == "1412")
                when (failure) {
                    "exception" -> throw IOException("offline")
                    "timeout" -> awaitCancellation()
                    else -> null
                }
            }
            assertNull(load.run(cached))
            assertEquals(listOf("1412"), load.calls)
            assertEquals(listOf(cached.song), load.songs)
            assertTrue(load.stored.isEmpty())
        }
    }

    @Test
    fun backupFailureDoesNotBlockAnotherBackupSuccess() = runBlocking {
        val failed = CompletableDeferred<Unit>()
        val backup = parsed("ncm")
        val load = Load { source ->
            when (source) {
                "1412" -> null
                "community" -> {
                    failed.complete(Unit)
                    throw IOException("source A failed")
                }
                "ncm" -> { failed.await(); backup }
                else -> awaitCancellation()
            }
        }

        assertSame(backup, load.run())
        assertEquals(listOf("ncm"), load.published)
        assertTrue(Diagnostic("community", 3) in load.diagnostics)
        assertTrue(Diagnostic("ncm", 1) in load.diagnostics)
    }

    @Test
    fun appleRemainsAnAvailableBackup() = runBlocking {
        val backup = parsed("apple")
        val load = Load { source -> if (source == "apple") backup else null }

        assertSame(backup, load.run())
        assertEquals(listOf("apple"), load.published)
        assertEquals(setOf("1412", "community", "qq", "ncm", "apple"), load.calls.toSet())
    }

    @Test
    fun allSourcesFailWithoutPropagatingAUiError() = runBlocking {
        val load = Load { throw IOException("unavailable") }

        assertNull(load.run())
        assertEquals(setOf("1412", "community", "qq", "ncm", "apple"), load.calls.toSet())
        assertTrue(load.published.isEmpty())
        assertEquals(5, load.diagnostics.count { it.result == 3 })
    }

    @Test
    fun cancellationOfTheLoadDoesNotEnableBackups() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val load = Load { started.complete(Unit); awaitCancellation() }
        val job = launch { load.run() }
        started.await()
        job.cancelAndJoin()

        assertEquals(listOf("1412"), load.calls)
        assertTrue(load.published.isEmpty())
        assertTrue(load.diagnostics.isEmpty())
    }

    @Test
    fun parentTimeoutIsNotMisclassifiedAsSourceTimeout() = runBlocking {
        val load = Load { awaitCancellation() }
        var cancelled = false
        try {
            withTimeout(100) { load.run() }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(listOf("1412"), load.calls)
        assertTrue(load.published.isEmpty())
        assertTrue(load.diagnostics.isEmpty())
    }

    private suspend fun assertFallbackCancelsLosers(timeout: Boolean) {
        val backupsStarted = mutableSetOf<String>()
        val cancelled = mutableSetOf<String>()
        val allStarted = CompletableDeferred<Unit>()
        val primaryFinished = CompletableDeferred<Unit>()
        val backup = parsed("qq")
        val load = Load(timeoutMs = 100) { source ->
            if (source == "1412") {
                try {
                    if (timeout) awaitCancellation() else throw IOException("offline")
                } finally {
                    primaryFinished.complete(Unit)
                }
            } else {
                assertTrue("Backup started before primary finished", primaryFinished.isCompleted)
                backupsStarted += source
                if (backupsStarted.size == 4) allStarted.complete(Unit)
                if (source == "qq") { allStarted.await(); backup }
                else try { awaitCancellation() } finally { cancelled += source }
            }
        }

        assertSame(backup, load.run())
        assertEquals(setOf("community", "qq", "ncm", "apple"), backupsStarted)
        assertEquals(setOf("community", "ncm", "apple"), cancelled)
        assertEquals(listOf("qq"), load.published)
        assertTrue(Diagnostic("1412", if (timeout) 4 else 3) in load.diagnostics)
        assertFalse(load.diagnostics.any { it.source in cancelled })
    }

    private suspend fun assertInvalidPrimary(payload: String) {
        val backup = parsed("apple")
        val load = Load { source ->
            if (source == "1412") parseAppleLyrics(payload)?.let { ParsedLyrics(source, it, 0, 0, payload.length) }
            else if (source == "apple") backup else null
        }
        assertSame(backup, load.run())
        assertEquals(listOf("apple"), load.published)
        assertTrue(load.diagnostics.any { it.source == "1412" && it.result in setOf(2, 3) })
    }

    private suspend fun parsed(source: String, text: String = source): ParsedLyrics {
        val payload = "<tt xmlns=\"http://www.w3.org/ns/ttml\"><body><div><p begin=\"0\" end=\"2\">$text</p></div></body></tt>"
        val song = requireNotNull(parseAppleLyrics(payload))
        return ParsedLyrics(source, song, 0, 0, payload.length)
    }

    private data class Diagnostic(val source: String, val result: Int)

    private class Load(
        timeoutMs: Long = 5_000,
        request: suspend (String) -> ParsedLyrics?,
    ) {
        val calls = mutableListOf<String>()
        val published = mutableListOf<String>()
        val songs = mutableListOf<LyricSong>()
        val stored = mutableListOf<ParsedLyrics>()
        val diagnostics = mutableListOf<Diagnostic>()
        private val loader = LyricsSourceLoader(timeoutMs,
            request = { source -> calls += source; request(source) },
            report = { source, result, _ -> diagnostics += Diagnostic(source, result) })

        suspend fun run(cached: CachedLyrics? = null): ParsedLyrics? = loader.loadApple(cached,
            publishCached = { published += it.source; songs += it.song },
            publishResolved = { published += it.source; songs += it.song; stored += it })
    }
}
