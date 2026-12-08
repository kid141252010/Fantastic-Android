package io.github.kid141252010.fantastic.data

import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** One request's HTTP failure; diagnostics consume only its numeric status. */
internal class ProviderHttpException(val statusCode: Int) : IOException("HTTP $statusCode")

/** Cancellable text transport shared by the server catalogue and lyric adapters. */
internal suspend fun OkHttpClient.responseText(request: Request): String = suspendCancellableCoroutine { continuation ->
    val call = newCall(request)
    continuation.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, error: IOException) {
            if (!continuation.isCancelled) continuation.resumeWithException(error)
        }
        override fun onResponse(call: Call, response: Response) {
            try {
                val body = response.use {
                    if (!it.isSuccessful) throw ProviderHttpException(it.code)
                    it.body?.string().orEmpty()
                }
                if (!continuation.isCancelled) continuation.resume(body)
            } catch (error: IOException) {
                if (!continuation.isCancelled) continuation.resumeWithException(error)
            }
        }
    })
}

/** Bounds one independently owned source; callers choose how to retain other successful results. */
internal suspend fun <T> providerRequest(chain: Int, source: Int, block: suspend () -> T): T = try {
    withTimeout(30_000L) { block() }.also {
        PlaybackDebugDiagnostics.providerResult(chain, source, result = 1)
    }
} catch (error: TimeoutCancellationException) {
    currentCoroutineContext().ensureActive()
    PlaybackDebugDiagnostics.providerResult(chain, source, result = 4)
    throw IOException("Request timed out", error)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    val status = when (error) {
        is ProviderHttpException -> error.statusCode
        is AppleCatalogHttpException -> error.statusCode
        is AppleHomeRecommendationException -> error.httpStatus ?: 0
        else -> 0
    }
    PlaybackDebugDiagnostics.providerResult(chain, source,
        result = if (status in 400..499) 5 else 3, httpStatus = status,
        appleCode = (error as? AppleCatalogHttpException)?.appleErrorCode ?: 0)
    throw error
}
