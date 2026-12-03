package io.github.kid141252010.fantastic.playback

import android.util.Log
import java.nio.ByteBuffer

/** JNI bridge for the bounded native AAudio PCM stream. */
internal object AAudioNative {
    val available: Boolean = try {
        System.loadLibrary("fantastic_aaudio")
        true
    } catch (error: UnsatisfiedLinkError) {
        Log.e("FantasticPlayback", "AAudio native library unavailable", error)
        false
    }

    external fun open(sampleRate: Int, channels: Int, encoding: Int, apiLevel: Int, deviceId: Int): Long
    external fun write(handle: Long, buffer: ByteBuffer, offsetBytes: Int, sizeBytes: Int): Int
    external fun start(handle: Long): Int
    external fun pause(handle: Long): Int
    external fun close(handle: Long)
    external fun mediaClockSnapshot(handle: Long, output: ByteBuffer): Boolean
    external fun hasPendingData(handle: Long): Boolean
    external fun disconnected(handle: Long): Boolean
    external fun setVolume(handle: Long, volume: Float): Int
    external fun outputEncoding(handle: Long): Int
    external fun sampleRate(handle: Long): Int
    external fun channels(handle: Long): Int
}
