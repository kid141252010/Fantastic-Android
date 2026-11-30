package io.github.kid141252010.fantastic.data

import java.io.IOException

internal data class ProviderQrChallenge(
    val provider: MusicProvider,
    val id: String,
    val qrContent: String,
    val imageBytes: ByteArray? = null,
)

internal data class ProviderPhoneChallenge(
    val provider: MusicProvider,
    val id: String,
    val resendAfterSeconds: Int = 60,
)

internal data class ProviderWebPhoneChallenge(
    val provider: MusicProvider,
    val id: String,
    val url: String,
    val navigationHosts: Set<String>,
    val resourceHosts: Set<String>,
    val cookieOrigins: List<String>,
)

internal enum class ProviderLoginFailure { Network, Http, Protocol, Rejected, VerificationRequired, Expired, InvalidInput }

/** Only fixed stage names and numeric provider codes may cross the sign-in UI boundary. */
internal class ProviderLoginException(
    val provider: MusicProvider,
    val step: String,
    val failure: ProviderLoginFailure,
    val httpStatus: Int? = null,
    val businessCode: Int? = null,
    val verification: ProviderWebPhoneChallenge? = null,
) : IOException("${provider.storageKey}: $step: $failure; HTTP=$httpStatus; code=$businessCode")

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

internal interface ProviderSmsAccountClient : ProviderAccountClient {
    suspend fun beginPhoneLogin(phone: String, countryCode: String): ProviderPhoneChallenge
    suspend fun resumePhoneLogin(challengeId: String): ProviderPhoneChallenge
    suspend fun completePhoneLogin(challengeId: String, code: String): ProviderAccountSummary
    suspend fun cancelPhoneLogin(challengeId: String)
}

internal interface ProviderWebPhoneAccountClient : ProviderAccountClient {
    suspend fun beginWebPhoneLogin(): ProviderWebPhoneChallenge
    suspend fun completeWebPhoneLogin(challengeId: String, cookiesByOrigin: Map<String, String>): ProviderAccountSummary
    suspend fun cancelWebPhoneLogin(challengeId: String)
}
