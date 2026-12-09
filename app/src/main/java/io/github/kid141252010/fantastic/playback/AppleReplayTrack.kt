package io.github.kid141252010.fantastic.playback

internal fun AppleResolvedTrack.replayKey(): AppleReplayKey = variant.let {
    AppleReplayKey(media.adamId, it.groupId, it.codecs, it.sampleRate, it.bitDepth, it.channels, it.bandwidth)
}

/** No CDN URLs, key URIs, account replies or DRM data survive in the shared cache. */
internal fun AppleResolvedTrack.replayPreparation(selection: AppleReplaySelection): AppleReplayPreparation<AppleResolvedTrack>? {
    if (variant.widevine || media.segments.any { it.keyKind == KeyKind.WIDEVINE }) return null
    val metadata = copy(
        variant = variant.copy(url = null),
        media = media.copy(
            playlistUrl = null,
            resourceUrl = null,
            sourceText = null,
            segments = media.segments.map { it.copy(keyUri = null, keyKind = null) },
        ),
        widevineUri = null,
        widevinePssh = null,
        encryption = emptyMap(),
    )
    return AppleReplayPreparation(selection, replayKey(), metadata,
        initBytes.size.toLong() + (alacCookie?.size ?: 0))
}

/** A newly authorized origin may supply missing intervals only for this exact clear layout. */
internal fun AppleResolvedTrack.matchesReplayLayout(other: AppleResolvedTrack): Boolean =
    replayKey() == other.replayKey() && initBytes.contentEquals(other.initBytes) &&
        alacCookie.contentEquals(other.alacCookie) && alacConfig == other.alacConfig && alacTiming == other.alacTiming &&
        media.init == other.media.init && media.totalBytes == other.media.totalBytes &&
        media.durationMs == other.media.durationMs && media.segments.size == other.media.segments.size &&
        media.segments.indices.all { index ->
            val expected = media.segments[index]
            val actual = other.media.segments[index]
            expected.range == actual.range && expected.startMs == actual.startMs && expected.durationMs == actual.durationMs
        }
