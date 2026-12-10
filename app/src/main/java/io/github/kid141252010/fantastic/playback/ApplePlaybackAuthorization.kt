package io.github.kid141252010.fantastic.playback

import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.apple.hiro.HiroSampleMetadata
import io.github.kid141252010.fantastic.apple.runtime.AppleDeviceSession
import io.github.kid141252010.fantastic.data.AppleDeviceHttp
import io.github.kid141252010.fantastic.data.BackendText
import io.github.kid141252010.fantastic.data.FantasticServerConfig
import java.io.IOException

internal data class ApplePlaybackManifest(val url: String, val directMedia: Boolean = false)

/** One immutable authorization origin for manifests, samples, licenses and replay metadata. */
internal sealed class ApplePlaybackAuthorization(protected val app: FantasticApp) {
    abstract val replaySession: AppleReplaySession
    abstract val replayCache: AppleReplayCache<AppleResolvedTrack>
    abstract fun requireCurrent()
    abstract fun cacheKey(storefront: String, id: String): PlaybackCacheKey?
    abstract suspend fun manifest(adamId: String, download: Boolean): ApplePlaybackManifest
    abstract suspend fun decrypt(bytes: ByteArray, samples: List<AppleEncryptedSample>, adamId: String,
        uri: String, authorizationAdamId: String, download: Boolean): ByteArray
    abstract suspend fun license(adamId: String, uri: String, challenge: ByteArray): ByteArray

    class Device(app: FantasticApp, val session: AppleDeviceSession) : ApplePlaybackAuthorization(app) {
        override val replaySession = AppleReplaySession(session.epoch, session.generation, session.accountKey)
        override val replayCache get() = app.appleReplayCache
        override fun requireCurrent() = app.appleRuntime.requireCurrent(session)
        override fun cacheKey(storefront: String, id: String) = PlaybackCacheKey.device(session.accountKey, storefront, id)
        override suspend fun manifest(adamId: String, download: Boolean) =
            ApplePlaybackManifest(app.appleRuntime.manifest(adamId, download, session))
        override suspend fun decrypt(bytes: ByteArray, samples: List<AppleEncryptedSample>, adamId: String,
            uri: String, authorizationAdamId: String, download: Boolean): ByteArray =
            app.appleRuntime.decryptSamples(bytes, IntArray(samples.size) { samples[it].start },
                IntArray(samples.size) { samples[it].size }, Array(samples.size) { adamId }, Array(samples.size) { uri },
                samples.mapIndexed { index, sample -> HiroSampleMetadata(index, sample.iv,
                    sample.cryptBlocks, sample.skipBlocks, sample.subsamples) }, authorizationAdamId, download, session)
        override suspend fun license(adamId: String, uri: String, challenge: ByteArray): ByteArray =
            AppleDeviceHttp(app.appleRuntime, session.accountKey, session).license(adamId, uri, challenge)
    }

    class Server(app: FantasticApp, val config: FantasticServerConfig) : ApplePlaybackAuthorization(app) {
        override val replaySession = app.appleServerPlayback.selectSession(config)
        override val replayCache get() = app.appleServerPlayback.replayCache
        override fun requireCurrent() = app.appleServerPlayback.requireCurrent(config)
        override fun cacheKey(storefront: String, id: String) = PlaybackCacheKey.from(config.baseUrl, storefront,
            io.github.kid141252010.fantastic.data.Source.Apple, id)
        override suspend fun manifest(adamId: String, download: Boolean): ApplePlaybackManifest {
            // Server streaming grants must never stand in for device offline-download permission.
            if (download) throw IOException(BackendText.appleDeviceRuntimeUnavailable)
            return app.appleServerPlayback.manifest(config, adamId)
        }
        override suspend fun decrypt(bytes: ByteArray, samples: List<AppleEncryptedSample>, adamId: String,
            uri: String, authorizationAdamId: String, download: Boolean): ByteArray {
            if (download) throw IOException(BackendText.appleDeviceRuntimeUnavailable)
            return app.appleServerPlayback.decrypt(config, bytes, samples, adamId, uri)
        }
        override suspend fun license(adamId: String, uri: String, challenge: ByteArray): ByteArray =
            app.appleServerPlayback.license(config, adamId, uri, challenge)
    }
}
