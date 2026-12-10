package io.github.kid141252010.fantastic.playback

import android.content.Context
import android.media.MediaDrm
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.data.BackendText
import io.github.kid141252010.fantastic.data.Prefs
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** Explicit downloads retain their selected origin; automatic work retains the playback authorization. */
@UnstableApi
internal class AppleNativeExporter(
    private val context: Context,
    private val prefs: Prefs,
    private val appleMediaClient: OkHttpClient,
) {
    suspend fun export(request: FullAudioRequest, target: File, reserve: (Long) -> Unit,
        progress: (Int?) -> Unit): AudioFileInfo = withContext(Dispatchers.IO) {
        val app = context.applicationContext as FantasticApp
        val source = request.resolvedApple
        val selected = source?.decrypt?.authorization ?: request.appleAuthorization
            ?: throw IOException(BackendText.applePlaybackSourceInvalid)
        if (request.appleReplayOnly && (source == null || source.track.variant.widevine))
            throw IOException(BackendText.appleCacheSourceMismatch)
        val runtime = if (selected is ApplePlaybackAuthorization.Device && !request.appleReplayOnly) app.appleRuntime else null
        val lease = "export:${UUID.randomUUID()}"
        runtime?.retainLease(lease)
        var drm: DrmSession? = null
        try {
            selected.requireCurrent()
            val key = selected.cacheKey(request.storefront, request.track.id)
                ?: throw IOException(BackendText.applePlaybackSourceInvalid)
            if (request.appleKey != null && request.appleKey != key || source != null &&
                (source.key != key || source.track.media.adamId != request.track.id)) {
                throw IOException(BackendText.appleCacheSourceMismatch)
            }
            var decrypt = source?.decrypt ?: AppleNativeDecrypt(context, appleMediaClient, selected)
            val profile = applePlaybackProfile(context, prefs).copy(quality = request.quality, spatial = "off")
            // Only explicit downloads obtain a fresh offline grant. Automatic work uses its original resolver.
            var track = source?.track ?: decrypt.prepare(request.track.id, request.quality, profile,
                request.appleSegmentPriority, download = true)
            var completed: AudioFileInfo? = null
            while (completed == null) {
                try {
                    selected.requireCurrent()
                    if (request.appleGroup != null && request.appleGroup != track.variant.groupId ||
                        request.appleCodecs != null && request.appleCodecs != track.variant.codecs) {
                        throw IOException(BackendText.appleCacheQualityChanged)
                    }
                    if (track.media.totalBytes <= 0 || track.media.totalBytes > request.maxBytes) {
                        throw IOException(BackendText.downloadFileTooLarge)
                    }
                    target.parentFile?.mkdirs()
                    val resource = decrypt.verifiedRangeIdentity(track)
                    val identity = resource?.let { fingerprint(key, track, it) }
                    completed = AppleMp4Download(target, track.initBytes, identity, request.maxBytes,
                        track.media.segments.size, reserve).use { output ->
                        progress(output.nextSegment * 99 / track.media.segments.size)
                        // A fully committed retry needs neither another license nor another sample decrypt.
                        if (track.variant.widevine && output.nextSegment < track.media.segments.size) {
                            drm = openWidevine(track, selected)
                        }
                        supervisorScope {
                            val window = AppleSegmentWindow(decrypt.segmentSource(track, request.appleSegmentPriority,
                                replayOnly = request.appleReplayOnly),
                                this, request.appleSegmentPriority)
                            try {
                                while (output.nextSegment < track.media.segments.size) {
                                    currentCoroutineContext().ensureActive()
                                    val raw = window.read(output.nextSegment)
                                    selected.requireCurrent()
                                    output.append(raw, drm?.let { crypto -> { bytes, offset, size, iv ->
                                        crypto.decrypt(bytes, offset, size, iv)
                                    } })
                                    progress(output.nextSegment * 99 / track.media.segments.size)
                                }
                            } finally { window.close() }
                        }
                        selected.requireCurrent()
                        val duration = output.finish()
                        val expected = maxOf(request.track.durationMs, request.expectedDurationMs)
                        if (duration <= 0L) throw IOException(BackendText.appleAudioTrackEmpty)
                        if (expected > 10_000L && duration + 5_000L < expected) throw IOException(BackendText.previewOnly)
                        progress(100)
                        AudioFileInfo(target.length(), duration, "audio/mp4", track.variant.sampleRate.takeIf { it > 0 }, track.variant.audioQuality)
                    }
                } catch (error: IOException) {
                    // An automatic cache export is pinned to its original rendition; never publish another one under that identity.
                    if (source != null || request.appleReplayOnly || request.appleGroup != null || request.appleCodecs != null ||
                        !decrypt.canFallBack(track, error)) throw error
                    drm?.close()
                    drm = null
                    val replacement = decrypt.fallBack(track, error, request.appleSegmentPriority)
                    decrypt = replacement.first
                    track = replacement.second
                }
            }
            completed
        } catch (error: IOException) {
            // These public resolver failures identify an expired/refused resource, not a disk or mux failure.
            if (error is AppleMediaHttpFailure && error.status in listOf(401, 403, 404, 410)) {
                (selected as? ApplePlaybackAuthorization.Device)?.let {
                    if (source == null) app.appleRuntime.forgetManifest(request.track.id, true, it.session)
                }
            }
            if (error is AppleLocalVerificationFailure) throw IOException(BackendText.appleLocalVerificationFailed(error.point.code), error)
            throw error
        } finally {
            try { drm?.close() } finally { runtime?.releaseLease(lease) }
        }
    }

    private fun fingerprint(key: PlaybackCacheKey, track: AppleResolvedTrack, resource: AppleSegmentRangeIdentity): String? {
        val sourceText = track.media.sourceText ?: return null
        val hash = MessageDigest.getInstance("SHA-256")
        fun add(value: String) { hash.update(value.toByteArray(Charsets.UTF_8)); hash.update(0.toByte()) }
        add(key.server); add(key.appleAccountKey.orEmpty()); add(key.storefront); add(key.trackId)
        add(track.variant.groupId); add(track.variant.codecs); add(track.variant.sampleRate.toString()); add(track.variant.bitDepth.toString())
        add(resource.total.toString()); add(resource.strongEtag.orEmpty()); add(resource.finalResource.orEmpty())
        hash.update(track.initBytes)
        // Includes exact ranges, timings and DRM-key identities; no URL/key material is stored in the journal.
        add(sourceText)
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private suspend fun openWidevine(track: AppleResolvedTrack, authorization: ApplePlaybackAuthorization): DrmSession {
        val drm = MediaDrm(C.WIDEVINE_UUID)
        var id: ByteArray? = null
        try {
            id = drm.openSession()
            val pssh = track.widevinePssh ?: throw IOException(BackendText.licenseRejected)
            val uri = track.widevineUri ?: throw IOException(BackendText.licenseRejected)
            val request = drm.getKeyRequest(id, pssh, "audio/mp4", MediaDrm.KEY_TYPE_STREAMING, null)
            authorization.requireCurrent()
            val license = authorization.license(track.media.adamId, uri, request.data)
            authorization.requireCurrent()
            try { drm.provideKeyResponse(id, license) } finally { license.fill(0) }
            if (pssh.size < 48 || pssh[8].toInt() != 1 ||
                ByteBuffer.wrap(pssh, 28, 4).order(ByteOrder.BIG_ENDIAN).int != 1) throw IOException(BackendText.licenseRejected)
            return DrmSession(drm, id, drm.getCryptoSession(id, "AES/CTR/NoPadding", "HmacSHA256"), pssh.copyOfRange(32, 48))
        } catch (error: Throwable) {
            try { if (id != null) drm.closeSession(id) } finally { drm.release() }
            throw error
        }
    }

    private class DrmSession(val drm: MediaDrm, val id: ByteArray, val crypto: MediaDrm.CryptoSession, val kid: ByteArray) {
        fun decrypt(bytes: ByteArray, offset: Int, size: Int, iv: ByteArray) {
            val encrypted = bytes.copyOfRange(offset, offset + size)
            val plain = crypto.decrypt(kid, encrypted, iv)
            try {
                if (plain.size != size) throw IOException(BackendText.licenseRejected)
                plain.copyInto(bytes, offset)
            } finally { plain.fill(0) }
        }
        fun close() { try { drm.closeSession(id) } finally { drm.release() } }
    }
}
