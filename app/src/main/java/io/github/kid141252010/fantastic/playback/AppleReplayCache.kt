package io.github.kid141252010.fantastic.playback

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Retained clear audio, separate from the small producer/consumer window budgets.
internal const val APPLE_REPLAY_CACHE_BYTES = 64L * 1024 * 1024

internal data class AppleReplaySession(val epoch: Long, val generation: Long, val account: String)

internal data class AppleReplaySelection(val song: String, val quality: String, val spatial: String)

internal data class AppleReplayKey(
    val song: String,
    val group: String,
    val codecs: String,
    val sampleRate: Int,
    val bitDepth: Int,
    val channels: String?,
    val bandwidth: Long,
)

/** Exclusive ends; a whole validated fragment is the smallest replayable interval. */
internal data class AppleReplayBlock(val startByte: Long, val endByte: Long, val startMs: Long, val endMs: Long)

internal data class AppleReplayRead(val bytes: ByteArray, val hit: Boolean)

/** Only credential-free decoder configuration and interval metadata belong in value. */
internal data class AppleReplayPreparation<T>(
    val selection: AppleReplaySelection,
    val key: AppleReplayKey,
    val value: T,
    val metadataBytes: Long,
)

internal data class AppleReplayDiagnostics(
    val hits: Long,
    val misses: Long,
    val cachedBytes: Long,
    val evictions: Long,
    val intervals: Int,
)

/** The application owns one cache; readers and preparation lifetimes do not own its entries. */
internal class AppleReplayCache<T>(
    private val maxBytes: Long = APPLE_REPLAY_CACHE_BYTES,
    private val report: (event: Int, diagnostics: AppleReplayDiagnostics) -> Unit = { _, _ -> },
) {
    private data class Interval(val key: AppleReplayKey, val block: AppleReplayBlock)

    private val entries = LinkedHashMap<Interval, ByteArray>(16, 0.75f, true)
    private val preparations = mutableMapOf<AppleReplayKey, AppleReplayPreparation<T>>()
    private val selections = mutableMapOf<AppleReplaySelection, AppleReplayKey>()
    private var session: AppleReplaySession? = null
    private var usedBytes = 0L
    private var hits = 0L
    private var misses = 0L
    private var evictions = 0L

    init { require(maxBytes > 0L) }

    @Synchronized
    fun updateSession(value: AppleReplaySession?) {
        if (session == value) return
        session = value
        entries.clear()
        preparations.clear()
        selections.clear()
        usedBytes = 0L
        report(SESSION_CHANGED, diagnostics())
    }

    @Synchronized
    fun prepared(expected: AppleReplaySession, selection: AppleReplaySelection): AppleReplayPreparation<T>? {
        requireSession(expected)
        return preparations[selections[selection]]
    }

    @Synchronized
    fun contains(expected: AppleReplaySession, key: AppleReplayKey, block: AppleReplayBlock): Boolean =
        session == expected && entries.containsKey(Interval(key, block))

    suspend fun readOrLoad(
        expected: AppleReplaySession,
        key: AppleReplayKey,
        block: AppleReplayBlock,
        preparation: AppleReplayPreparation<T>? = null,
        load: suspend () -> ByteArray,
    ): AppleReplayRead {
        currentCoroutineContext().ensureActive()
        val cached = synchronized(this) {
            requireSession(expected)
            val bytes = entries[Interval(key, block)]
            if (bytes != null) hits++ else misses++
            report(if (bytes != null) HIT else MISS, diagnostics())
            bytes
        }
        if (cached != null) return AppleReplayRead(cached, hit = true)
        val bytes = load()
        synchronized(this) {
            requireSession(expected)
            remember(expected, key, block, bytes, preparation)
        }
        currentCoroutineContext().ensureActive()
        return AppleReplayRead(bytes, hit = false)
    }

    @Synchronized
    fun remember(
        expected: AppleReplaySession,
        key: AppleReplayKey,
        block: AppleReplayBlock,
        bytes: ByteArray,
        preparation: AppleReplayPreparation<T>? = null,
    ) {
        if (session != expected || block.startByte < 0L || block.startByte >= block.endByte ||
            block.startMs < 0L || block.startMs >= block.endMs || bytes.isEmpty() ||
            bytes.size.toLong() != block.endByte - block.startByte) return
        val interval = Interval(key, block)
        if (entries.containsKey(interval)) return
        require(preparation == null || preparation.key == key && preparation.metadataBytes >= 0L)
        val metadataBytes = preparation?.metadataBytes ?: 0L
        if (bytes.size.toLong() > maxBytes || metadataBytes > maxBytes - bytes.size) return
        while (usedBytes > maxBytes - bytes.size - if (key in preparations) 0L else metadataBytes) {
            val oldest = entries.entries.iterator()
            val removed = oldest.next()
            val removedKey = removed.key.key
            usedBytes -= removed.value.size
            oldest.remove()
            evictions++
            if (entries.keys.none { it.key == removedKey }) {
                preparations.remove(removedKey)?.let { usedBytes -= it.metadataBytes }
                selections.entries.removeAll { it.value == removedKey }
            }
        }
        if (preparation != null) {
            if (preparations.putIfAbsent(key, preparation) == null) usedBytes += metadataBytes
            selections[preparation.selection] = key
        }
        // Published arrays are read-only in the extractor, packet reader and exporters.
        entries[interval] = bytes
        usedBytes += bytes.size
        report(WRITE, diagnostics())
    }

    @Synchronized
    fun diagnostics(): AppleReplayDiagnostics = AppleReplayDiagnostics(hits, misses, usedBytes, evictions, entries.size)

    private fun requireSession(expected: AppleReplaySession) {
        if (session != expected) throw CancellationException("apple_replay_session_changed")
    }

    companion object {
        const val HIT = 0
        const val MISS = 1
        const val WRITE = 2
        const val SESSION_CHANGED = 3
    }
}
