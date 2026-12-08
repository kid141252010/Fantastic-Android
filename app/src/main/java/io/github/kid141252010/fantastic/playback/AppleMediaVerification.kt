package io.github.kid141252010.fantastic.playback

import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.UnknownHostException

/** Stable values for the user's next diagnostic capture; these are not HTTP status codes. */
internal enum class AppleMediaStage(val code: Int) { Unknown(0), Master(1), Candidate(2), Init(3), Segment(4) }

internal enum class AppleMediaVerifyPoint(val code: Int, val stage: AppleMediaStage) {
    MasterHeader(1, AppleMediaStage.Master),
    CandidateUri(2, AppleMediaStage.Master),
    WidevineKey(3, AppleMediaStage.Candidate),
    WidevinePssh(4, AppleMediaStage.Candidate),
    MediaHeader(5, AppleMediaStage.Candidate),
    KeyKind(6, AppleMediaStage.Candidate),
    MapUri(7, AppleMediaStage.Candidate),
    MapRange(8, AppleMediaStage.Candidate),
    MapResource(9, AppleMediaStage.Candidate),
    InitMissing(10, AppleMediaStage.Candidate),
    ResourceMissing(11, AppleMediaStage.Candidate),
    SegmentsMissing(12, AppleMediaStage.Candidate),
    RangeLength(13, AppleMediaStage.Candidate),
    RangeOffset(14, AppleMediaStage.Candidate),
    PlaylistSource(15, AppleMediaStage.Candidate),
    PlaylistBase(16, AppleMediaStage.Candidate),
    PlaylistSegmentUri(17, AppleMediaStage.Candidate),
    PlaylistSegmentCount(18, AppleMediaStage.Candidate),
    InitResponse(20, AppleMediaStage.Init),
    InitBody(21, AppleMediaStage.Init),
    InitLength(22, AppleMediaStage.Init),
    InitContentRange(23, AppleMediaStage.Init),
    SegmentResponse(30, AppleMediaStage.Segment),
    SegmentBody(31, AppleMediaStage.Segment),
    SegmentLength(32, AppleMediaStage.Segment),
    SegmentContentRange(33, AppleMediaStage.Segment),
    RangeIdentity(34, AppleMediaStage.Segment),
    CacheIdentity(35, AppleMediaStage.Segment),
    ReplayLayout(36, AppleMediaStage.Segment),
    WindowEntry(37, AppleMediaStage.Segment),
    FragmentHeader(40, AppleMediaStage.Segment),
    FragmentOffset(41, AppleMediaStage.Segment),
    FragmentSample(42, AppleMediaStage.Segment),
    FragmentTiming(43, AppleMediaStage.Segment),
}

internal class AppleLocalVerificationFailure(val point: AppleMediaVerifyPoint) :
    IOException("Apple local media verification failed (point=${point.code})")

internal data class AppleMediaDiagnostic(
    val kind: Int,
    val stage: Int,
    val point: Int = 0,
    val http: Int = 0,
    val host: String = "",
)

internal fun IOException.appleMediaDiagnostic(): AppleMediaDiagnostic? = when (this) {
    is AppleLocalVerificationFailure -> AppleMediaDiagnostic(2, point.stage.code, point.code)
    is AppleMediaHttpFailure -> AppleMediaDiagnostic(1, stage.code, http = status, host = host)
    else -> null
}

/** Media3 can wrap the transport error; never classify its free-form message as a status code. */
internal fun Throwable.appleQualityFailure(): IOException? {
    val seen = HashSet<Throwable>()
    var error: Throwable? = this
    while (error != null && seen.add(error)) {
        if (error is InterruptedIOException || error is UnknownHostException || error is ConnectException) return null
        if (error is AppleMediaHttpFailure || error is AppleLocalVerificationFailure || error is AppleQualityUnavailable) {
            return (error as IOException).takeIf { it.appleQualityCanFallBack() }
        }
        error = error.cause
    }
    return null
}
