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

internal enum class ProviderWebLoginMode { Qr, Phone }

internal data class ProviderWebLoginChallenge(
    val provider: MusicProvider,
    val id: String,
    val url: String,
    val navigationHosts: Set<String>,
    val resourceHosts: Set<String>,
    val cookieOrigins: List<String>,
    val desktopMode: Boolean = false,
)

internal enum class ProviderLoginFailure { Network, Http, Protocol, Rejected, VerificationRequired, Expired, InvalidInput }

internal enum class ProviderLoginNetworkIssue { Dns, Timeout, Tls, Connect, Socket, HttpProtocol, ResponseRead, Other }

/** Only fixed stages, numeric codes and a parsed verification hostname may cross the sign-in UI boundary. */
internal class ProviderLoginException(
    val provider: MusicProvider,
    val step: String,
    val failure: ProviderLoginFailure,
    val httpStatus: Int? = null,
    val businessCode: Int? = null,
    val verification: ProviderWebLoginChallenge? = null,
    val verificationHost: String? = null,
    val networkIssue: ProviderLoginNetworkIssue? = null,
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

internal data class ProviderAudioAddress(val url: String, val quality: String, val sizeBytes: Long? = null)

internal enum class ProviderAudioStage { Account, Membership, KeyExchange, Resolve, Validate }
internal enum class ProviderAudioFailure { Network, Http, Protocol, AccountChanged, Membership, Preview, Purchase, Unavailable, Quality, Format, Origin }

/** Only controlled stages/reasons and numeric statuses may cross the playback UI boundary. */
internal class ProviderAudioException(
    val provider: MusicProvider,
    val stage: ProviderAudioStage,
    val failure: ProviderAudioFailure,
    val httpStatus: Int? = null,
    val businessCode: Int? = null,
) : IOException("${provider.storageKey}: $stage: $failure; HTTP=$httpStatus; code=$businessCode")

internal fun ProviderLoginException.asAudioFailure(stage: ProviderAudioStage) = ProviderAudioException(
    provider, stage, when (failure) {
        ProviderLoginFailure.Network -> ProviderAudioFailure.Network
        ProviderLoginFailure.Http -> ProviderAudioFailure.Http
        ProviderLoginFailure.Protocol, ProviderLoginFailure.InvalidInput -> ProviderAudioFailure.Protocol
        else -> ProviderAudioFailure.Unavailable
    }, httpStatus, businessCode,
)

internal interface ProviderAccountClient {
    val provider: MusicProvider
    suspend fun refreshMembership(accountId: String): ProviderAccountSummary
    suspend fun recommendations(): ProviderRecommendations
    suspend fun playlistTracks(id: String, accountId: String): List<Track>
    suspend fun resolveAudio(track: Track, quality: String, accountId: String): ProviderAudioAddress
}

internal interface ProviderQrAccountClient : ProviderAccountClient {
    suspend fun beginLogin(): ProviderQrChallenge
    suspend fun pollLogin(challengeId: String): ProviderLoginPoll
    suspend fun cancelLogin(challengeId: String)
}


internal interface ProviderSmsAccountClient : ProviderQrAccountClient {
    suspend fun beginPhoneLogin(phone: String, countryCode: String): ProviderPhoneChallenge
    suspend fun resumePhoneLogin(challengeId: String): ProviderPhoneChallenge
    suspend fun completePhoneLogin(challengeId: String, code: String): ProviderAccountSummary
    suspend fun cancelPhoneLogin(challengeId: String)
}

internal interface ProviderWebAccountClient : ProviderAccountClient {
    suspend fun beginWebLogin(mode: ProviderWebLoginMode): ProviderWebLoginChallenge
    suspend fun completeWebLogin(challengeId: String, cookiesByOrigin: Map<String, String>): ProviderAccountSummary
    suspend fun cancelWebLogin(challengeId: String)
}
