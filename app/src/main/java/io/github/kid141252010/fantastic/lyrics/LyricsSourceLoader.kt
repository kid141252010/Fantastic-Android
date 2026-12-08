package io.github.kid141252010.fantastic.lyrics

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout

internal data class ParsedLyrics(
    val source: String,
    val song: LyricSong,
    val requestMs: Long,
    val parseMs: Long,
    val chars: Int,
)

/** Owns source isolation and the publication barrier between 1412 and every Apple backup. */
internal class LyricsSourceLoader(
    private val timeoutMs: Long,
    private val request: suspend (String) -> ParsedLyrics?,
    private val report: (source: String, result: Int, error: Exception?) -> Unit,
) {
    suspend fun candidate(source: String): ParsedLyrics? = try {
        withTimeout(timeoutMs) {
            request(source).also { report(source, if (it == null) 2 else 1, null) }
        }
    } catch (timeout: TimeoutCancellationException) {
        // A source's timeout enables fallback; cancellation of the whole load must not.
        currentCoroutineContext().ensureActive()
        report(source, 4, null)
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        report(source, 3, error)
        null
    }

    suspend fun loadApple(
        cached: CachedLyrics?,
        publishCached: (CachedLyrics) -> Unit,
        publishResolved: suspend (ParsedLyrics) -> Unit,
    ): ParsedLyrics? {
        // Preserve immediate authoritative-cache display and its existing network refresh.
        if (cached?.source == "1412") publishCached(cached)
        val primary = candidate("1412")
        if (primary != null) {
            publishResolved(primary)
            return primary
        }
        // A failed refresh never replaces a valid authoritative cache with a backup.
        if (cached?.source == "1412") return null
        if (cached != null) publishCached(cached)
        return parallelBackups()?.also { publishResolved(it) }
    }

    private suspend fun parallelBackups(): ParsedLyrics? = supervisorScope {
        val sources = listOf("community", "qq", "ncm", "apple")
        val results = Channel<ParsedLyrics?>(sources.size)
        val jobs = sources.map { source ->
            launch { results.send(candidate(source)) }
        }
        try {
            repeat(sources.size) { results.receive()?.let { return@supervisorScope it } }
            null
        } finally {
            jobs.forEach { it.cancel() }
        }
    }
}
