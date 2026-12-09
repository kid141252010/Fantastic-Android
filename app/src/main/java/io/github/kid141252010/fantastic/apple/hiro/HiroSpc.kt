// SPDX-License-Identifier: AGPL-3.0-only
// Hiro d2c8a1ac spc.py; Kotone ed1618b6 container.py, generator.py and device_auth.py.
// Modified 2026-12-09: pure Kotlin/JCA, explicit OAEP-SHA256/MGF1-SHA256 per
// pinned container.py:142-154 (not SHA1), service-memory-only session materials.
//
// Kotone portions: MIT License, Copyright (c) 2026 WorldObservationLog.
// Permission is hereby granted, free of charge, to any person obtaining a copy
// of this software and associated documentation files (the "Software"), to deal
// in the Software without restriction, including without limitation the rights
// to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
// copies of the Software, and to permit persons to whom the Software is
// furnished to do so, subject to the following conditions:
// The above copyright notice and this permission notice shall be included in all
// copies or substantial portions of the Software.
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
// IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
// FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
// AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
// LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
// OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
package io.github.kid141252010.fantastic.apple.hiro

import java.nio.ByteBuffer
import java.security.GeneralSecurityException

internal class SpcMaterials(
    val spck: ByteArray,
    val dataIv: ByteArray,
    val antiReplaySeed: ByteArray,
    val r2: ByteArray,
    val dask: ByteArray,
    val sk: ByteArray,
    val hu: ByteArray,
    val r1: ByteArray,
    val r1Integrity: ByteArray,
    val assetId: String,
    val mediaPlayback: ByteArray,
) : AutoCloseable {
    var isCleared: Boolean = false
        private set
    override fun close() {
        isCleared = true
        arrayOf(spck, dataIv, antiReplaySeed, r2, dask, sk, hu, r1, r1Integrity, mediaPlayback).forEach { it.fill(0) }
    }
}

internal class SpcArtifact(val bytes: ByteArray, val materials: SpcMaterials) : AutoCloseable {
    override fun close() {
        bytes.fill(0)
        materials.close()
    }
}

internal object HiroSpc {
    private val extKey = HiroCrypto.unhex("f715c8febb21243c64c45613cf9242d5")
    private val extIv = HiroCrypto.unhex("3a27b20fcb62675af49a43a879178f67")
    private val protocolUuid = HiroCrypto.unhex("6644ff2ba87c99b6ff9655270cd068a6")
    private val encryptionSeed = HiroCrypto.unhex("70d1e6c34f07e849b3a624340f4f176d")
    private val ivSeed = HiroCrypto.unhex("c11b3ed1a3803f4e1322a08803145ac6")
    private val integritySeed = HiroCrypto.unhex("96d3435f6ef08d7d121fa86b253e4ac9")

    /** Exact Hiro default: baseline nineteen TLLVs in the SPC v2 container. */
    fun buildSpc(certDer: ByteArray, keyUri: String, adamId: Long): SpcArtifact =
        build(certDer, keyUri, adamId, 2)

    /** Same default request materials, packaged as Kotone SPC v3 (not a video profile). */
    fun buildSpcV3(certDer: ByteArray, keyUri: String, adamId: Long): SpcArtifact =
        build(certDer, keyUri, adamId, 3)

    private fun build(certDer: ByteArray, keyUri: String, adamId: Long, version: Int): SpcArtifact {
        if (keyUri.isEmpty() || keyUri.length > 65536 || keyUri.toByteArray(Charsets.UTF_8).size > 65536 || adamId < 0) invalid()
        // Hiro's v3 repackaging still constructs its default ExtDeviceAuth against v2's leaf.
        val baselineLeaf = HiroFpsCertificate.selectLeaf(certDer)
        val r2 = HiroCrypto.random(21)
        val dask = try {
            HiroKotoneSession.dfunc(r2)
        } catch (_: GeneralSecurityException) {
            r2.fill(0)
            throw HiroError("apple_fps_spc_crypto_failed")
        }
        val material = SpcMaterials(
            HiroCrypto.random(16), HiroCrypto.random(16), HiroCrypto.random(16), r2, dask,
            HiroCrypto.random(16), HiroCrypto.random(20), HiroCrypto.random(44), HiroCrypto.random(16), keyUri,
            ByteBuffer.allocate(16).putInt((System.currentTimeMillis() / 1000).toInt())
                .putInt(0xf4dee5a2.toInt()).putLong(HiroKotoneSession.movieId()).array(),
        )
        val temporary = ArrayList<ByteArray>()
        fun keep(bytes: ByteArray): ByteArray = bytes.also { temporary.add(it) }
        try {
            val r1Iv = keep(HiroCrypto.random(16))
            val r1Plain = keep(material.sk + material.hu + material.r1 + material.r1Integrity)
            val sessionBlob = keep(r1Iv + keep(HiroCrypto.aesCbcEncrypt(dask, r1Iv, r1Plain)))
            val extPlain = keep(
                HiroCrypto.random(16) + HiroCrypto.unhex("0a0e000000000006") +
                    HiroCrypto.sha1(baselineLeaf.der) + ByteBuffer.allocate(4).putInt(32).array() + HiroCrypto.random(32),
            )
            val extBody = keep(HiroCrypto.aesCbcEncrypt(extKey, extIv, extPlain))
            val tllv = keep(HiroKotoneTllv.build(keyUri, material, sessionBlob, extBody))
            val bytes = if (version == 2) {
                val wrapped = HiroCrypto.rsaOaepSha256Encrypt(baselineLeaf.publicKey, material.spck)
                if (wrapped.size != 256) invalid()
                val payload = HiroCrypto.aesCbcEncrypt(material.spck, material.dataIv, tllv)
                ByteBuffer.allocate(304 + payload.size).putInt(2).putInt(0).put(material.dataIv)
                    .put(wrapped).put(HiroCrypto.sha1(baselineLeaf.der)).putInt(payload.size).put(payload).array()
            } else {
                val leaf = HiroFpsCertificate.selectLeaf(certDer, 3)
                val wrapped = HiroCrypto.rsaOaepSha256Encrypt(leaf.publicKey, material.spck)
                if (wrapped.size != 256) invalid()
                val encKey = keep(HiroCrypto.aesEcbEncrypt(material.spck, encryptionSeed))
                val iv = keep(HiroCrypto.aesEcbEncrypt(material.spck, ivSeed))
                val intKey = keep(HiroCrypto.aesEcbEncrypt(material.spck, integritySeed))
                iv.copyInto(material.dataIv)
                val payload = HiroCrypto.aesCbcEncrypt(encKey, iv, tllv)
                val macInput = ByteBuffer.allocate(304 + payload.size).put(wrapped).put(HiroCrypto.sha256(leaf.der))
                    .put(ByteArray(12)).putInt(payload.size).put(payload).array()
                ByteBuffer.allocate(328 + payload.size + 16).putInt(3).putInt(0).put(protocolUuid)
                    .put(macInput).put(HiroCrypto.cmac(intKey, macInput)).array()
            }
            return SpcArtifact(bytes, material)
        } catch (error: HiroError) {
            material.close()
            throw error
        } catch (_: GeneralSecurityException) {
            material.close()
            throw HiroError("apple_fps_spc_crypto_failed")
        } catch (_: IllegalArgumentException) {
            material.close()
            invalid()
        } finally {
            temporary.forEach { it.fill(0) }
        }
    }

    private fun invalid(): Nothing = throw HiroError("apple_fps_spc_invalid")
}
