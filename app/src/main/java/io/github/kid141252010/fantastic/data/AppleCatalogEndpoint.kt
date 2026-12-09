package io.github.kid141252010.fantastic.data

import java.net.URI

private val WEB_CURATOR_ROUTE = Regex("/v1/catalog/[a-z]{2}(?:/(?:apple-curators|curators)(?:/.*)?)?")
private val LYRICS_ROUTE = Regex("/v1/catalog/[a-z]{2}/songs/[0-9]+/syllable-lyrics")

internal fun appleCatalogLyricsEndpoint(path: String): Boolean = LYRICS_ROUTE.matches(path)

/** Web-only editorial routes use AMP permissions; public catalog and account routes stay unchanged. */
internal fun appleCatalogWebEndpoint(path: String): Boolean =
    path.startsWith("/v1/editorial/") || path.startsWith("/v1/recommendations/") ||
        WEB_CURATOR_ROUTE.matches(path)

internal fun appleCatalogHost(path: String): String = when {
    path.startsWith("/v1/recommendations/") -> "amp-api-edge.music.apple.com"
    appleCatalogLyricsEndpoint(path) -> "amp-api.music.apple.com"
    appleCatalogWebEndpoint(path) -> "amp-api.music.apple.com"
    else -> "api.music.apple.com"
}

internal data class AppleEditorialLink(val kind: String, val id: String, val country: String)

/** Only Apple's two legacy editorial destinations are translated; arbitrary WebObjects URLs are not routes. */
internal fun appleLegacyEditorialLink(uri: URI, fallbackCountry: String?): AppleEditorialLink? {
    if (uri.scheme != "https" || uri.host != "itunes.apple.com" || uri.userInfo != null || uri.port !in listOf(-1, 443)) return null
    val query = uri.rawQuery.orEmpty().split('&').associate { parameter ->
        parameter.substringBefore('=') to parameter.substringAfter('=', "")
    }
    val country = query["cc"].normalizedAppleCountry() ?: fallbackCountry.normalizedAppleCountry() ?: return null
    return when (uri.path) {
        "/WebObjects/MZStore.woa/wa/viewTop" -> AppleEditorialLink("charts", "", country)
        "/WebObjects/MZStore.woa/wa/viewGrouping" -> query["id"]?.takeIf { id -> id.isNotEmpty() && id.all { it in '0'..'9' } }
            ?.let { AppleEditorialLink("grouping", it, country) }
        else -> null
    }
}
