package io.github.kid141252010.fantastic.data

import io.github.kid141252010.fantastic.FantasticApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** Read-only, process-wide union. Online resources never become persistent local library entries. */
internal class LibraryDisplay(app: FantasticApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val snapshot = combine(app.library.snapshot, app.onlineLibraryStore.snapshot,
        app.appleRuntime.state, app.providerAccounts.summaries) { local, online, _, _ ->
        val entries = LinkedHashMap<LibraryKey, LibraryEntry>()
        local.items.forEach { entries[it.key] = it }
        for (source in Source.entries) {
            val account = app.onlineLibraryAdapter(source).currentAccount() ?: continue
            val stored = online.accounts.firstOrNull { it.account == account } ?: continue
            for (resource in stored.project().resources) {
                val track = resource.toTrack(account)
                val kind = when (resource.kind) {
                    OnlineResourceKind.Song -> "song"
                    OnlineResourceKind.Album -> "album"
                    OnlineResourceKind.Artist -> "artist"
                    OnlineResourceKind.Playlist -> continue
                }
                val id = if (source == Source.Apple) resource.catalogId else resource.catalogId ?: resource.remoteId
                if (id == null || !validCatalogId(source, kind, id) || kind == "song" && track == null) continue
                val key = LibraryKey(source, kind, id)
                // Original local timestamps, favorites and playlist references always win.
                if (key !in entries) entries[key] = LibraryEntry(
                    CatalogHit(source, kind, id, resource.title, resource.artist, resource.artwork, track = track,
                        country = resource.country.normalizedAppleCountry() ?: account.storefront.normalizedAppleCountry()),
                    resource.observedAtMs,
                    favoriteAt = if (resource.favorite) resource.observedAtMs else 0,
                )
            }
        }
        local.copy(items = entries.values.toList())
    }.stateIn(scope, SharingStarted.Eagerly, app.library.snapshot.value)
}
