package io.github.kid141252010.fantastic.playback

import java.io.File
import java.util.TreeMap
import kotlinx.coroutines.sync.Mutex

/** Only the digest of the validated remote entity is retained; never its URL or credentials. */
internal data class NativeCacheIdentity(
    val key: PlaybackCacheKey,
    val requestedQuality: String,
    val actualQuality: String,
    val sizeBytes: Long,
    val fingerprint: String,
    val mime: String,
    val durationMs: Long,
)

/** All fields except [operations] are guarded by PlaybackCache's storage lock. */
internal class NativeCacheRecord(
    val identity: NativeCacheIdentity,
    val fileId: String,
    var file: File,
    var completed: Boolean,
    var lastUsed: Long,
) {
    val operations = Mutex()
    val committed = TreeMap<Long, Long>()
    var available = true
    var users = 0
    var activeLeases = 0

    fun available(position: Long, maximum: Int): Int {
        if (!available || position < 0 || position >= identity.sizeBytes || maximum <= 0) return 0
        val end = committed.floorEntry(position)?.value ?: return 0
        return minOf(maximum.toLong(), (end - position).coerceAtLeast(0L)).toInt()
    }

    fun missing(position: Long, maximum: Int): Int {
        if (!available || position < 0 || position >= identity.sizeBytes || maximum <= 0 || available(position, 1) > 0) return 0
        val end = minOf(identity.sizeBytes, committed.ceilingKey(position) ?: identity.sizeBytes)
        return minOf(maximum.toLong(), end - position).toInt()
    }

    fun commit(start: Long, end: Long) {
        var first = start
        var last = end
        committed.floorEntry(first)?.takeIf { it.value >= first }?.let {
            first = it.key
            last = maxOf(last, it.value)
            committed.remove(it.key)
        }
        while (true) {
            val next = committed.ceilingEntry(first)?.takeIf { it.key <= last } ?: break
            last = maxOf(last, next.value)
            committed.remove(next.key)
        }
        committed[first] = last
    }

    fun full() = committed[0L] == identity.sizeBytes
}

/** A lease only pins storage while active or performing local IO, not for its whole lifetime. */
internal class NativeCacheFile internal constructor(
    private val owner: PlaybackCache,
    internal val record: NativeCacheRecord,
) : AutoCloseable {
    internal var closed = false
    internal var active = false
    val sizeBytes: Long get() = record.identity.sizeBytes

    fun available(position: Long, maximum: Int): Int = owner.nativeAvailable(this, position, maximum)
    fun missing(position: Long, maximum: Int): Int = owner.nativeMissing(this, position, maximum)
    suspend fun read(position: Long, length: Int): ByteArray? = owner.readNative(this, position, length)
    suspend fun write(position: Long, bytes: ByteArray): Boolean = owner.writeNative(this, position, bytes)
    suspend fun finish(): Boolean = owner.finishNative(this)
    fun setActive(active: Boolean) { owner.activateNative(this, active) }
    fun invalidate() { owner.invalidateNative(this) }
    override fun close() { owner.closeNative(this) }
}
