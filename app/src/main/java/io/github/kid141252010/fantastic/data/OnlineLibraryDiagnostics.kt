package io.github.kid141252010.fantastic.data

import java.io.IOException

/** Only fixed identifiers and numeric protocol status values may leave a library read. */
internal enum class OnlineLibraryStage(val code: String) {
    Account("account"),
    CreatedPlaylists("qq_created_playlists"),
    FavoriteIdentity("qq_favorite_identity"),
    CollectedPlaylists("qq_collected_playlists"),
    Artists("qq_artists"),
    Albums("qq_albums"),
    PlaylistSongs("qq_playlist_songs"),
    AlbumSongs("qq_album_songs"),
    Read("read"),
    Commit("commit"),
    Storage("storage"),
}

internal enum class OnlineLibraryFailureReason(val code: String) {
    AccountChanged("account_changed"),
    Authentication("authentication"),
    Transport("transport"),
    Http("http"),
    Business("business"),
    Malformed("malformed"),
    Incomplete("incomplete"),
    Storage("storage"),
    Unexpected("unexpected"),
}

/** Never retain an upstream exception: its message/cause may contain account data or a URL. */
internal class OnlineLibraryException(
    val stage: OnlineLibraryStage,
    val reason: OnlineLibraryFailureReason,
    val numericCode: Long? = null,
) : IOException("${stage.code}:${reason.code}${numericCode?.let { ":$it" }.orEmpty()}") {
    val diagnostic: String get() = message!!
}

internal fun onlineLibraryDiagnostic(error: Exception, stage: OnlineLibraryStage = OnlineLibraryStage.Read): String =
    (error as? OnlineLibraryException)?.diagnostic
        ?: OnlineLibraryException(stage, OnlineLibraryFailureReason.Unexpected).diagnostic

/** Ignore legacy exception class names; never render unvalidated persisted error text. */
internal fun savedOnlineLibraryDiagnostic(value: String?): String? {
    if (value == null || value.length > 64) return null
    val fields = value.split(':')
    if (fields.size !in 2..3 || OnlineLibraryStage.entries.none { it.code == fields[0] } ||
        OnlineLibraryFailureReason.entries.none { it.code == fields[1] }) return null
    if (fields.size == 3 && (fields[1] !in listOf("http", "business") || fields[2].toLongOrNull() == null)) return null
    return value
}
