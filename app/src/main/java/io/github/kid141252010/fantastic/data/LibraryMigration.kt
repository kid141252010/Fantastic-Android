package io.github.kid141252010.fantastic.data

import android.content.Context
import android.util.AtomicFile
import io.github.kid141252010.fantastic.BuildConfig
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal enum class LocalLibraryMigrationMode { Keep, Replace, Merge }

@Serializable
internal enum class OnlineMigrationStage { Creating, Writing, Complete, NeedsReview, Abandoned }

@Serializable
internal enum class OnlineMigrationItemStatus { Confirmed, Skipped, Failed, Unconfirmed }

@Serializable
internal data class OnlineMigrationItem(
    val source: Source,
    val id: String,
    val title: String,
    val status: OnlineMigrationItemStatus,
    val reason: String = "",
)

@Serializable
internal data class OnlineMigrationOperation(
    val account: OnlineAccountKey,
    val playlistId: String?,
    val playlistName: String,
    val stage: OnlineMigrationStage,
    val items: List<OnlineMigrationItem>,
    val operationId: String = UUID.randomUUID().toString(),
    val targetKind: String = OnlineWriteTargetKind.Playlist.name,
    val tracks: List<Track> = emptyList(),
    val blocks: List<OnlineLibraryBlockRule> = emptyList(),
    val confirmedAtMs: Long = 0,
)

internal data class LibraryMigrationState(
    val mode: LocalLibraryMigrationMode = LocalLibraryMigrationMode.Keep,
    val backupAvailable: Boolean = false,
    val backupAtMs: Long = 0,
    val pending: List<OnlineMigrationOperation> = emptyList(),
    val loading: Boolean = true,
    val storageError: Boolean = false,
)

internal data class OnlineMigrationWriteReport(
    val account: OnlineAccountKey,
    val playlistId: String?,
    val items: List<OnlineMigrationItem>,
)

@Serializable
private data class MigrationBackupRef(val name: String, val atMs: Long, val version: String, val sha256: String)

@Serializable
private data class MigrationBackup(
    val schema: Int = 1,
    val atMs: Long,
    val version: String,
    val sha256: String,
    val library: String,
)

@Serializable
private data class MigrationDisk(
    val schema: Int = 1,
    val mode: LocalLibraryMigrationMode = LocalLibraryMigrationMode.Keep,
    val backups: List<MigrationBackupRef> = emptyList(),
    val operations: List<OnlineMigrationOperation> = emptyList(),
)

/** Explicit, foreground-only commands; neither construction nor account observation performs writes. */
internal class LibraryMigrationCoordinator(
    context: Context,
    private val library: MusicLibrary,
    private val onlineLibraryStore: OnlineLibraryStore,
    private val isCurrentAccount: (OnlineAccountKey) -> Boolean,
    private val currentBlocks: ((OnlineAccountKey) -> List<OnlineLibraryBlockRule>)? = null,
) {
    private val directory = File(context.applicationContext.noBackupFilesDir, "library-migration")
    private val journal = AtomicFile(File(directory, "journal.json"))
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mutex = Mutex()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loaded = false
    private var loadFailure: Exception? = null
    private var disk = MigrationDisk()
    private val mutableState = MutableStateFlow(project())
    val state: StateFlow<LibraryMigrationState> = mutableState.asStateFlow()

    init {
        ioScope.launch { mutex.withLock { ensureLoaded() } }
    }

    suspend fun apply(
        mode: LocalLibraryMigrationMode,
        source: Source? = null,
        account: OnlineAccountKey? = null,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoaded(); requireJournal()
            when (mode) {
                LocalLibraryMigrationMode.Keep -> Unit
                LocalLibraryMigrationMode.Replace -> {
                    val selectedSource = requireNotNull(source) { "Choose a platform before replacing local content" }
                    val expected = requireNotNull(account) { "Sign in before replacing local content" }
                    require(expected.source == selectedSource && isCurrentAccount(expected)) { "Online account changed" }
                    val stored = onlineLibraryStore.loadedSnapshot().accounts.firstOrNull { it.account.sameAccount(expected) }
                        ?: throw IllegalStateException("Sync the selected account before replacing local content")
                    check(stored.policy.enabled && stored.sync.status == OnlineSyncStatus.Complete && stored.sync.completedAtMs > 0) {
                        "A complete sync is required before replacing local content"
                    }
                    backupLocked(clear = true, source = selectedSource)
                }
                LocalLibraryMigrationMode.Merge -> {
                    val selectedSource = requireNotNull(source) { "Choose a platform before merging local content" }
                    val expected = requireNotNull(account) { "Sign in before merging local content" }
                    require(expected.source == selectedSource && isCurrentAccount(expected)) { "Online account changed" }
                    val tracks = localTracks().filter { it.source == selectedSource }.mapTo(hashSetOf()) { it.source to it.id }
                    check(tracks.isNotEmpty()) { "No local songs are available to merge" }
                    val operation = disk.operations.filter { it.account.sameAccount(expected) && it.confirmedAtMs > 0 }
                        .maxByOrNull { it.confirmedAtMs }
                        ?: throw IllegalStateException("Write and verify every local song before merging")
                    val confirmed = operation.items.asSequence().filter { it.status == OnlineMigrationItemStatus.Confirmed }
                        .mapTo(hashSetOf()) { it.source to it.id }
                    check(tracks.all { it in confirmed }) { "Some local songs are not confirmed on the selected platform" }
                    val stored = onlineLibraryStore.loadedSnapshot().accounts.firstOrNull { it.account.sameAccount(expected) }
                        ?: throw IllegalStateException("The selected account has no cached library")
                    check(stored.sync.status == OnlineSyncStatus.Complete && stored.sync.completedAtMs >= operation.confirmedAtMs) {
                        "Refresh and verify the platform library after writing local songs"
                    }
                }
            }
            save(disk.copy(mode = mode))
        }
    }

    suspend fun backup() = withContext(Dispatchers.IO) {
        mutex.withLock { ensureLoaded(); requireJournal(); backupLocked(clear = false) }
    }

    suspend fun restore() = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoaded(); requireJournal()
            check(disk.backups.isNotEmpty()) { "No migration backup is available" }
            val backups = disk.backups.sortedByDescending { it.atMs }.map { readBackup(it).library }
            library.migrationRestore(backups)
            save(disk.copy(mode = LocalLibraryMigrationMode.Keep))
        }
    }

    fun localTracks(): List<Track> {
        val snapshot = library.snapshot.value
        val tracks = LinkedHashMap<Pair<Source, String>, Track>()
        fun add(track: Track?) { if (track != null) tracks.putIfAbsent(track.source to track.id, track) }
        fun addHit(hit: CatalogHit) {
            if (hit.kind != "song") return
            add(hit.track ?: Track(hit.id, hit.source, hit.title, hit.subtitle, "", hit.artwork, 0, country = hit.country))
        }
        snapshot.items.forEach { entry ->
            addHit(entry.hit)
            entry.albumTracks.forEach(::add)
        }
        snapshot.playlists.forEach { playlist -> playlist.tracks.forEach { addHit(it.hit) } }
        return tracks.values.toList()
    }


    suspend fun write(
        adapter: ProviderOnlineLibraryAdapter,
        account: OnlineAccountKey,
        tracks: List<Track>,
        target: OnlineWriteTargetKind,
        playlistName: String = "",
        blocks: List<OnlineLibraryBlockRule> = emptyList(),
    ): OnlineMigrationWriteReport = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoaded(); requireJournal()
            requireAccount(adapter, account)
            check(disk.operations.none { it.account.sameAccount(account) && it.stage != OnlineMigrationStage.Complete && it.stage != OnlineMigrationStage.Abandoned }) {
                "Resolve or resume the pending migration before starting another write"
            }
            require(target != OnlineWriteTargetKind.Library || account.source == Source.Apple) { "Unsupported library target" }
            val name = playlistName.trim()
            require(target != OnlineWriteTargetKind.Playlist || name.isNotEmpty() && name.length <= 200) { "Playlist name is required" }
            val clean = tracks.distinctBy { it.source to it.id }.map(::journalTrack)
            require(clean.size <= MAX_TRACKS) { "Too many migration tracks" }
            val rules = blocks.filter { it.account.sameAccount(account) && it.enabled }
            val activeRules = currentBlocks?.invoke(account) ?: rules
            val items = clean.map { track ->
                val reason = skipReason(track, account, activeRules)
                OnlineMigrationItem(track.source, track.id, track.title,
                    if (reason == null) OnlineMigrationItemStatus.Unconfirmed else OnlineMigrationItemStatus.Skipped,
                    reason ?: "not_started")
            }
            backupLocked(clear = false)
            requireAccount(adapter, account)
            var operation = OnlineMigrationOperation(account, null, name,
                if (target == OnlineWriteTargetKind.Playlist) OnlineMigrationStage.Creating else OnlineMigrationStage.Writing,
                items, targetKind = target.name, tracks = clean, blocks = rules)
            // Intent is durable before create. A crash after this point must NEVER re-create by name.
            put(operation)
            if (items.none { it.status != OnlineMigrationItemStatus.Skipped }) {
                operation = operation.copy(stage = OnlineMigrationStage.Complete)
                put(operation)
                return@withLock report(operation)
            }
            if (target == OnlineWriteTargetKind.Playlist) {
                try {
                    requireAccount(adapter, account)
                    val playlist = adapter.createPlaylist(account, name)
                    requireAccount(adapter, account)
                    check(playlist.kind == OnlineResourceKind.Playlist && playlist.remoteId.isNotBlank()) { "Invalid created playlist" }
                    operation = operation.copy(playlistId = playlist.remoteId, stage = OnlineMigrationStage.Writing)
                    // Persist the exact provider ID before the first addTracks call.
                    put(operation)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    operation = operation.copy(stage = OnlineMigrationStage.NeedsReview,
                        items = operation.items.map { if (it.status == OnlineMigrationItemStatus.Skipped) it else
                            it.copy(status = OnlineMigrationItemStatus.Unconfirmed, reason = "creation_needs_review") })
                    put(operation)
                    return@withLock report(operation)
                }
            }
            execute(adapter, operation)
        }
    }

    suspend fun resume(adapter: ProviderOnlineLibraryAdapter, account: OnlineAccountKey): OnlineMigrationWriteReport =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                ensureLoaded(); requireJournal(); requireAccount(adapter, account)
                var operation = pendingForRecovery(account)
                if (operation.account != account) {
                    operation = operation.copy(account = account)
                    put(operation)
                }
                if (operation.targetKind == OnlineWriteTargetKind.Playlist.name && operation.playlistId == null) {
                    return@withLock report(operation)
                }
                backupLocked(clear = false)
                requireAccount(adapter, account)
                execute(adapter, operation)
            }
        }

    suspend fun resolvePlaylist(
        adapter: ProviderOnlineLibraryAdapter,
        account: OnlineAccountKey,
        playlistId: String,
    ): OnlineMigrationWriteReport = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoaded(); requireJournal(); requireAccount(adapter, account)
            require(playlistId.isNotBlank() && playlistId.length <= 256 && playlistId.none { it.isISOControl() }) { "Invalid playlist ID" }
            var operation = pendingForRecovery(account)
            require(operation.targetKind == OnlineWriteTargetKind.Playlist.name && operation.playlistId == null) {
                "Only uncertain playlist creation can be resolved"
            }
            if (operation.account != account) operation = operation.copy(account = account)
            backupLocked(clear = false)
            requireAccount(adapter, account)
            val resolved = operation.copy(playlistId = playlistId, stage = OnlineMigrationStage.Writing)
            put(resolved)
            execute(adapter, resolved)
        }
    }
    suspend fun abandon(adapter: ProviderOnlineLibraryAdapter, account: OnlineAccountKey) = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoaded(); requireJournal(); requireAccount(adapter, account)
            put(pendingForRecovery(account).copy(stage = OnlineMigrationStage.Abandoned))
        }
    }


    private suspend fun execute(adapter: ProviderOnlineLibraryAdapter, initial: OnlineMigrationOperation): OnlineMigrationWriteReport {
        var operation = initial
        val target = OnlineWriteTarget(OnlineWriteTargetKind.valueOf(operation.targetKind), operation.playlistId.orEmpty())
        val pending = operation.items.indices.filter { operation.items[it].status != OnlineMigrationItemStatus.Confirmed &&
            operation.items[it].status != OnlineMigrationItemStatus.Skipped }
        for (indices in pending.chunked(100)) {
            currentCoroutineContext().ensureActive()
            if (!isCurrentAccount(adapter.currentAccount(), operation.account)) {
                operation = operation.copy(stage = OnlineMigrationStage.NeedsReview)
                put(operation)
                return report(operation)
            }
            val rules = currentBlocks?.invoke(operation.account) ?: operation.blocks
            val items = operation.items.toMutableList()
            val batch = indices.filter { index ->
                val reason = skipReason(operation.tracks[index], operation.account, rules, operation.playlistId)
                items[index] = items[index].copy(status = if (reason == null) OnlineMigrationItemStatus.Unconfirmed else OnlineMigrationItemStatus.Skipped,
                    reason = reason ?: "write_in_flight")
                reason == null
            }
            operation = operation.copy(items = items, stage = OnlineMigrationStage.Writing)
            // Persist every in-flight item before a batch can change the provider account.
            put(operation)
            if (batch.isEmpty()) continue
            val receipt = try {
                requireAccount(adapter, operation.account)
                adapter.addTracks(operation.account, target, batch.map { operation.tracks[it] }).also {
                    requireAccount(adapter, operation.account)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
            val current = isCurrentAccount(adapter.currentAccount(), operation.account)
            val confirmed = receipt?.confirmedIds.orEmpty().toHashSet()
            val unconfirmed = receipt?.unconfirmedIds.orEmpty().toHashSet()
            val results = operation.items.toMutableList()
            batch.forEach { index ->
                val item = results[index]
                results[index] = when {
                    !current -> item.copy(status = OnlineMigrationItemStatus.Unconfirmed, reason = "account_changed")
                    receipt == null -> item.copy(status = OnlineMigrationItemStatus.Unconfirmed, reason = "write_not_confirmed")
                    item.id in confirmed -> item.copy(status = OnlineMigrationItemStatus.Confirmed, reason = "")
                    item.id in unconfirmed -> item.copy(status = OnlineMigrationItemStatus.Unconfirmed, reason = "accepted_not_read_back")
                    else -> item.copy(status = OnlineMigrationItemStatus.Failed, reason = "not_confirmed_by_provider")
                }
            }
            operation = operation.copy(items = results, stage = if (current && receipt != null) OnlineMigrationStage.Writing else OnlineMigrationStage.NeedsReview)
            put(operation)
            if (!current || receipt == null) return report(operation)
        }
        val allConfirmed = operation.items.isNotEmpty() && operation.items.all { it.status == OnlineMigrationItemStatus.Confirmed }
        operation = operation.copy(
            stage = if (operation.items.all {
                it.status == OnlineMigrationItemStatus.Confirmed || it.status == OnlineMigrationItemStatus.Skipped
            }) OnlineMigrationStage.Complete else OnlineMigrationStage.NeedsReview,
            confirmedAtMs = if (allConfirmed) System.currentTimeMillis() else 0,
        )
        put(operation)
        return report(operation)
    }

    private fun skipReason(
        track: Track,
        account: OnlineAccountKey,
        blocks: List<OnlineLibraryBlockRule>,
        playlistId: String? = null,
    ): String? {
        if (track.source != account.source) return "cross_source"
        if (!validCatalogId(track.source, "song", track.id) || track.id == "0") return "unmappable_id"
        if (track.providerAccountId != null && track.providerAccountId != account.accountId) return "cross_account"
        if (blocks.any { rule -> rule.enabled && rule.account.sameAccount(account) && when (rule.kind) {
            OnlineResourceKind.Song -> rule.remoteId == track.id
            OnlineResourceKind.Album -> rule.remoteId == track.albumId
            OnlineResourceKind.Artist -> rule.remoteId == track.artistId
            OnlineResourceKind.Playlist -> playlistId != null && rule.remoteId == playlistId
        } }) return "blocked"
        return null
    }

    private fun journalTrack(track: Track): Track = Track(
        id = track.id, source = track.source, title = track.title.take(300), artist = track.artist.take(300),
        album = track.album.take(300), artworkTemplate = null, durationMs = track.durationMs,
        artistId = track.artistId, albumId = track.albumId, country = track.country,
        providerAccountId = track.providerAccountId,
    )

    private fun pendingForRecovery(account: OnlineAccountKey): OnlineMigrationOperation =
        disk.operations.firstOrNull { it.stage != OnlineMigrationStage.Complete && it.stage != OnlineMigrationStage.Abandoned && it.account.sameAccount(account) }
            ?: throw IllegalStateException("No pending migration for this signed-in account")

    private fun isCurrentAccount(current: OnlineAccountKey?, expected: OnlineAccountKey): Boolean =
        current == expected

    private fun requireAccount(adapter: ProviderOnlineLibraryAdapter, account: OnlineAccountKey) {
        check(adapter.source == account.source && isCurrentAccount(adapter.currentAccount(), account)) { "Online account changed" }
    }


    private fun report(operation: OnlineMigrationOperation) =
        OnlineMigrationWriteReport(operation.account, operation.playlistId, operation.items)

    private fun put(operation: OnlineMigrationOperation) {
        val index = disk.operations.indexOfFirst { it.operationId == operation.operationId }
        val next = if (index < 0) disk.operations + operation else disk.operations.toMutableList().also { it[index] = operation }
        save(disk.copy(operations = next))
    }

    private suspend fun backupLocked(clear: Boolean, source: Source? = null) {
        library.migrationBackup(clear, source) { text ->
            library.validateMigrationBackup(text)
            val backup = MigrationBackup(atMs = System.currentTimeMillis(), version = BuildConfig.VERSION_NAME,
                sha256 = sha256(text), library = text)
            val ref = MigrationBackupRef("backup-${backup.atMs}-${UUID.randomUUID()}.json", backup.atMs, backup.version, backup.sha256)
            writeFile(AtomicFile(File(directory, ref.name)), json.encodeToString(backup))
            check(readBackup(ref) == backup) { "Migration backup verification failed" }
            save(disk.copy(backups = disk.backups + ref))
        }
    }

    private fun readBackup(ref: MigrationBackupRef): MigrationBackup {
        require(ref.name.matches(Regex("backup-[0-9]+-[a-f0-9-]+\\.json"))) { "Invalid backup path" }
        val backup = json.decodeFromString<MigrationBackup>(readFile(AtomicFile(File(directory, ref.name)), MAX_BACKUP_BYTES))
        check(backup.schema == 1 && backup.atMs == ref.atMs && backup.version == ref.version &&
            backup.sha256 == ref.sha256 && sha256(backup.library) == ref.sha256) { "Migration backup checksum mismatch" }
        library.validateMigrationBackup(backup.library)
        return backup
    }

    private fun load(): MigrationDisk = try {
        if (!journal.baseFile.exists() && !File(journal.baseFile.path + ".bak").exists()) MigrationDisk()
        else json.decodeFromString<MigrationDisk>(readFile(journal, MAX_JOURNAL_BYTES)).also { stored ->
            require(stored.schema == 1)
            stored.backups.forEach { readBackup(it) }
            stored.operations.forEach { operation ->
                require(operation.items.size == operation.tracks.size && operation.items.size <= MAX_TRACKS)
                require(operation.targetKind in OnlineWriteTargetKind.entries.map { it.name })
                require(operation.items.indices.all { index -> operation.items[index].let {
                    it.source == operation.tracks[index].source && it.id == operation.tracks[index].id
                } })
            }
        }
    } catch (error: Exception) {
        loadFailure = error
        MigrationDisk()
    }

    private fun ensureLoaded() {
        if (loaded) return
        try {
            disk = load()
        } catch (error: Exception) {
            loadFailure = error
            disk = MigrationDisk()
        } finally {
            loaded = true
            mutableState.value = project()
        }
    }

    private fun requireJournal() {
        loadFailure?.let { throw IOException("Migration recovery journal is unreadable; original files were preserved", it) }
    }

    private fun project() = LibraryMigrationState(disk.mode, disk.backups.isNotEmpty(),
        disk.backups.maxOfOrNull { it.atMs } ?: 0, disk.operations.filter {
            it.stage != OnlineMigrationStage.Complete && it.stage != OnlineMigrationStage.Abandoned
        }, loading = !loaded, storageError = loadFailure != null)

    private fun save(next: MigrationDisk) {
        writeFile(journal, json.encodeToString(next), MAX_JOURNAL_BYTES)
        disk = next
        // Backup callbacks run on MusicLibrary's IO actor, sequentially while the migration mutex is held.
        mutableState.value = project()
    }

    private fun writeFile(file: AtomicFile, text: String, limit: Int = MAX_BACKUP_BYTES) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size <= limit) { "Migration storage limit exceeded" }
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create private migration directory" }
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    private fun readFile(file: AtomicFile, limit: Int): String = file.openRead().use { stream ->
        require(stream.channel.size() <= limit) { "Migration file exceeds storage limit" }
        stream.bufferedReader(Charsets.UTF_8).readText()
    }

    private fun sha256(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private companion object {
        const val MAX_TRACKS = 10_000
        const val MAX_JOURNAL_BYTES = 32 * 1024 * 1024
        const val MAX_BACKUP_BYTES = 64 * 1024 * 1024
    }
}
