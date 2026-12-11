package io.github.kid141252010.fantastic.data

/** Fresh provider state, not permissions inferred from a cached playlist or its title. */
internal data class OnlineLibraryManagementState(
    val resource: OnlineLibraryResource,
    val canDelete: Boolean = false,
    val canRename: Boolean = false,
    val canSetPrivacy: Boolean = false,
    val isPrivate: Boolean? = null,
    val canRemoveTracks: Boolean = false,
    val canSetFavorite: Boolean = false,
    val canAddToLibrary: Boolean = false,
    val canMakePrivate: Boolean = canSetPrivacy && isPrivate == false,
    val canMakePublic: Boolean = canSetPrivacy && isPrivate == true,
)

internal enum class OnlineLibraryAction {
    Delete, Rename, MakePrivate, MakePublic, Favorite, Unfavorite, AddToLibrary, RemoveTracks,
}

internal data class OnlineLibraryMutation(
    val action: OnlineLibraryAction,
    val name: String = "",
    val tracks: List<Track> = emptyList(),
)

internal data class OnlineLibraryMutationResult(val refreshDiagnostic: String? = null)

internal data class OnlinePlaylistCreationResult(val playlist: OnlineLibraryResource, val refreshDiagnostic: String? = null)

/** Every mutation rechecks ownership/session and reads back the resulting provider state.
 * RemoveTracks removes all matching song IDs, never a fabricated positional occurrence ID.
 * An unsupported action is rejected, never implemented as a local-only change.
 */
internal interface OnlineLibraryManager {
    val supportsPlaylistTrackRemoval: Boolean
    val supportsPrivatePlaylistCreation: Boolean
    suspend fun inspectResource(account: OnlineAccountKey, kind: OnlineResourceKind, id: String): OnlineLibraryManagementState?
    suspend fun mutateResource(account: OnlineAccountKey, kind: OnlineResourceKind, id: String, mutation: OnlineLibraryMutation)
}
