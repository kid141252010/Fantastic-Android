package io.github.kid141252010.fantastic.playback

import android.os.SystemClock
import android.util.Log
import io.github.kid141252010.fantastic.BuildConfig
import io.github.kid141252010.fantastic.data.BackendText
import java.io.IOException
import java.util.ArrayDeque
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

private object AppleSegmentWindowMemoryBudget {
    const val DOWNLOAD_LIMIT = APPLE_DOWNLOAD_SEGMENT_BUFFER_BYTES
    const val PLAYBACK_LIMIT = 2L * APPLE_ALAC_SEGMENT_BUFFER_BYTES
    const val BACKGROUND_LIMIT = 2L * APPLE_ALAC_SEGMENT_BUFFER_BYTES
    private val lock = Any()
    private val changed = MutableStateFlow(0L)
    private val reserved = LongArray(3)

    suspend fun acquire(priority: AppleSegmentPriority, bytes: Long) {
        require(bytes > 0L)
        while (true) {
            val revision = changed.value
            if (tryAcquire(priority, bytes)) return
            changed.first { it != revision }
        }
    }

    fun tryAcquire(priority: AppleSegmentPriority, bytes: Long): Boolean {
        require(bytes > 0L)
        return synchronized(lock) {
            val index = priority.budgetIndex
            val used = reserved[index]
            val limit = priority.budgetLimit
            if (used == 0L && bytes > limit || bytes <= limit && used <= limit - bytes) {
                reserved[index] = Math.addExact(used, bytes)
                true
            } else false
        }
    }

    fun release(priority: AppleSegmentPriority, bytes: Long) {
        if (bytes <= 0L) return
        synchronized(lock) {
            val index = priority.budgetIndex
            reserved[index] = Math.subtractExact(reserved[index], bytes)
            check(reserved[index] >= 0L)
            changed.value = Math.addExact(changed.value, 1L)
        }
    }
}

private val AppleSegmentPriority.budgetIndex: Int
    get() = when (this) {
        AppleSegmentPriority.Playback -> 0
        AppleSegmentPriority.Download -> 1
        AppleSegmentPriority.Background -> 2
    }

private val AppleSegmentPriority.budgetLimit: Long
    get() = when (this) {
        AppleSegmentPriority.Playback -> AppleSegmentWindowMemoryBudget.PLAYBACK_LIMIT
        AppleSegmentPriority.Download -> AppleSegmentWindowMemoryBudget.DOWNLOAD_LIMIT
        AppleSegmentPriority.Background -> AppleSegmentWindowMemoryBudget.BACKGROUND_LIMIT
    }



/** Serial consumer, bounded IO producers; the caller supplies its existing supervisor scope. */
internal class AppleSegmentWindow(
    private val decrypt: AppleNativeDecrypt,
    private val track: AppleResolvedTrack,
    private val scope: CoroutineScope,
    private val priority: AppleSegmentPriority,
) {
    private class Pending(val index: Int, val length: Long, val result: Deferred<ByteArray>)

    private val queued = ArrayDeque<Pending>()
    private var queuedBytes = 0L
    private var held: ByteArray? = null
    private var heldIndex = -1
    private var heldBytes = 0L
    private var next = 0
    private var urgentIndex = -1
    private var closed = false
    private val localBufferLimit = if (priority == AppleSegmentPriority.Download)
        APPLE_DOWNLOAD_SEGMENT_BUFFER_BYTES else APPLE_ALAC_SEGMENT_BUFFER_BYTES

    suspend fun read(index: Int): ByteArray {
        val started = if (BuildConfig.DEBUG) SystemClock.elapsedRealtime() else 0L
        try {
            currentCoroutineContext().ensureActive()
            scope.coroutineContext.ensureActive()
            check(!closed) { "Apple segment window is closed" }
            if (index !in track.media.segments.indices) throw IOException(BackendText.appleSegmentFailed(416))
            decrypt.segmentLookahead(track, priority)
            if (index == heldIndex) {
                val bytes = checkNotNull(held)
                decrypt.ensureSegmentHealthy(track)
                return bytes
            }
            if (heldIndex >= 0 && index != heldIndex + 1 || queued.isNotEmpty() && queued.first.index != index) reset()
            else releaseHeld()
            if (queued.isEmpty() && priority == AppleSegmentPriority.Playback) {
                val length = declaredLength(index)
                AppleSegmentWindowMemoryBudget.acquire(priority, length)
                var retained = false
                try {
                    val read = withContext(Dispatchers.IO) { decrypt.readPlaybackSegment(track, index) }
                    val bytes = read.bytes
                    decrypt.ensureSegmentHealthy(track)
                    hold(index, bytes)
                    retained = true
                    next = index + 1
                    // Restarting on replay must not fetch ahead of the available clear audio.
                    if (!read.hit) fill()
                    decrypt.ensureSegmentHealthy(track)
                    return bytes
                } finally {
                    if (!retained) AppleSegmentWindowMemoryBudget.release(priority, length)
                }
            }
            if (queued.isEmpty()) {
                next = index
                fill(waitForFirst = true)
            }
            val pending = queued.firstOrNull() ?: throw IOException(BackendText.appleSegmentFailed(502))
            val bytes = pending.result.await()
            decrypt.ensureSegmentHealthy(track)
            queued.removeFirst()
            queuedBytes -= pending.length
            setUrgentSegment(queued.peekFirst()?.index ?: -1)
            hold(index, bytes)
            if (priority == AppleSegmentPriority.Playback) decrypt.rememberPlaybackSegment(track, index, bytes)
            fill()
            decrypt.ensureSegmentHealthy(track)
            return bytes
        } catch (error: Throwable) {
            setUrgentSegment(-1)
            throw error
        } finally {
            if (BuildConfig.DEBUG) {
                Log.d("FantasticPlayback", "apple-window role=$priority index=$index queued=${queued.size} " +
                    "heldBytes=$heldBytes queuedBytes=$queuedBytes waitMs=${SystemClock.elapsedRealtime() - started} " +
                    "range=${decrypt.segmentRangeMode(track)}")
            }
        }
    }

    private fun hold(index: Int, bytes: ByteArray) {
        held = bytes
        heldIndex = index
        heldBytes = declaredLength(index)
    }

    private fun releaseHeld() {
        if (heldBytes > 0L) AppleSegmentWindowMemoryBudget.release(priority, heldBytes)
        held = null
        heldIndex = -1
        heldBytes = 0L
    }

    private fun setUrgentSegment(index: Int) {
        if (priority != AppleSegmentPriority.Playback || index == urgentIndex) return
        if (urgentIndex >= 0) decrypt.releaseSegmentPriority(track, urgentIndex)
        urgentIndex = index
        if (index >= 0) decrypt.prioritizeSegment(track, index)
    }

    private suspend fun fill(waitForFirst: Boolean = false) {
        currentCoroutineContext().ensureActive()
        scope.coroutineContext.ensureActive()
        val lookahead = decrypt.segmentLookahead(track, priority)
        val limit = if (priority != AppleSegmentPriority.Playback && held != null) maxOf(1, lookahead - 1) else lookahead
        setUrgentSegment(queued.peekFirst()?.index ?: -1)
        while (next < track.media.segments.size && queued.size < limit) {
            if (priority == AppleSegmentPriority.Playback && decrypt.hasReplaySegment(track, next)) break
            currentCoroutineContext().ensureActive()
            scope.coroutineContext.ensureActive()
            val length = declaredLength(next)
            val occupied = Math.addExact(heldBytes, queuedBytes)
            if (occupied > 0L && (length > localBufferLimit || occupied > localBufferLimit - length)) break
            val index = next
            if (queued.isEmpty()) setUrgentSegment(index)
            if (!AppleSegmentWindowMemoryBudget.tryAcquire(priority, length)) {
                if (!waitForFirst || queued.isNotEmpty()) break
                AppleSegmentWindowMemoryBudget.acquire(priority, length)
            }
            try {
                val newQueuedBytes = Math.addExact(queuedBytes, length)
                val result = scope.async(Dispatchers.IO) { decrypt.fetchSegment(track, index, priority) }
                queuedBytes = newQueuedBytes
                queued.addLast(Pending(index, length, result))
                next++
            } catch (error: Throwable) {
                AppleSegmentWindowMemoryBudget.release(priority, length)
                throw error
            }
        }
    }

    private fun declaredLength(index: Int): Long {
        val length = track.media.segments[index].range.length
        if (length <= 0L) throw IOException(BackendText.appleSegmentFailed(416))
        return length
    }

    suspend fun reset() {
        withContext(NonCancellable) {
            setUrgentSegment(-1)
            for (pending in queued) pending.result.cancel()
            try {
                for (pending in queued) pending.result.join()
            } finally {
                for (pending in queued) AppleSegmentWindowMemoryBudget.release(priority, pending.length)
                queued.clear()
                queuedBytes = 0L
                releaseHeld()
                next = 0
            }
        }
    }

    suspend fun close() {
        closed = true
        reset()
    }
}
