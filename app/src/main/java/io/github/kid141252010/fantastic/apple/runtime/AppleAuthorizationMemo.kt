package io.github.kid141252010.fantastic.apple.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Successful authorizations only; one caller cancelling does not repeat an active exchange. */
internal class AppleAuthorizationMemo<K, V>(
    private val scope: CoroutineScope,
    private val limit: Long,
    private val weight: (V) -> Long,
) {
    private class Flight<V>(val epoch: Long) {
        val result = CompletableDeferred<V>()
        lateinit var job: Job
    }
    private val lock = Any()
    private val ready = LinkedHashMap<K, V>(16, 0.75f, true)
    private val loading = mutableMapOf<K, Flight<V>>()
    private var bytes = 0L
    private var epoch = 0L

    fun clear() {
        val pending = synchronized(lock) {
            epoch++
            ready.clear()
            val jobs = loading.values.map { it.job }
            loading.clear()
            bytes = 0L
            jobs
        }
        pending.forEach { it.cancel() }
    }

    fun forget(key: K) = synchronized(lock) {
        ready.remove(key)?.let { bytes -= weight(it) }
        loading.remove(key)?.job?.cancel()
        Unit
    }

    suspend fun get(key: K, load: suspend () -> V): V {
        while (true) {
            currentCoroutineContext().ensureActive()
            scope.coroutineContext.ensureActive()
            val flight = synchronized(lock) {
                ready[key]?.let { return it }
                loading[key] ?: Flight<V>(epoch).also { next ->
                    next.job = scope.launch(start = CoroutineStart.LAZY) {
                        try {
                            val value = load()
                            currentCoroutineContext().ensureActive()
                            synchronized(lock) {
                                if (loading[key] === next && epoch == next.epoch) {
                                    val size = weight(value)
                                    if (size in 1..limit) {
                                        val oldest = ready.entries.iterator()
                                        while (bytes > limit - size && oldest.hasNext()) {
                                            bytes -= weight(oldest.next().value)
                                            oldest.remove()
                                        }
                                        ready.put(key, value)?.let { bytes -= weight(it) }
                                        bytes += size
                                    }
                                    loading.remove(key)
                                }
                            }
                            next.result.complete(value)
                        } catch (error: Throwable) {
                            synchronized(lock) { if (loading[key] === next) loading.remove(key) }
                            next.result.completeExceptionally(error)
                        }
                    }
                    next.job.invokeOnCompletion { cause ->
                        if (cause != null) next.result.completeExceptionally(cause)
                    }
                    loading[key] = next
                }
            }
            flight.job.start()
            try { return flight.result.await() }
            catch (cancelled: CancellationException) { currentCoroutineContext().ensureActive() }
        }
    }
}
