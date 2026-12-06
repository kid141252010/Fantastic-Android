package io.github.kid141252010.fantastic.fonts

import android.os.Build
import java.io.File
import kotlinx.serialization.Serializable

@Serializable internal enum class FontMode { System, Downloaded }
@Serializable internal enum class FontRouteMode { Automatic, Direct, Accelerated }
@Serializable internal enum class FontRoute { Direct, GhProxy, GhFast, GhProxyOrg }

@Serializable
internal data class FontPreferences(
    val mode: FontMode = FontMode.System,
    val routeMode: FontRouteMode = FontRouteMode.Automatic,
    val unmeteredOnly: Boolean = true,
    val acceleratorConsent: Boolean = false,
    val routes: Map<String, FontRoute> = emptyMap(),
)

@Serializable
internal data class FontTransport(val url: String, val size: Long, val redirectHosts: List<String> = emptyList())

@Serializable internal data class FontFace(val index: Int = 0, val weight: Int = 400)

@Serializable
internal data class FontFileSpec(val id: String, val size: Long, val sha256: String, val transport: FontTransport, val faces: List<FontFace>)

@Serializable
internal data class FontPackage(
    val id: String,
    val name: String,
    val version: String,
    val source: String,
    val origin: String,
    val licenses: List<String>,
    val files: List<FontFileSpec>,
    val minApi: Int = 29,
) {
    val downloadBytes: Long get() = files.sumOf { it.transport.size }
    val installedBytes: Long get() = files.sumOf { it.size }
    val supported: Boolean get() = Build.VERSION.SDK_INT >= minApi
}

@Serializable internal data class FontCatalog(val schema: Int = 1, val version: Int, val packages: List<FontPackage>)

internal enum class FontPhase { Idle, Queued, WaitingNetwork, Downloading, Paused, Verifying, Ready, Failed, Unsupported }
internal enum class FontProblem {
    Network, Offline, Metered, Background, Http, RateLimited, Range, Integrity, InvalidFont,
    Space, Io, ImportUnknown, CatalogSignature, CatalogVersion, CatalogUnchanged,
    CatalogUpdated, CatalogUnavailable, AcceleratorConsent,
}
internal data class FontMessage(val problem: FontProblem, val stage: String = "", val host: String = "", val httpCode: Int = 0, val retryAfterSeconds: Long = 0)
internal data class FontPackageState(
    val installedVersion: String? = null,
    val installedBytes: Long = 0,
    val downloadedBytes: Long = 0,
    val totalBytes: Long = 0,
    val bytesPerSecond: Long = 0,
    val phase: FontPhase = FontPhase.Idle,
    val route: FontRoute? = null,
    val message: FontMessage? = null,
    val updateAvailable: Boolean = false,
)
internal data class InstalledFont(val spec: FontFileSpec, val file: File)

/** Only the optional Chinese family changes; bundled SF/Japanese/Korean fonts are unaffected. */
internal class FontSnapshot(val generation: Long, val files: Map<String, InstalledFont>, val packages: Set<String>, val pingfang: PingFangFont?) {
    companion object { val System = FontSnapshot(0, emptyMap(), emptySet(), null) }
}
internal data class FontState(
    val initializing: Boolean = true,
    val catalog: FontCatalog? = null,
    val preferences: FontPreferences = FontPreferences(),
    val packages: Map<String, FontPackageState> = emptyMap(),
    val activePackages: Set<String> = emptySet(),
    val incompleteBytes: Long = 0,
    val pendingCleanupBytes: Long = 0,
    val checkingUpdates: Boolean = false,
    val message: FontMessage? = null,
)
