package io.github.kid141252010.fantastic.playback

/** ABI matches the existing four packaged libfantastic_temari.so libraries. */
internal object Temari {
    init { System.loadLibrary("fantastic_temari") }
    @JvmStatic external fun open(json: ByteArray): Long
    @JvmStatic external fun decrypt(handle: Long, sample: ByteArray): ByteArray?
    @JvmStatic external fun close(handle: Long)
}
