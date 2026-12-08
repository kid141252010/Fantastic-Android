package io.github.kid141252010.fantastic.playback

import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.qualityPresentation
import io.github.kid141252010.fantastic.data.reportedAudioDetails
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AppleQualityFallbackTest {
    private val base = "https://audio.example/master.m3u8".toHttpUrl()
    private val exhausted = "该曲目没有可用的音质，已尝试所选音质及全部较低档位"
    private val expected = listOf("hires", "lossless", "aac", "aac-128", "aac-he", "aac-lc")

    @Test
    fun server502And404AdvanceEachTierOnceToAacLcAndPublishLossyPresentation() = runBlocking {
        val requests = ArrayList<String>()
        val diagnostics = ArrayList<AppleQualityDiagnostic>()
        val http = responseClient(requests) { if (it == "aac-lc") 200 else if (it == "aac-128") 404 else 502 }
        val selected = resolveAppleQuality(fullManifest(), "hires", exhaustedMessage = exhausted, report = diagnostics::add) {
            readCandidate(http, it)
        }
        assertEquals(expected, requests)
        assertEquals("aac-lc", selected.audioQuality)
        assertFalse(selected.isAlac)
        val presentation = checkNotNull(qualityPresentation(Source.Apple, selected.audioQualityLabel(), reportedAudioDetails(selected.codecs)))
        assertEquals("AAC-LC", presentation.title)
        assertEquals("AAC-LC", presentation.badgeLabel)
        assertFalse(presentation.lossless)
        assertEquals(AppleQualityDiagnostic(1, 6, 6, 5, 3, 3), diagnostics.last())
        println("server requests=${requests.joinToString("->")} actual=${selected.audioQuality} lossless=${presentation.lossless} downgrades=${diagnostics.last().downgrades}")
    }

    @Test
    fun aacOnlyDeviceManifestDoesNotRequestMissingLosslessOrIntermediateTiers() = runBlocking {
        val requests = ArrayList<String>()
        val diagnostics = ArrayList<AppleQualityDiagnostic>()
        val variants = AppleNativeDecrypt.parseMaster("""
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=128000,CODECS="mp4a.40.2",QUALITY="aac-lc"
            aac-lc.m3u8
        """.trimIndent(), base)
        val http = responseClient(requests) { 200 }
        val selected = resolveAppleQuality(variants, "lossless", exhaustedMessage = exhausted, report = diagnostics::add) {
            readCandidate(http, it)
        }
        assertEquals(listOf("aac-lc"), requests)
        assertEquals("aac-lc", selected.audioQuality)
        assertEquals(4, diagnostics.count { it.event == 1 })
        assertEquals(AppleQualityDiagnostic(2, 6, 6, 4, 1, 3), diagnostics.last())
        println("device missing-tiers=4 requests=${requests.single()} actual=${selected.audioQuality} lossless=${selected.isAlac}")
    }

    @Test
    fun allServerTiersUnavailableProduceExplicitExhaustionRatherThanFinal502() = runBlocking {
        val requests = ArrayList<String>()
        val http = responseClient(requests) { 502 }
        val error = try {
            resolveAppleQuality(fullManifest(), "hires", exhaustedMessage = exhausted) { readCandidate(http, it) }
            fail("Expected exhausted quality chain")
            error("unreachable")
        } catch (error: AppleQualityExhausted) { error }
        assertEquals(expected, requests)
        assertEquals(6, error.attempts)
        assertEquals(AppleQualityReason.HttpUnavailable, error.reason)
        assertEquals(exhausted, error.message)
        assertFalse(error.message.orEmpty().contains("502"))
        println("all-unavailable requests=${requests.joinToString("->")} attempts=${error.attempts} reason=${error.reason.code} message=${error.message}")
    }

    @Test
    fun emptyManifestExhaustsWithoutAnyNetworkAttempt() = runBlocking {
        var calls = 0
        try {
            resolveAppleQuality(emptyList(), "alac", exhaustedMessage = exhausted) { calls++; it }
            fail("Expected missing-manifest quality failure")
        } catch (error: AppleQualityExhausted) {
            assertEquals(0, error.attempts)
            assertEquals(AppleQualityReason.ManifestMissing, error.reason)
        }
        assertEquals(0, calls)
    }

    @Test
    fun authenticationTimeoutRateLimitAndUnclassifiedFailuresNeverCascade() = runBlocking {
        val errors = listOf(
            AppleMediaHttpFailure(401, "HTTP 401"), AppleMediaHttpFailure(403, "HTTP 403"),
            AppleMediaHttpFailure(429, "HTTP 429"), AppleMediaHttpFailure(503, "HTTP 503"),
            AppleMediaHttpFailure(504, "HTTP 504"), SocketTimeoutException("timeout"),
            IOException("HTTP 502 in arbitrary text is not an availability signal"),
        )
        for (failure in errors) {
            val requests = ArrayList<String>()
            val caught = try {
                resolveAppleQuality(fullManifest(), "hires", exhaustedMessage = exhausted) {
                    requests += it.qualityTier
                    throw failure
                }
                fail("Expected original failure")
                error("unreachable")
            } catch (error: IOException) { error }
            assertSame(failure, caught)
            assertEquals(listOf("hires"), requests)
        }
        println("non-availability failures=${errors.size} attempts-per-failure=1 no-cascade=1")
    }

    @Test
    fun cancellationIsNotConvertedIntoAvailabilityFailure() = runBlocking {
        val cancelled = CancellationException("cancelled")
        var calls = 0
        try {
            resolveAppleQuality(fullManifest(), "hires", exhaustedMessage = exhausted) { calls++; throw cancelled }
            fail("Expected cancellation")
        } catch (error: CancellationException) { assertSame(cancelled, error) }
        assertEquals(1, calls)
    }

    @Test
    fun verifiedUnsupportedAlacCanFallBackButNotRetrySameTier() = runBlocking {
        val requests = ArrayList<String>()
        val selected = resolveAppleQuality(fullManifest(), "hires", exhaustedMessage = exhausted) {
            requests += it.qualityTier
            if (it.isAlac) throw AppleQualityUnavailable(AppleQualityReason.FormatUnavailable, "unsupported ALAC configuration")
            it
        }
        assertEquals(listOf("hires", "lossless", "aac"), requests)
        assertEquals("aac", selected.audioQuality)
        assertFalse(selected.isAlac)
    }

    @Test
    fun losslessAndEfficientPreferencesNeverUpgradeToHigherManifestVariants() = runBlocking {
        val variants = fullManifest()
        val requests = ArrayList<String>()
        val lossless = resolveAppleQuality(variants, "lossless", exhaustedMessage = exhausted) { requests += it.qualityTier; it }
        assertEquals(listOf("lossless"), requests)
        assertEquals(48_000, lossless.sampleRate)
        requests.clear()
        val lowOnly = variants.filter { it.qualityTier == "hires" || it.qualityTier == "aac" || it.qualityTier == "aac-lc" }
        val efficient = resolveAppleQuality(lowOnly, "efficient", exhaustedMessage = exhausted) { requests += it.qualityTier; it }
        assertEquals(listOf("aac-lc"), requests)
        assertEquals("aac-lc", efficient.audioQuality)
    }

    @Test
    fun duplicateResourceUrlsCannotBeRequestedAgainUnderAnotherTier() = runBlocking {
        val variants = fullManifest()
        val high = variants.first()
        val shared = listOf(high, variants[1].copy(url = high.url), variants.last())
        val requests = ArrayList<String>()
        val selected = resolveAppleQuality(shared, "hires", exhaustedMessage = exhausted) {
            requests += checkNotNull(it.url)
            if (it.isAlac) throw AppleMediaHttpFailure(502, "HTTP 502")
            it
        }
        assertEquals(listOf(high.url, variants.last().url), requests)
        assertEquals("aac-lc", selected.audioQuality)
    }

    @Test
    fun nextPlayKeepsPreferredTierAndCannotReuseDowngradedPreparationAsPreferred() = runBlocking {
        val requested = "hires"
        val firstRequests = ArrayList<String>()
        val first = resolveAppleQuality(fullManifest(), requested, exhaustedMessage = exhausted) {
            firstRequests += it.qualityTier
            if (it.isAlac) throw AppleMediaHttpFailure(502, "HTTP 502")
            it
        }
        assertEquals(listOf("hires", "lossless", "aac"), firstRequests)
        assertFalse(first.isPreferredQuality(requested, "off"))
        val nextRequests = ArrayList<String>()
        val next = resolveAppleQuality(fullManifest(), requested, exhaustedMessage = exhausted) { nextRequests += it.qualityTier; it }
        assertEquals(listOf("hires"), nextRequests)
        assertTrue(next.isPreferredQuality(requested, "off"))
        assertEquals("hires", requested)
    }

    @Test
    fun highestManifestVariantOfEachTierWinsAndSpatialPreferenceIsPreserved() = runBlocking {
        val variants = fullManifest()
        val highest = variants.first().copy(url = "https://audio.example/hires192.m3u8", sampleRate = 192_000)
        val selected = resolveAppleQuality(variants + highest, "hires", exhaustedMessage = exhausted) { it }
        assertSame(highest, selected)
        val atmos = AppleVariant("https://audio.example/atmos.m3u8", "audio-atmos", "ec-3", 768_000, "6", 48_000, 0)
        val spatial = resolveAppleQuality(variants + atmos, "lossless", "always", exhausted) { it }
        assertSame(atmos, spatial)
        assertEquals("atmos", spatial.audioQuality)
    }

    private fun fullManifest(): List<AppleVariant> = AppleNativeDecrypt.parseMaster("""
        #EXTM3U
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio-alac-hires",SAMPLE-RATE=96000,BIT-DEPTH=24,CHANNELS="2"
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio-alac-lossless",SAMPLE-RATE=48000,BIT-DEPTH=24,CHANNELS="2"
        #EXT-X-STREAM-INF:BANDWIDTH=2000000,AUDIO="audio-alac-hires",CODECS="alac"
        hires.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=1000000,AUDIO="audio-alac-lossless",CODECS="alac"
        lossless.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=256000,AUDIO="audio-stereo-256",CODECS="mp4a.40.2"
        aac.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=128000,AUDIO="audio-stereo-128",CODECS="mp4a.40.2"
        aac-128.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=64000,AUDIO="audio-he-stereo",CODECS="mp4a.40.5"
        aac-he.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=96000,QUALITY="aac-lc",CODECS="mp4a.40.2"
        aac-lc.m3u8
    """.trimIndent(), base)

    private fun responseClient(requests: MutableList<String>, status: (String) -> Int): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val tier = chain.request().url.pathSegments.last().removeSuffix(".m3u8")
            requests += tier
            val code = status(tier)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
                .body((if (code == 200) "#EXTM3U\n" else "unavailable").toResponseBody("application/vnd.apple.mpegurl".toMediaType())).build()
        }.build()

    private fun readCandidate(http: OkHttpClient, variant: AppleVariant): AppleVariant {
        http.newCall(Request.Builder().url(checkNotNull(variant.url)).build()).execute().use {
            appleMediaText(it.code, it.body?.string().orEmpty()) { code -> "HTTP $code" }
        }
        return variant
    }
}
