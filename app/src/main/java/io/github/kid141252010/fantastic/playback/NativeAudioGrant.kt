package io.github.kid141252010.fantastic.playback

import io.github.kid141252010.fantastic.data.ProviderAudioAddress
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One request owns one successful grant, including a successful Fantastic (null) route. */
internal class NativeAudioGrant {
    private class Success(
        val address: ProviderAudioAddress?,
        val epoch: Long,
        val isCurrent: () -> Boolean,
        val reusable: () -> Boolean,
    )

    private val mutex = Mutex()
    private val lock = Any()
    @Volatile private var epoch = 0L
    @Volatile private var success: Success? = null

    /** A lock-free authorization guard for the request's shared audio source. */
    fun current(): Boolean {
        val cached = success ?: return false
        return cached.epoch == epoch && cached.isCurrent() && cached.reusable() &&
            success === cached && cached.epoch == epoch
    }

    suspend fun resolve(
        force: Boolean,
        isCurrent: () -> Boolean,
        reusable: () -> Boolean,
        loader: suspend () -> ProviderAudioAddress?,
    ): ProviderAudioAddress? {
        currentCoroutineContext().ensureActive()
        requireCurrent(isCurrent)
        // A forced refresh also retires a loader that was already running before it.
        val expectedEpoch = synchronized(lock) {
            if (force) invalidateLocked()
            epoch
        }
        return mutex.withLock {
            currentCoroutineContext().ensureActive()
            requireCurrent(isCurrent)
            val cached = synchronized(lock) {
                requireEpoch(expectedEpoch)
                success
            }
            if (cached != null) requireCurrent(cached.isCurrent)
            if (cached != null && cached.reusable()) {
                requireCurrent(isCurrent)
                synchronized(lock) {
                    requireEpoch(expectedEpoch)
                    cached.address
                }
            } else {
                synchronized(lock) {
                    requireEpoch(expectedEpoch)
                    success = null
                }
                // Exceptions and cancellation leave no successful response behind.
                val address = loader()
                currentCoroutineContext().ensureActive()
                requireCurrent(isCurrent)
                if (!reusable()) throw IOException("Playback membership changed; resolve audio again")
                synchronized(lock) {
                    requireEpoch(expectedEpoch)
                    success = Success(address, expectedEpoch, isCurrent, reusable)
                }
                address
            }
        }
    }

    fun invalidate() = synchronized(lock) { invalidateLocked() }

    private fun invalidateLocked() {
        epoch++
        success = null
    }

    private fun requireCurrent(isCurrent: () -> Boolean) {
        if (!isCurrent()) {
            invalidate()
            throw IOException("Playback account changed; select the track again")
        }
    }

    private fun requireEpoch(expected: Long) {
        if (epoch != expected) throw IOException("Playback audio grant invalidated")
    }
}
