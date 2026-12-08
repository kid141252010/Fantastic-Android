package io.github.kid141252010.fantastic.data

import android.util.Log
import io.github.kid141252010.fantastic.BuildConfig
import java.io.IOException

/** Fixed, account-free values reported for every home Apple recommendation attempt. */
internal data class AppleHomeDiagnosticSnapshot(
    val signedOut: Int = 0,
    val noStorefront: Int = 0,
    val noToken: Int = 0,
    val httpStatus: Int = 0,
    val successCount: Int = 0,
) {
    /** Stable log/export form: labels and numbers only, never account IDs, tokens or response bodies. */
    fun summary(): String =
        "signedOut=$signedOut noStorefront=$noStorefront noToken=$noToken http=$httpStatus success=$successCount"
}

internal object AppleHomeDiagnostics {
    private const val TAG = "FantasticAppleHome"

    @Volatile
    var last: AppleHomeDiagnosticSnapshot = AppleHomeDiagnosticSnapshot()
        private set

    fun record(snapshot: AppleHomeDiagnosticSnapshot) {
        last = snapshot
        if (BuildConfig.DEBUG) Log.i(TAG, snapshot.summary())
    }
}

internal enum class AppleHomeRecommendationFailure {
    SignedOut,
    MissingStorefront,
    MissingToken,
    Http,
    Network,
    Protocol,
}

/** A failure that can cross the data/UI boundary; the message never contains credentials or a body. */
internal class AppleHomeRecommendationException(
    val failure: AppleHomeRecommendationFailure,
    val httpStatus: Int? = null,
    cause: Throwable? = null,
) : IOException("apple_home_recommendation failure=${failure.name} http=${httpStatus ?: 0}", cause)

/**
 * Flattens personal-recommendation groups into catalogue cards.
 *
 * The account-scoped response is the region authority: resources carry `/v1/catalog/{cc}/…`
 * evidence. [storefrontHint] is only a fallback when every returned resource omits that evidence;
 * it is never hardcoded. Only albums and playlists with a verified catalogue ID are kept, and
 * resources whose evidence contradicts the resolved account region are dropped.
 */
internal fun AppleCatalogResponse.toAppleHomeRecommendations(storefrontHint: String?): List<CatalogHit> {
    val candidates = ArrayList<AppleCatalogResource>()
    for (group in data) {
        for (resource in group.relationships["contents"]?.data.orEmpty()) {
            val kind = when (resource.type) {
                "albums" -> "album"
                "playlists" -> "playlist"
                else -> continue
            }
            if (!validCatalogId(Source.Apple, kind, resource.id)) continue
            candidates += resource
        }
    }
    if (candidates.isEmpty()) return emptyList()
    val accountRegion = candidates.firstNotNullOfOrNull { resource ->
        appleResourceCountry(resource.type, resource.id, resource.href, resource.url, null)
    } ?: storefrontHint.normalizedAppleCountry()
        ?: throw AppleHomeRecommendationException(AppleHomeRecommendationFailure.MissingStorefront)
    val seen = HashSet<String>()
    val hits = ArrayList<CatalogHit>()
    for (resource in candidates) {
        val kind = if (resource.type == "albums") "album" else "playlist"
        if (!seen.add("$kind:${resource.id}")) continue
        val evidence = appleResourceCountry(resource.type, resource.id, resource.href, resource.url, null)
        if (evidence != null && evidence != accountRegion) continue
        val hit = SearchCatalog.appleHit(resource, accountRegion)
        if (hit.title.isBlank()) continue
        hits += hit.copy(country = accountRegion, detailOnly = true)
        if (hits.size == HOME_RECOMMENDATION_LIMIT) return hits
    }
    return hits
}

private const val HOME_RECOMMENDATION_LIMIT = 20
