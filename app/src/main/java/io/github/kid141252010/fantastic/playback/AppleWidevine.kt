package io.github.kid141252010.fantastic.playback

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.MediaDrmCallback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.UUID

/** Widevine license relay for the Apple AAC-LC-only path; never retries another DRM system. */
@UnstableApi
internal class AppleWidevineCallback(
    private val adamId: String,
    private val uri: String,
    private val authorization: ApplePlaybackAuthorization,
) : MediaDrmCallback {

    override fun executeProvisionRequest(uuid: UUID, request: ExoMediaDrm.ProvisionRequest): ByteArray =
        throw IOException(LICENSE_REJECTED)

    override fun executeKeyRequest(uuid: UUID, request: ExoMediaDrm.KeyRequest): ByteArray {
        if (uuid != C.WIDEVINE_UUID) throw IOException(LICENSE_REJECTED)
        try {
            return runBlocking(Dispatchers.IO) {
                authorization.requireCurrent()
                authorization.license(adamId, uri, request.data).also { authorization.requireCurrent() }
            }
        } catch (error: IOException) {
            if (error.message == LICENSE_REJECTED) throw error
            throw IOException(LICENSE_REJECTED, error)
        } catch (error: Exception) {
            throw IOException(LICENSE_REJECTED, error)
        }
    }

    companion object {
        const val LICENSE_REJECTED = "这首歌的 Widevine 许可未被设备接受"
    }
}

@UnstableApi
internal fun appleWidevineSessionManager(track: AppleResolvedTrack,
    authorization: ApplePlaybackAuthorization): DefaultDrmSessionManager {
    val uri = track.widevineUri ?: throw IOException(AppleWidevineCallback.LICENSE_REJECTED)
    val callback = AppleWidevineCallback(track.media.adamId, uri, authorization)
    return DefaultDrmSessionManager.Builder()
        .setUuidAndExoMediaDrmProvider(C.WIDEVINE_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
        .setMultiSession(false)
        .build(callback)
}
