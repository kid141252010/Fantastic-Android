package io.github.kid141252010.fantastic.playback

import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private val APPLE_QUALITY_CHAIN = listOf("hires", "lossless", "aac", "aac-128", "aac-he", "aac-lc")

/** Network preference aliases share one strictly descending chain; exact replay groups stay exact. */
internal fun appleQualityChain(requested: String, spatial: String = "off"): List<String> {
    val first = when (requested) {
        "alac" -> "hires"
        "high" -> "aac"
        "standard" -> "aac-128"
        "efficient" -> "aac-he"
        else -> requested
    }
    val index = APPLE_QUALITY_CHAIN.indexOf(first)
    val chain = if (index >= 0) APPLE_QUALITY_CHAIN.subList(index, APPLE_QUALITY_CHAIN.size) else listOf(first)
    return if (index >= 0 && first != "aac-he" && first != "aac-lc" && spatial == "always") listOf("atmos") + chain else chain
}

/** Stable numeric diagnostics, independent of settings order and translated labels. */
internal fun appleQualityCode(quality: String): Int = when (quality) {
    "hires", "alac" -> 1
    "lossless" -> 2
    "high", "aac" -> 3
    "standard", "aac-128" -> 4
    "efficient", "aac-he" -> 5
    "aac-lc" -> 6
    "atmos" -> 7
    "aac-binaural" -> 8
    "aac-binaural-128" -> 9
    "he-binaural" -> 10
    "aac-downmix" -> 11
    "aac-downmix-128" -> 12
    "he-downmix" -> 13
    else -> 0
}

internal val AppleVariant.isAlac: Boolean
    get() = groupId.contains("alac", true) || codecs.contains("alac", true)

/** Actual codec/mix identity, never the user's requested preference or an invented bitrate. */
internal val AppleVariant.audioQuality: String
    get() {
        val group = groupId.lowercase(Locale.ROOT)
        val codec = codecs.lowercase(Locale.ROOT)
        val declared = quality?.lowercase(Locale.ROOT)
        val he = "he-" in group || codec == "mp4a.40.5" || codec == "mp4a.40.05" || codec == "mp4a.40.29" || declared == "aac-he"
        val capped = "stereo-128" in group || "binaural-128" in group || "downmix-128" in group
        return when {
            isAlac -> "alac"
            "binaural" in group -> if (he) "he-binaural" else if (capped) "aac-binaural-128" else "aac-binaural"
            "downmix" in group -> if (he) "he-downmix" else if (capped) "aac-downmix-128" else "aac-downmix"
            "atmos" in group || "ec-3" in codec || "ec3" in codec -> "atmos"
            he -> "aac-he"
            capped || declared == "aac-128" || declared == "standard" -> "aac-128"
            "stereo" in group || declared == "aac" || declared == "high" -> "aac"
            declared == "aac-lc" || "mp4a.40.2" in codec || "mp4a.40.02" in codec -> "aac-lc"
            else -> "unknown"
        }
    }

internal val AppleVariant.qualityTier: String
    get() = if (isAlac) { if (sampleRate > 48_000) "hires" else "lossless" } else audioQuality

internal fun AppleVariant.matchesQuality(quality: String): Boolean =
    qualityTier == quality || quality !in APPLE_QUALITY_CHAIN && (groupId == quality || this.quality == quality)

internal fun AppleVariant.audioQualityLabel(sampleRate: Int = this.sampleRate): String {
    val actual = audioQuality
    return when {
        isAlac -> if (sampleRate > 48_000) "Hi-Res 无损" else "无损"
        actual == "atmos" -> "杜比全景声"
        groupId.contains("atmos", true) && groupId.contains("binaural", true) -> "空间音频"
        codecs.equals("mp4a.40.29", true) -> "HE-AAC v2"
        actual == "aac-he" || actual == "he-binaural" || actual == "he-downmix" -> "HE-AAC"
        codecs.equals("mp4a.40.2", true) || codecs.equals("mp4a.40.02", true) || actual == "aac-lc" -> "AAC-LC"
        else -> "AAC"
    }
}

internal fun AppleVariant.isPreferredQuality(requested: String, spatial: String): Boolean =
    matchesQuality(appleQualityChain(requested, spatial).first())

internal enum class AppleQualityReason(val code: Int) {
    None(0), ManifestMissing(1), HttpMissing(2), HttpUnavailable(3), FormatUnavailable(4),
    Authentication(5), Network(6), Other(7),
}

internal class AppleMediaHttpFailure(val status: Int, message: String) : IOException(message)
internal class AppleQualityUnavailable(val reason: AppleQualityReason, message: String) : IOException(message)
internal class AppleQualityExhausted(val requested: String, val attempts: Int, val reason: AppleQualityReason, message: String) : IOException(message)

/** Only real HTTP status codes are eligible; never infer availability from localized exception text. */
internal fun appleMediaText(status: Int, body: String, failureMessage: (Int) -> String): String {
    if (status !in 200..299) throw AppleMediaHttpFailure(status, failureMessage(status))
    return body
}

internal fun IOException.appleQualityReason(): AppleQualityReason = when (this) {
    is AppleQualityUnavailable -> reason
    is AppleMediaHttpFailure -> when (status) {
        404, 410 -> AppleQualityReason.HttpMissing
        502 -> AppleQualityReason.HttpUnavailable
        401, 403 -> AppleQualityReason.Authentication
        408, 429, 503, 504 -> AppleQualityReason.Network
        else -> AppleQualityReason.Other
    }
    is InterruptedIOException, is UnknownHostException, is ConnectException -> AppleQualityReason.Network
    else -> AppleQualityReason.Other
}

internal fun IOException.appleQualityCanFallBack(): Boolean = when (this) {
    is AppleQualityUnavailable -> reason == AppleQualityReason.FormatUnavailable
    is AppleMediaHttpFailure -> status == 404 || status == 410 || status == 502
    else -> false
}

internal data class AppleQualityDiagnostic(
    val requested: Int,
    val attempted: Int,
    val actual: Int,
    val downgrades: Int,
    val reason: Int,
    val event: Int,
)

/**
 * One candidate per tier, one pass, no URL retries across tiers. Missing manifest tiers do no I/O.
 * Transport retries belong to the caller; only a quality-scoped unavailable signal advances this loop.
 */
internal suspend fun <T> resolveAppleQuality(
    variants: List<AppleVariant>,
    requested: String,
    spatial: String = "off",
    exhaustedMessage: String,
    report: (AppleQualityDiagnostic) -> Unit = {},
    prepare: suspend (AppleVariant) -> T,
): T {
    val chain = appleQualityChain(requested, spatial)
    val visited = HashSet<String>()
    var reason = AppleQualityReason.None
    var attempts = 0
    val comparator = compareBy<AppleVariant> { if (it.isAlac) it.sampleRate.toLong() * 100 + it.bitDepth else it.bandwidth }
    for ((index, tier) in chain.withIndex()) {
        currentCoroutineContext().ensureActive()
        val candidate = variants.asSequence().filter { it.matchesQuality(tier) && it.url != null && it.url !in visited }
            .maxWithOrNull(comparator)
        if (candidate == null) {
            reason = AppleQualityReason.ManifestMissing
            report(AppleQualityDiagnostic(appleQualityCode(requested), appleQualityCode(tier), 0, index, reason.code, 1))
            continue
        }
        visited.add(checkNotNull(candidate.url))
        attempts++
        report(AppleQualityDiagnostic(appleQualityCode(requested), appleQualityCode(tier), 0, index, reason.code, 2))
        try {
            val result = prepare(candidate)
            currentCoroutineContext().ensureActive()
            report(AppleQualityDiagnostic(appleQualityCode(requested), appleQualityCode(tier), appleQualityCode(candidate.qualityTier), index, reason.code, 3))
            return result
        } catch (error: IOException) {
            reason = error.appleQualityReason()
            val fallback = error.appleQualityCanFallBack()
            report(AppleQualityDiagnostic(appleQualityCode(requested), appleQualityCode(tier), 0, index, reason.code, if (fallback) 4 else 5))
            if (!fallback) throw error
        }
    }
    report(AppleQualityDiagnostic(appleQualityCode(requested), 0, 0, (chain.size - 1).coerceAtLeast(0), reason.code, 6))
    throw AppleQualityExhausted(requested, attempts, reason, exhaustedMessage)
}
