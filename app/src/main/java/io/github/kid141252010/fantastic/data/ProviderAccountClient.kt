package io.github.kid141252010.fantastic.data

internal data class ProviderQrChallenge(
    val provider: MusicProvider,
    val id: String,
    val qrContent: String,
    val imageBytes: ByteArray? = null,
)

internal sealed interface ProviderLoginPoll {
    data object Waiting : ProviderLoginPoll
    data object Scanned : ProviderLoginPoll
    data object Expired : ProviderLoginPoll
    data class Complete(val account: ProviderAccountSummary) : ProviderLoginPoll
}

internal data class PersonalizedPlaylist(
    val provider: MusicProvider,
    val id: String,
    val title: String,
    val artworkUrl: String? = null,
    val trackCount: Long = 0,
    val creator: String = "",
)

internal data class ProviderRecommendations(
    val songs: List<Track> = emptyList(),
    val playlists: List<PersonalizedPlaylist> = emptyList(),
)

internal data class ProviderAudioAddress(val url: String, val quality: String)

internal interface ProviderAccountClient {
    val provider: MusicProvider
    suspend fun beginLogin(): ProviderQrChallenge
    suspend fun pollLogin(challengeId: String): ProviderLoginPoll
    suspend fun cancelLogin(challengeId: String)
    suspend fun refreshMembership(accountId: String): ProviderAccountSummary
    suspend fun recommendations(): ProviderRecommendations
    suspend fun playlistTracks(id: String, accountId: String): List<Track>
    suspend fun resolveAudio(track: Track, quality: String, accountId: String): ProviderAudioAddress
}
