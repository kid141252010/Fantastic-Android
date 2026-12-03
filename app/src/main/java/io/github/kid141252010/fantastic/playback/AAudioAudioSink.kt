package io.github.kid141252010.fantastic.playback

import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Sends supported decoded PCM to AAudio; Media3 remains the decoder and compatibility fallback. */
@UnstableApi
internal class AAudioAudioSink(
    private val fallback: AudioSink,
) : AudioSink by fallback {
    private enum class Route { FALLBACK, AAUDIO, FAILED }

    private var route = Route.FALLBACK
    private var format: Format? = null
    private var handle = 0L
    private val clockSnapshot = ByteBuffer.allocateDirect(24).order(ByteOrder.nativeOrder())
    private var sampleRate = 0
    private var inputBytesPerFrame = 0
    private var playing = false
    private var started = false
    private var inputEnded = false
    private var forceFallback = false
    private var reopenPending = false
    private var failure: AudioSink.WriteException? = null
    private var errorReported = false
    private var listener: AudioSink.Listener? = null

    private var audioAttributes = AudioAttributes.DEFAULT
    private var audioSessionId = C.AUDIO_SESSION_ID_UNSET
    private var auxEffectInfo = AuxEffectInfo(AuxEffectInfo.NO_AUX_EFFECT_ID, 0f)
    private var preferredDevice: AudioDeviceInfo? = null
    private var playbackParameters = PlaybackParameters.DEFAULT
    private var skipSilenceEnabled = false
    private var volume = 1f
    private var outputStreamOffsetUs = 0L
    private var configuredBufferSize = 0
    private var hasOutputChannelMapping = false
    private var tunneling = false
    private var lastNativeError = 0
    private var disconnectReported = false
    private var pendingBufferBaseFrames = 0L
    private var pendingBufferEpochFrames = 0L

    private var mediaTimeOriginUs = C.TIME_UNSET
    private var submittedFrames = 0L
    private var lastPresentedFrames = 0L
    private var lastPositionUs = AudioSink.CURRENT_POSITION_NOT_SET

    private var pendingBuffer: ByteBuffer? = null
    private var pendingBufferPresentationTimeUs = C.TIME_UNSET
    private var pendingBufferFrames = 0L
    private var fallbackBuffer: ByteBuffer? = null
    private var fallbackBufferPresentationTimeUs = C.TIME_UNSET

    @Synchronized
    override fun setListener(listener: AudioSink.Listener) {
        this.listener = listener
        fallback.setListener(listener)
    }

    @Synchronized
    override fun configure(format: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        closeAaudio()
        fallback.configure(format, specifiedBufferSize, outputChannels)
        this.format = format
        configuredBufferSize = specifiedBufferSize
        hasOutputChannelMapping = outputChannels != null
        resetClock()
        inputEnded = false
        failure = null
        errorReported = false
        lastNativeError = 0
        disconnectReported = false
        pendingBuffer = null
        pendingBufferPresentationTimeUs = C.TIME_UNSET
        pendingBufferFrames = 0L
        pendingBufferBaseFrames = 0L
        pendingBufferEpochFrames = 0L
        fallbackBuffer = null
        fallbackBufferPresentationTimeUs = C.TIME_UNSET
        reopenPending = false
        forceFallback = !isEligible(format)
        route = Route.FALLBACK
        if (!forceFallback && openAaudio()) route = Route.AAUDIO
    }

    @Synchronized
    override fun play() {
        playing = true
        when (route) {
            Route.FALLBACK -> fallback.play()
            Route.AAUDIO -> if (submittedFrames > 0L && !started && !startAaudio()) {
                if (AAudioNative.disconnected(handle)) markDisconnected() else fail(lastNativeError)
            }
            Route.FAILED -> Unit
        }
    }

    @Synchronized
    override fun pause() {
        playing = false
        when (route) {
            Route.FALLBACK -> fallback.pause()
            Route.AAUDIO -> if (started) {
                val result = AAudioNative.pause(handle)
                if (result == AAUDIO_OK) started = false
                else if (AAudioNative.disconnected(handle)) markDisconnected()
                else fail(result)
            }
            Route.FAILED -> Unit
        }
    }

    @Synchronized
    override fun handleDiscontinuity() {
        fallback.handleDiscontinuity()
        if (route == Route.AAUDIO) reopenPending = true
    }

    @Synchronized
    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        failure?.let { throw it }
        if (route != Route.AAUDIO) return handleFallback(buffer, presentationTimeUs, encodedAccessUnitCount)

        if (inputEnded) {
            inputEnded = false
            reopenPending = true
        }
        if (presentationTimeUs == C.TIME_UNSET || presentationTimeUs == Long.MIN_VALUE ||
            !buffer.isDirect || encodedAccessUnitCount != 1 ||
            buffer.remaining() % inputBytesPerFrame != 0) {
            forceFallback = true
        }
        if (forceFallback) {
            val pending = hasAaudioPendingData()
            failure?.let { throw it }
            if (pending) return false
            switchToFallback(buffer, presentationTimeUs)
            return handleFallback(buffer, adjustedFallbackTime(buffer, presentationTimeUs), encodedAccessUnitCount)
        }
        if (reopenPending) {
            val pending = hasAaudioPendingData()
            failure?.let { throw it }
            if (pending) return false
            val restartTimeUs = adjustedFallbackTime(buffer, presentationTimeUs)
            if (pendingBuffer === buffer && pendingBufferFrames > 0L) {
                pendingBufferBaseFrames = pendingBufferFrames
                pendingBufferEpochFrames = 0L
            }
            closeAaudio()
            resetClock()
            if (pendingBuffer === buffer && pendingBufferFrames > 0L) mediaTimeOriginUs = restartTimeUs
            reopenPending = false
            if (!openAaudio()) {
                switchToFallback(buffer, restartTimeUs)
                return handleFallback(buffer, restartTimeUs, encodedAccessUnitCount)
            }
        }
        if (buffer.remaining() == 0) return true
        if (handle <= 0L) {
            if (!openAaudio()) {
                switchToFallback(buffer, presentationTimeUs)
                return handleFallback(buffer, presentationTimeUs, encodedAccessUnitCount)
            }
        }

        beginPendingBuffer(buffer, presentationTimeUs)
        if (mediaTimeOriginUs == C.TIME_UNSET) mediaTimeOriginUs = presentationTimeUs
        val before = buffer.position()
        val accepted = AAudioNative.write(handle, buffer, before, buffer.remaining())
        if (accepted < 0) {
            if (AAudioNative.disconnected(handle)) {
                markDisconnected()
                switchToFallback(buffer, presentationTimeUs)
                return handleFallback(buffer, presentationTimeUs, encodedAccessUnitCount)
            }
            if (submittedFrames == 0L && pendingBufferFrames == 0L) {
                switchToFallback(buffer, presentationTimeUs)
                return handleFallback(buffer, presentationTimeUs, encodedAccessUnitCount)
            }
            throw fail(accepted)
        }
        if (accepted == 0) return false
        val acceptedBytes = Math.multiplyExact(accepted, inputBytesPerFrame)
        if (acceptedBytes > buffer.remaining()) throw fail(AudioTrack.ERROR_BAD_VALUE)

        if (playing && !started && !startAaudio()) {
            if (AAudioNative.disconnected(handle)) {
                markDisconnected()
                switchToFallback(buffer, presentationTimeUs)
                return handleFallback(buffer, presentationTimeUs, encodedAccessUnitCount)
            }
            if (submittedFrames == 0L && pendingBufferFrames == 0L) {
                switchToFallback(buffer, presentationTimeUs)
                return handleFallback(buffer, presentationTimeUs, encodedAccessUnitCount)
            }
            throw fail(lastNativeError)
        }

        buffer.position(before + acceptedBytes)
        submittedFrames = Math.addExact(submittedFrames, accepted.toLong())
        pendingBufferFrames = Math.addExact(pendingBufferFrames, accepted.toLong())
        pendingBufferEpochFrames = Math.addExact(pendingBufferEpochFrames, accepted.toLong())
        if (!buffer.hasRemaining()) {
            pendingBuffer = null
            pendingBufferPresentationTimeUs = C.TIME_UNSET
            pendingBufferFrames = 0L
            pendingBufferBaseFrames = 0L
            pendingBufferEpochFrames = 0L
            inputEnded = false
            return true
        }
        return false
    }

    @Synchronized
    override fun playToEndOfStream() {
        if (route != Route.AAUDIO) {
            if (route == Route.FAILED) failure?.let { throw it }
            inputEnded = true
            fallback.playToEndOfStream()
            return
        }
        failure?.let { throw it }
        inputEnded = true
        if (playing && submittedFrames > 0L && !started && !startAaudio()) {
            if (AAudioNative.disconnected(handle)) markDisconnected() else throw fail(lastNativeError)
        }
    }

    @Synchronized
    override fun isEnded(): Boolean {
        if (route == Route.FAILED) return inputEnded
        if (route != Route.AAUDIO) return fallback.isEnded()
        if (!inputEnded || hasAaudioPendingData()) return false
        if (forceFallback) {
            closeAaudio()
            route = Route.FALLBACK
            if (playing) fallback.play()
            return true
        }
        if (started) {
            val result = AAudioNative.pause(handle)
            if (result == AAUDIO_OK) started = false
            else if (AAudioNative.disconnected(handle)) markDisconnected()
            else fail(result)
        }
        return true
    }

    @Synchronized
    override fun hasPendingData(): Boolean = when (route) {
        Route.FALLBACK -> fallback.hasPendingData()
        Route.AAUDIO -> hasAaudioPendingData()
        Route.FAILED -> false
    }

    @Synchronized
    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        if (route != Route.AAUDIO) {
            return if (route == Route.FAILED) lastPositionUs else fallback.getCurrentPositionUs(sourceEnded)
        }
        if (handle <= 0L || sampleRate <= 0 || mediaTimeOriginUs == C.TIME_UNSET) return lastPositionUs
        if (AAudioNative.disconnected(handle)) {
            markDisconnected()
            return lastPositionUs
        }
        if (!AAudioNative.mediaClockSnapshot(handle, clockSnapshot)) return lastPositionUs
        val mediaFrames = clockSnapshot.getLong(0)
        val timestampNs = clockSnapshot.getLong(8)
        if (mediaFrames < 0L || mediaFrames > submittedFrames || timestampNs < 0L) return lastPositionUs
        val mediaClockAdvancing = clockSnapshot.getLong(16) != 0L
        var estimatedFrames = mediaFrames
        val nowNs = System.nanoTime()
        if (mediaClockAdvancing && playing && started && nowNs >= timestampNs) {
            val elapsedFrames = framesFromNanos(nowNs - timestampNs, sampleRate)
            estimatedFrames = mediaFrames + minOf(elapsedFrames, submittedFrames - mediaFrames)
        }
        lastPresentedFrames = maxOf(lastPresentedFrames, estimatedFrames)
        val positionUs = mediaTimeOriginUs + framesToUs(lastPresentedFrames, sampleRate) + outputStreamOffsetUs
        lastPositionUs = positionUs
        return positionUs
    }

    @Synchronized
    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        this.playbackParameters = playbackParameters
        fallback.setPlaybackParameters(playbackParameters)
        updateFallbackRequirement()
    }

    @Synchronized
    override fun getPlaybackParameters(): PlaybackParameters =
        if (route == Route.AAUDIO) playbackParameters else fallback.getPlaybackParameters()

    @Synchronized
    override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {
        this.skipSilenceEnabled = skipSilenceEnabled
        fallback.setSkipSilenceEnabled(skipSilenceEnabled)
        updateFallbackRequirement()
    }

    @Synchronized
    override fun getSkipSilenceEnabled(): Boolean =
        if (route == Route.AAUDIO) skipSilenceEnabled else fallback.getSkipSilenceEnabled()

    @Synchronized
    override fun setAudioAttributes(audioAttributes: AudioAttributes) {
        this.audioAttributes = audioAttributes
        fallback.setAudioAttributes(audioAttributes)
        updateFallbackRequirement()
    }

    @Synchronized
    override fun getAudioAttributes(): AudioAttributes = audioAttributes

    @Synchronized
    override fun setAudioSessionId(audioSessionId: Int) {
        this.audioSessionId = audioSessionId
        fallback.setAudioSessionId(audioSessionId)
        updateFallbackRequirement()
    }

    @Synchronized
    override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) {
        this.auxEffectInfo = auxEffectInfo
        fallback.setAuxEffectInfo(auxEffectInfo)
        updateFallbackRequirement()
    }

    @Synchronized
    override fun setPreferredDevice(preferredDevice: AudioDeviceInfo?) {
        if (this.preferredDevice?.id == preferredDevice?.id) return
        this.preferredDevice = preferredDevice
        fallback.setPreferredDevice(preferredDevice)
        if (route == Route.AAUDIO) reopenPending = true
    }

    @Synchronized
    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
        this.outputStreamOffsetUs = outputStreamOffsetUs
        fallback.setOutputStreamOffsetUs(outputStreamOffsetUs)
    }

    @Synchronized
    override fun enableTunnelingV21() {
        tunneling = true
        fallback.enableTunnelingV21()
        updateFallbackRequirement()
    }

    @Synchronized
    override fun disableTunneling() {
        tunneling = false
        fallback.disableTunneling()
        updateFallbackRequirement()
    }

    @Synchronized
    override fun setVolume(volume: Float) {
        this.volume = volume
        fallback.setVolume(volume)
        if (route == Route.AAUDIO) {
            val result = AAudioNative.setVolume(handle, volume)
            if (result != AAUDIO_OK) {
                if (AAudioNative.disconnected(handle)) markDisconnected() else fail(result)
            }
        }
    }

    @Synchronized
    override fun flush() {
        fallback.flush()
        closeAaudio()
        resetClock()
        inputEnded = false
        failure = null
        errorReported = false
        lastNativeError = 0
        disconnectReported = false
        pendingBuffer = null
        pendingBufferPresentationTimeUs = C.TIME_UNSET
        pendingBufferFrames = 0L
        pendingBufferBaseFrames = 0L
        pendingBufferEpochFrames = 0L
        fallbackBuffer = null
        fallbackBufferPresentationTimeUs = C.TIME_UNSET
        reopenPending = false
        forceFallback = format == null || !isEligible(checkNotNull(format))
        route = Route.FALLBACK
        if (!forceFallback && openAaudio()) route = Route.AAUDIO
    }

    @Synchronized
    override fun reset() {
        closeAaudio()
        fallback.reset()
        configuredBufferSize = 0
        hasOutputChannelMapping = false
        tunneling = false
        format = null
        route = Route.FALLBACK
        forceFallback = false
        reopenPending = false
        inputEnded = false
        failure = null
        errorReported = false
        lastNativeError = 0
        disconnectReported = false
        pendingBuffer = null
        pendingBufferPresentationTimeUs = C.TIME_UNSET
        pendingBufferFrames = 0L
        pendingBufferBaseFrames = 0L
        pendingBufferEpochFrames = 0L
        fallbackBuffer = null
        fallbackBufferPresentationTimeUs = C.TIME_UNSET
        resetClock()
    }

    @Synchronized
    override fun release() {
        closeAaudio()
        fallback.release()
        format = null
        route = Route.FALLBACK
        resetClock()
    }

    private fun isEligible(format: Format): Boolean {
        if (!AAudioNative.available || Build.VERSION.SDK_INT < 26 ||
            format.sampleMimeType != MimeTypes.AUDIO_RAW || format.drmInitData != null ||
            format.sampleRate <= 0 || format.channelCount !in 1..2 ||
            format.encoderDelay > 0 || format.encoderPadding > 0 ||
            configuredBufferSize != 0 || hasOutputChannelMapping || tunneling ||
            !isPcmEncodingSupported(format.pcmEncoding)) return false
        if (audioAttributes.usage != C.USAGE_MEDIA ||
            audioAttributes.contentType != C.AUDIO_CONTENT_TYPE_MUSIC ||
            audioAttributes.flags != 0 ||
            audioAttributes.allowedCapturePolicy != AudioAttributes.DEFAULT.allowedCapturePolicy ||
            audioAttributes.spatializationBehavior != AudioAttributes.DEFAULT.spatializationBehavior) return false
        if (audioSessionId != C.AUDIO_SESSION_ID_UNSET ||
            auxEffectInfo.effectId != AuxEffectInfo.NO_AUX_EFFECT_ID ||
            !playbackParameters.equals(PlaybackParameters.DEFAULT) || skipSilenceEnabled) return false
        return true
    }

    private fun openAaudio(): Boolean {
        val currentFormat = format ?: return false
        if (!AAudioNative.available || Build.VERSION.SDK_INT < 26) return false
        val newHandle = try {
            AAudioNative.open(currentFormat.sampleRate, currentFormat.channelCount,
                currentFormat.pcmEncoding, Build.VERSION.SDK_INT, preferredDevice?.id ?: 0)
        } catch (error: UnsatisfiedLinkError) {
            Log.e(TAG, "AAudio JNI entry point unavailable; using Media3 AudioTrack", error)
            return false
        }
        if (newHandle <= 0L) {
            Log.w(TAG, "AAudio open failed code=$newHandle rate=${currentFormat.sampleRate} channels=${currentFormat.channelCount} pcm=${currentFormat.pcmEncoding}; using Media3 AudioTrack")
            return false
        }
        handle = newHandle
        sampleRate = AAudioNative.sampleRate(handle)
        val outputEncoding = AAudioNative.outputEncoding(handle)
        if (sampleRate != currentFormat.sampleRate || AAudioNative.channels(handle) != currentFormat.channelCount ||
            outputEncoding !in SUPPORTED_OUTPUT_ENCODINGS) {
            closeAaudio()
            return false
        }
        inputBytesPerFrame = Math.multiplyExact(currentFormat.channelCount, bytesPerSample(currentFormat.pcmEncoding))
        if (AAudioNative.setVolume(handle, volume) != AAUDIO_OK) {
            closeAaudio()
            return false
        }
        started = false
        route = Route.AAUDIO
        Log.i(TAG, "AAudio PCM output active rate=$sampleRate channels=${currentFormat.channelCount} pcm=${currentFormat.pcmEncoding} output=$outputEncoding api=${Build.VERSION.SDK_INT}")
        return true
    }

    private fun startAaudio(): Boolean {
        if (handle <= 0L || started) return handle > 0L
        val result = AAudioNative.start(handle)
        if (result == AAUDIO_OK) {
            started = true
            lastNativeError = 0
            return true
        }
        lastNativeError = result
        return false
    }

    private fun hasAaudioPendingData(): Boolean {
        if (handle <= 0L || route == Route.FAILED) return false
        if (AAudioNative.disconnected(handle)) {
            markDisconnected()
            return false
        }
        return AAudioNative.hasPendingData(handle)
    }
    private fun markDisconnected() {
        forceFallback = true
        if (!disconnectReported) {
            disconnectReported = true
            Log.w(TAG, "AAudio output disconnected; handing off to Media3 AudioTrack")
        }
    }
    private fun beginPendingBuffer(buffer: ByteBuffer, presentationTimeUs: Long) {
        if (pendingBuffer == null) {
            pendingBuffer = buffer
            pendingBufferPresentationTimeUs = presentationTimeUs
            pendingBufferFrames = 0L
            pendingBufferBaseFrames = 0L
            pendingBufferEpochFrames = 0L
        } else if (pendingBuffer !== buffer || pendingBufferPresentationTimeUs != presentationTimeUs) {
            throw fail(AudioTrack.ERROR_BAD_VALUE)
        }
    }

    private fun adjustedFallbackTime(buffer: ByteBuffer, presentationTimeUs: Long): Long {
        if (pendingBuffer !== buffer || pendingBufferFrames == 0L) return presentationTimeUs
        val rate = format?.sampleRate ?: sampleRate
        return pendingBufferPresentationTimeUs + framesToUs(pendingBufferFrames, rate)
    }

    private fun handleFallback(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        val forwardedTime = if (fallbackBuffer === buffer) fallbackBufferPresentationTimeUs else presentationTimeUs
        val handled = fallback.handleBuffer(buffer, forwardedTime, encodedAccessUnitCount)
        if (fallbackBuffer === buffer && handled) {
            fallbackBuffer = null
            fallbackBufferPresentationTimeUs = C.TIME_UNSET
        }
        return handled
    }

    private fun switchToFallback(buffer: ByteBuffer, presentationTimeUs: Long) {
        val disconnected = handle > 0L && AAudioNative.disconnected(handle)
        var framesPresentedInBuffer = pendingBufferFrames
        if (disconnected && pendingBuffer === buffer) {
            val bufferStartFrame = (submittedFrames - pendingBufferEpochFrames).coerceAtLeast(0L)
            val presentedInEpoch = (lastPresentedFrames - bufferStartFrame)
                .coerceIn(0L, pendingBufferEpochFrames)
            framesPresentedInBuffer = pendingBufferBaseFrames + presentedInEpoch
            val framesToReplay = pendingBufferFrames - framesPresentedInBuffer
            val bytesToRewind = Math.toIntExact(Math.multiplyExact(framesToReplay, inputBytesPerFrame.toLong()))
            if (bytesToRewind > 0) buffer.position(buffer.position() - bytesToRewind)
        }
        val currentRate = format?.sampleRate?.takeIf { it > 0 } ?: sampleRate
        val fallbackTime = if (pendingBuffer === buffer) {
            pendingBufferPresentationTimeUs + framesToUs(framesPresentedInBuffer, currentRate)
        } else presentationTimeUs
        if (pendingBuffer === buffer && (pendingBufferFrames > 0L || disconnected)) {
            fallbackBuffer = buffer
            fallbackBufferPresentationTimeUs = fallbackTime
        }
        closeAaudio()
        route = Route.FALLBACK
        forceFallback = true
        resetClock()
        pendingBuffer = null
        pendingBufferPresentationTimeUs = C.TIME_UNSET
        pendingBufferFrames = 0L
        pendingBufferBaseFrames = 0L
        pendingBufferEpochFrames = 0L
        if (playing) fallback.play()
        Log.w(TAG, "AAudio PCM route unavailable for current stream; continuing with Media3 AudioTrack")
    }

    private fun fail(errorCode: Int): AudioSink.WriteException {
        val existing = failure
        if (existing != null) return existing
        val currentFormat = format ?: Format.Builder().build()
        val created = AudioSink.WriteException(errorCode, currentFormat, false)
        failure = created
        route = Route.FAILED
        closeAaudio()
        if (!errorReported) {
            errorReported = true
            Log.e(TAG, "AAudio PCM stream failed error=$errorCode")
            listener?.onAudioSinkError(created)
        }
        return created
    }

    private fun updateFallbackRequirement() {
        val currentFormat = format ?: return
        forceFallback = !isEligible(currentFormat)
    }

    private fun closeAaudio() {
        val oldHandle = handle
        handle = 0L
        started = false
        if (oldHandle > 0L) AAudioNative.close(oldHandle)
    }

    private fun resetClock() {
        sampleRate = 0
        inputBytesPerFrame = 0
        mediaTimeOriginUs = C.TIME_UNSET
        submittedFrames = 0L
        lastPresentedFrames = 0L
        lastPositionUs = AudioSink.CURRENT_POSITION_NOT_SET
    }

    private fun isPcmEncodingSupported(encoding: Int): Boolean = encoding in SUPPORTED_INPUT_ENCODINGS

    private fun bytesPerSample(encoding: Int): Int = when (encoding) {
        C.ENCODING_PCM_8BIT -> 1
        C.ENCODING_PCM_16BIT -> 2
        C.ENCODING_PCM_FLOAT, C.ENCODING_PCM_32BIT -> 4
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        else -> 0
    }

    private fun framesToUs(frames: Long, rate: Int): Long =
        (frames / rate) * MICROS_PER_SECOND + (frames % rate) * MICROS_PER_SECOND / rate
    private fun framesFromNanos(nanos: Long, rate: Int): Long {
        val seconds = nanos / NANOS_PER_SECOND
        val wholeFrames = if (seconds > Long.MAX_VALUE / rate) Long.MAX_VALUE else seconds * rate
        val fractionalFrames = (nanos % NANOS_PER_SECOND) * rate / NANOS_PER_SECOND
        return if (wholeFrames > Long.MAX_VALUE - fractionalFrames) Long.MAX_VALUE
        else wholeFrames + fractionalFrames
    }

    private companion object {
        const val TAG = "FantasticPlayback"
        const val AAUDIO_OK = 0
        const val NANOS_PER_SECOND = 1_000_000_000L
        const val MICROS_PER_SECOND = 1_000_000L
        val SUPPORTED_INPUT_ENCODINGS = setOf(
            C.ENCODING_PCM_8BIT,
            C.ENCODING_PCM_16BIT,
            C.ENCODING_PCM_FLOAT,
            AudioFormat.ENCODING_PCM_24BIT_PACKED,
            C.ENCODING_PCM_32BIT,
        )
        val SUPPORTED_OUTPUT_ENCODINGS = setOf(
            C.ENCODING_PCM_16BIT,
            C.ENCODING_PCM_FLOAT,
            AudioFormat.ENCODING_PCM_24BIT_PACKED,
            C.ENCODING_PCM_32BIT,
        )
    }
}

/** Keeps Media3's decoder/renderers and encoded/DRM output paths; only decoded PCM is redirected. */
@UnstableApi
internal class AAudioRenderersFactory(context: android.content.Context) : DefaultRenderersFactory(context) {
    protected override fun buildAudioSink(
        context: android.content.Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink? {
        val fallback = super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams)
            ?: return null
        return AAudioAudioSink(fallback)
    }
}
