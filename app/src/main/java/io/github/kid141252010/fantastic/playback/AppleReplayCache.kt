package io.github.kid141252010.fantastic.playback

internal data class AppleReplayKey(
    val song: String,
    val group: String,
    val codecs: String,
    val sampleRate: Int,
    val bitDepth: Int,
    val session: String,
)

/** Exclusive ends; a whole validated fragment is the smallest replayable unit. */
internal data class AppleReplayBlock(val startByte: Long, val endByte: Long, val startMs: Long, val endMs: Long)

internal data class AppleReplayRead(val bytes: ByteArray, val hit: Boolean)

/** One preparation owns this cache. Closing it also prevents late readers from repopulating it. */
internal class AppleReplayCache(
    private val key: AppleReplayKey,
    private val maxBytes: Long,
    private val report: (reason: Int, block: AppleReplayBlock?) -> Unit,
) {
    private data class Entry(val block: AppleReplayBlock, val bytes: ByteArray)

    private val entries = LinkedHashMap<Long, Entry>(16, 0.75f, true)
    private var usedBytes = 0L
    private var closed = false

    @Synchronized
    fun contains(requestKey: AppleReplayKey, block: AppleReplayBlock): Boolean =
        requestKey == key && entries[block.startByte]?.block == block

    suspend fun readOrLoad(
        requestKey: AppleReplayKey,
        block: AppleReplayBlock,
        load: suspend () -> ByteArray,
    ): AppleReplayRead {
        val cached = synchronized(this) {
            val entry = if (!closed && requestKey == key) entries[block.startByte] else null
            if (entry != null && entry.block == block) {
                report(HIT, block)
                entry.bytes
            } else {
                when {
                    requestKey != key -> report(KEY_MISMATCH, null)
                    closed -> report(CLEARED, null)
                    else -> {
                        val overlap = entry ?: entries.values.firstOrNull {
                            it.block.startByte < block.endByte && block.startByte < it.block.endByte ||
                                it.block.startMs < block.endMs && block.startMs < it.block.endMs
                        }
                        if (overlap == null) report(NO_INTERVAL, null) else report(BLOCK_BOUNDARY, overlap.block)
                    }
                }
                null
            }
        }
        if (cached != null) return AppleReplayRead(cached, hit = true)
        val bytes = load()
        remember(requestKey, block, bytes)
        return AppleReplayRead(bytes, hit = false)
    }

    @Synchronized
    fun remember(requestKey: AppleReplayKey, block: AppleReplayBlock, bytes: ByteArray) {
        if (closed || requestKey != key || block.startMs >= block.endMs ||
            bytes.isEmpty() || bytes.size.toLong() > maxBytes || bytes.size.toLong() != block.endByte - block.startByte) return
        if (entries[block.startByte]?.block == block) return
        entries.remove(block.startByte)?.let { usedBytes -= it.bytes.size }
        val oldest = entries.values.iterator()
        while (usedBytes > maxBytes - bytes.size) {
            usedBytes -= oldest.next().bytes.size
            oldest.remove()
        }
        // Fetch, extractor and ALAC consumers treat segment arrays as read-only after decryption.
        entries[block.startByte] = Entry(block, bytes)
        usedBytes += bytes.size
    }

    @Synchronized
    fun close() {
        closed = true
        entries.clear()
        usedBytes = 0L
    }

    companion object {
        const val HIT = 0
        const val NO_INTERVAL = 1
        const val KEY_MISMATCH = 2
        const val CLEARED = 3
        const val BLOCK_BOUNDARY = 4
    }
}
