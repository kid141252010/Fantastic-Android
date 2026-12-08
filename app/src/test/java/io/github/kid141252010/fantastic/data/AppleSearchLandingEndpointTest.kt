package io.github.kid141252010.fantastic.data

import java.net.URI
import okhttp3.HttpUrl
import org.junit.Assert.*
import org.junit.Test

/** Runs the production URL and header builders without a device/account or any network traffic. */
class AppleSearchLandingEndpointTest {
    private fun url(path: String, params: Map<String, String> = emptyMap()): HttpUrl =
        AppleCatalogRequests.requestUrl(path, params)

    private fun defaults(name: String): Map<String, String> = when (name) {
        "CATEGORY_PARAMS" -> AppleCatalogRequests.CATEGORY_PARAMS
        "GROUPING_PARAMS" -> AppleCatalogRequests.GROUPING_PARAMS
        "ROOM_PARAMS" -> AppleCatalogRequests.ROOM_PARAMS
        "MULTIROOM_PARAMS" -> AppleCatalogRequests.MULTIROOM_PARAMS
        "CURATOR_PARAMS" -> AppleCatalogRequests.CURATOR_PARAMS
        "CHART_PARAMS" -> AppleCatalogRequests.CHART_PARAMS
        else -> error("Unknown endpoint defaults: $name")
    }

    @Test fun landingUsesWebPermissionsAndKeepsAllCategoryTypes() {
        val result = url("/v1/recommendations/cn", defaults("CATEGORY_PARAMS"))
        assertEquals("amp-api-edge.music.apple.com", result.host)
        assertEquals(listOf("web"), result.queryParameterValues("platform"))
        assertEquals("search-landing", result.queryParameter("name"))
        assertEquals("activities,apple-curators,editorial-items", result.queryParameter("types"))
        assertNull(result.queryParameter("limit"))
    }

    @Test fun editorialAndCuratorMatrixUsesEndpointSpecificParameters() {
        val matrix = listOf(
            "/v1/editorial/cn/groupings" to (defaults("GROUPING_PARAMS") + ("name" to "music")),
            "/v1/editorial/cn/groupings/123" to defaults("GROUPING_PARAMS"),
            "/v1/editorial/cn/rooms/123" to defaults("ROOM_PARAMS"),
            "/v1/editorial/cn/multirooms/123" to defaults("MULTIROOM_PARAMS"),
            "/v1/catalog/cn" to (defaults("CURATOR_PARAMS") + mapOf("ids[curators]" to "123", "ids[apple-curators]" to "123")),
            "/v1/catalog/cn/apple-curators/123" to defaults("CURATOR_PARAMS"),
        )
        for ((path, params) in matrix) {
            val result = url(path, params)
            assertEquals(path, "amp-api.music.apple.com", result.host)
            assertEquals(path, listOf("web"), result.queryParameterValues("platform"))
            for ((key, value) in params) assertEquals("$path $key", value, result.queryParameter(key))
            assertNull(result.queryParameter("limit"))
        }
    }

    @Test fun webNextRetainsCanonicalHostAndOnePlatformWithoutCredentials() {
        val result = url("https://amp-api.music.apple.com/v1/editorial/cn/rooms/123/contents?platform=iphone&platform=web&limit=100&offset=25&Authorization=secret")
        assertEquals("amp-api.music.apple.com", result.host)
        assertEquals(listOf("web"), result.queryParameterValues("platform"))
        assertEquals("25", result.queryParameter("limit"))
        assertEquals("25", result.queryParameter("offset"))
        assertNull(result.queryParameter("Authorization"))
        val request = appleCatalogRequest(result, "catalog-token", "account-token").build()
        assertEquals("Bearer catalog-token", request.header("Authorization"))
        assertNull(request.header("Music-User-Token"))
        assertNull(request.header("X-Apple-Music-User-Token"))
        assertEquals("https://music.apple.com", request.header("Origin"))
        assertTrue(request.header("User-Agent")!!.startsWith("Mozilla/"))
    }

    @Test fun publicSearchChartsAndHomeDoNotInheritWebPlatform() {
        val paths = listOf("/v1/catalog/cn/search", "/v1/catalog/cn/search/suggestions", "/v1/catalog/cn/charts", "/v1/catalog/cn/genres", "/v1/me/recommendations")
        for (path in paths) {
            val result = url("$path?platform=web")
            assertEquals(path, "api.music.apple.com", result.host)
            assertNull(path, result.queryParameter("platform"))
        }
        val charts = url("/v1/catalog/cn/charts", defaults("CHART_PARAMS") + mapOf("genre" to "34", "limit" to "25"))
        assertEquals("25", charts.queryParameter("limit"))
        assertEquals("albums,songs,music-videos,playlists", charts.queryParameter("types"))
        assertEquals("cityCharts,dailyGlobalTopCharts", charts.queryParameter("with"))
    }

    @Test fun legacyEditorialTilesUseTheirRealRoutesAndCountry() {
        assertEquals(AppleEditorialLink("charts", "", "cn"), appleLegacyEditorialLink(URI("https://itunes.apple.com/WebObjects/MZStore.woa/wa/viewTop?genreId=34"), "cn"))
        assertEquals(AppleEditorialLink("grouping", "123", "us"), appleLegacyEditorialLink(URI("https://itunes.apple.com/WebObjects/MZStore.woa/wa/viewGrouping?cc=us&id=123"), "cn"))
        for (link in listOf("https://example.com/WebObjects/MZStore.woa/wa/viewTop", "http://itunes.apple.com/WebObjects/MZStore.woa/wa/viewTop", "https://itunes.apple.com:444/WebObjects/MZStore.woa/wa/viewTop", "https://itunes.apple.com/other/viewTop", "https://itunes.apple.com/WebObjects/MZStore.woa/wa/viewGrouping?id=../123")) {
            assertNull(link, appleLegacyEditorialLink(URI(link), "cn"))
        }
    }

    @Test fun rejectsWrongHostsAndCannotSendPlatformToUnrelatedEndpoints() {
        for (path in listOf("https://example.com/v1/recommendations/cn", "https://amp-api.music.apple.com/v1/catalog/cn/search", "/v1/editorial/cn/rooms/../123")) {
            assertThrows(IllegalArgumentException::class.java) { url(path) }
        }
        assertNull(appleTransportToken(" "))
    }
}
