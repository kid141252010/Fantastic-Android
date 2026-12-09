// SPDX-License-Identifier: AGPL-3.0-only
// Hiro d2c8a1ac live.py certificate transport; Kotone ed1618b6 container.py DER selection.
// Kotone portions Copyright (c) 2026 WorldObservationLog, MIT (see licenses/kotone-mit.txt).
// Modified 2026-12-09: bounded Android AtomicFile cache, strict DER/PEM framing, stable diagnostics.
package io.github.kid141252010.fantastic.apple.hiro

import android.content.Context
import android.util.AtomicFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Base64

internal class HiroFpsCertificate(context: Context, private val http: HiroHttp) {
    private val cache = AtomicFile(File(context.noBackupFilesDir, "hiro-fps-certificates.der"))

    @Synchronized
    fun certificate(): ByteArray {
        val cached = try {
            cache.openRead().use { input ->
                val out = ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (true) {
                    val count = input.read(chunk)
                    if (count < 0) break
                    if (out.size().toLong() + count > MAX_BYTES) invalid()
                    out.write(chunk, 0, count)
                }
                normalize(out.toByteArray()).also { selectLeaf(it) }
            }
        } catch (failure: HiroError) {
            if (failure.diagnostic !in setOf("apple_fps_certificate_invalid", "apple_fps_certificate_key_mismatch")) throw failure
            cache.delete()
            null
        } catch (_: IOException) {
            cache.delete()
            null
        }
        if (cached != null) return cached
        val response = try {
            http.request(CERTIFICATE_URL, maxBytes = MAX_BYTES)
        } catch (error: java.util.concurrent.CancellationException) {
            throw error
        } catch (error: HiroError) {
            if (error.diagnostic == "apple_login_cancelled") throw error
            throw HiroError("apple_fps_certificate_fetch_failed", error.httpStatus)
        } catch (_: IOException) {
            throw HiroError("apple_fps_certificate_fetch_failed")
        }
        val bytes = response.useBody { source ->
            val uri = try { URI(response.url) } catch (_: java.net.URISyntaxException) { invalid() }
            val host = uri.host?.lowercase(java.util.Locale.ROOT).orEmpty()
            if (uri.scheme != "https" || uri.rawUserInfo != null || uri.port !in intArrayOf(-1, 443) ||
                !(host == "mzstatic.com" || host.endsWith(".mzstatic.com") ||
                    host == "apple.com" || host.endsWith(".apple.com"))
            ) invalid()
            if (response.status != 200) throw HiroError("apple_fps_certificate_fetch_failed", response.status)
            val normalized = normalize(source)
            try { normalized.copyOf() } finally { if (normalized !== source) normalized.fill(0) }
        }
        selectLeaf(bytes)
        val output = try { cache.startWrite() } catch (_: IOException) {
            throw HiroError("apple_fps_certificate_cache_failed")
        }
        try {
            output.write(bytes)
            cache.finishWrite(output)
        } catch (_: IOException) {
            cache.failWrite(output)
            throw HiroError("apple_fps_certificate_cache_failed")
        }
        return bytes
    }

    internal class Leaf(val der: ByteArray, val publicKey: RSAPublicKey)

    companion object {
        private const val CERTIFICATE_URL = "https://s.mzstatic.com/skdtool_2021_certbundle.bin"
        private const val MAX_BYTES = 1024 * 1024
        private const val BEGIN = "-----BEGIN CERTIFICATE-----"
        private const val END = "-----END CERTIFICATE-----"

        /** Kotone v2 selects the last RSA2048 leaf; v3 selects the first. */
        fun selectLeaf(bundle: ByteArray, version: Int = 2): Leaf {
            val entries = splitDer(normalize(bundle))
            var selected: Leaf? = null
            val factory = try { CertificateFactory.getInstance("X.509") } catch (_: CertificateException) { invalid() }
            for (der in entries) {
                val certificate = try {
                    val input = ByteArrayInputStream(der)
                    (factory.generateCertificate(input) as? X509Certificate)?.also {
                        if (input.available() != 0 || !it.encoded.contentEquals(der)) invalid()
                    } ?: invalid()
                } catch (_: CertificateException) {
                    invalid()
                }
                val key = certificate.publicKey
                if (key is RSAPublicKey && key.modulus.bitLength() == 2048) {
                    selected = Leaf(der, key)
                    if (version == 3) return selected
                }
            }
            return selected ?: throw HiroError("apple_fps_certificate_key_mismatch")
        }

        private fun normalize(bytes: ByteArray): ByteArray {
            if (bytes.isEmpty() || bytes.size > MAX_BYTES) invalid()
            if (bytes[0] == 0x30.toByte()) {
                splitDer(bytes)
                return bytes
            }
            // PEM permits only ASCII whitespace outside certificate blocks, never arbitrary text.
            if (bytes.any { (it.toInt() and 0xff) > 127 }) invalid()
            val text = String(bytes, Charsets.US_ASCII)
            var at = 0
            val out = ByteArrayOutputStream()
            while (at < text.length) {
                while (at < text.length && text[at] in " \t\r\n") at++
                if (at == text.length) break
                if (!text.startsWith(BEGIN, at)) invalid()
                at += BEGIN.length
                val end = text.indexOf(END, at)
                if (end < 0) invalid()
                val encoded = text.substring(at, end).filterNot { it in " \t\r\n" }
                if (encoded.isEmpty() || !encoded.all { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }) invalid()
                val der = try { Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) { invalid() }
                if (splitDer(der).size != 1 || out.size().toLong() + der.size > MAX_BYTES) invalid()
                out.write(der)
                at = end + END.length
            }
            return out.toByteArray().also { if (it.isEmpty()) invalid() }
        }

        private fun splitDer(bytes: ByteArray): List<ByteArray> {
            if (bytes.isEmpty() || bytes.size > MAX_BYTES) invalid()
            val entries = ArrayList<ByteArray>()
            var at = 0
            while (at < bytes.size) {
                val start = at
                if (bytes.size - at < 2 || bytes[at++].toInt() != 0x30) invalid()
                val first = bytes[at++].toInt() and 0xff
                val body: Long
                if (first < 128) {
                    body = first.toLong()
                } else {
                    val count = first and 0x7f
                    if (count !in 1..4 || bytes.size - at < count || bytes[at] == 0.toByte()) invalid()
                    var length = 0L
                    repeat(count) { length = (length shl 8) or (bytes[at++].toLong() and 0xff) }
                    if (length < 128) invalid()
                    body = length
                }
                val end = at.toLong() + body
                if (body == 0L || end > bytes.size.toLong()) invalid()
                entries.add(bytes.copyOfRange(start, end.toInt()))
                at = end.toInt()
            }
            return entries
        }

        private fun invalid(): Nothing = throw HiroError("apple_fps_certificate_invalid")
    }
}
