package io.github.kid141252010.fantastic.fonts

import android.content.Context
import android.util.AtomicFile
import android.util.Base64
import java.io.File
import java.io.IOException
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl

@Serializable
private data class SignedFontCatalog(val catalog: String, val signature: String)

/** The APK key, never the transfer proxy, authorizes new font identities. */
internal class FontCatalogStore(private val context: Context, private val root: File) {
    private val json = Json { ignoreUnknownKeys = false }
    private val manifest = AtomicFile(File(root, "trusted-catalog.json"))
    private val key by lazy {
        val bytes = context.assets.open("fonts/catalog.pub").use { it.readBytes() }
        KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.decode(bytes, Base64.DEFAULT)))
    }

    fun load(): FontCatalog {
        val builtIn = verify(context.assets.open("fonts/catalog.json").use { it.readBytes() },
            context.assets.open("fonts/catalog.sig").use { it.readBytes() })
        return try {
            val envelope = json.decodeFromString<SignedFontCatalog>(manifest.readFully().toString(Charsets.UTF_8))
            val saved = verify(Base64.decode(envelope.catalog, Base64.DEFAULT), envelope.signature.toByteArray())
            if (saved.version >= builtIn.version) saved else builtIn
        } catch (_: IOException) { builtIn }
        catch (_: IllegalArgumentException) { builtIn }
    }

    fun verify(bytes: ByteArray, signatureBytes: ByteArray): FontCatalog {
        if (bytes.size > MAX_BYTES || signatureBytes.size > 4096) throw FontFailure(FontMessage(FontProblem.CatalogSignature, "size"))
        val verifier = Signature.getInstance("SHA256withRSA")
        verifier.initVerify(key); verifier.update(bytes)
        val valid = try { verifier.verify(Base64.decode(signatureBytes, Base64.DEFAULT)) }
            catch (_: IllegalArgumentException) { false } catch (_: java.security.SignatureException) { false }
        if (!valid) throw FontFailure(FontMessage(FontProblem.CatalogSignature, "signature"))
        val catalog = try { json.decodeFromString<FontCatalog>(bytes.toString(Charsets.UTF_8)) }
            catch (_: IllegalArgumentException) { throw FontFailure(FontMessage(FontProblem.CatalogVersion, "schema")) }
        validate(catalog)
        return catalog
    }

    fun save(bytes: ByteArray, sig: ByteArray) {
        val envelope = SignedFontCatalog(Base64.encodeToString(bytes, Base64.NO_WRAP), sig.toString(Charsets.UTF_8))
        FontTransfer.writeAtomic(manifest, json.encodeToString(envelope).toByteArray())
    }

    private fun validate(catalog: FontCatalog) {
        fun valid(condition: Boolean) { if (!condition) throw FontFailure(FontMessage(FontProblem.CatalogVersion, "schema")) }
        valid(catalog.schema == 1 && catalog.version > 0 && catalog.packages.size == 1)
        val pack = catalog.packages.single()
        valid(pack.id == "pingfang" && pack.minApi == 29 && pack.files.size == 1 && pack.version.length in 1..128)
        val file = pack.files.single()
        valid(file.id == "pingfang_ui_vf.ttc" && file.size in 1..100_000_000 && file.sha256.matches(Regex("[a-f0-9]{64}")))
        valid(file.faces.map { it.index } == listOf(0, 1, 2) && file.faces.all { it.weight == 400 })
        val source = file.transport
        val url = try { source.url.toHttpUrl() } catch (_: IllegalArgumentException) { throw FontFailure(FontMessage(FontProblem.CatalogVersion, "url")) }
        valid(url.scheme == "https" && url.host == "github.com" && url.username.isEmpty() && url.password.isEmpty())
        valid(url.encodedPath.startsWith("/ACT-02/PingFangUI-VF/releases/download/"))
        valid(source.redirectHosts.all { it in SOURCE_HOSTS } && source.size == file.size)
    }

    companion object {
        const val MAX_BYTES = 256_000L
        const val URL = "https://raw.githubusercontent.com/kid141252010/Fantastic-Android/main/app/src/main/assets/fonts/catalog.json"
        const val SIGNATURE_URL = "https://raw.githubusercontent.com/kid141252010/Fantastic-Android/main/app/src/main/assets/fonts/catalog.sig"
        private val SOURCE_HOSTS = setOf("github.com", "raw.githubusercontent.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")
    }
}
