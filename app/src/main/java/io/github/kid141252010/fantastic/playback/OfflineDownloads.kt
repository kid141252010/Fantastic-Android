package io.github.kid141252010.fantastic.playback

import io.github.kid141252010.fantastic.data.BackendText
import io.github.kid141252010.fantastic.localization.AppText
import io.github.kid141252010.fantastic.R
import android.content.Context
import android.content.Intent
import android.util.AtomicFile
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.kid141252010.fantastic.data.Prefs
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.FantasticApp
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import io.github.kid141252010.fantastic.data.compatibleLibraryCountries
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal enum class DownloadStatus {
    Queued, Downloading, Ready, Failed, Cancelled;

    val label: String get() = AppText.get(when (this) {
        Queued -> R.string.backend_download_status_queued
        Downloading -> R.string.backend_download_status_downloading
        Ready -> R.string.backend_download_status_ready
        Failed -> R.string.backend_download_status_failed
        Cancelled -> R.string.backend_download_status_cancelled
    })
}

@Serializable
internal data class OfflineDownload(
    val track: Track,
    val fileId: String,
    val server: String,
    val storefront: String,
    val quality: String,
    val status: DownloadStatus = DownloadStatus.Queued,
    val percent: Int? = null,
    val error: String? = null,
    val appleAccountKey: String? = null,
) {
    val key: String get() = if (track.source == Source.Apple && appleAccountKey != null)
        "device:$appleAccountKey:${track.mediaId}" else track.mediaId
}

/** Prefer records from the signed-in account; old account-less Apple records remain discoverable. */
internal fun preferredOfflineDownload(entries: List<OfflineDownload>, track: Track, accountKey: String?): OfflineDownload? {
    var current: OfflineDownload? = null
    var legacy: OfflineDownload? = null
    for (entry in entries) {
        if (entry.track.mediaId != track.mediaId) continue
        if (track.source == Source.Apple && track.country.normalizedAppleCountry() != null &&
            !compatibleLibraryCountries(track.country, entry.storefront)) continue
        if (track.source != Source.Apple) return entry
        if (accountKey != null && entry.appleAccountKey == accountKey &&
            (current == null || entry.status == DownloadStatus.Ready)) current = entry
        else if (entry.appleAccountKey == null && (legacy == null || entry.status == DownloadStatus.Ready)) legacy = entry
    }
    return current?.takeIf { it.status == DownloadStatus.Ready } ?: legacy?.takeIf { it.status == DownloadStatus.Ready }
        ?: current ?: legacy
}

internal fun visibleOfflineDownloads(entries: List<OfflineDownload>, accountKey: String?): List<OfflineDownload> {
    val tracks = LinkedHashMap<String, MutableList<OfflineDownload>>()
    val visible = ArrayList<OfflineDownload>(entries.size)
    for (entry in entries) {
        if (entry.track.source != Source.Apple) visible += entry
        else if (entry.appleAccountKey == null || accountKey != null && entry.appleAccountKey == accountKey)
            tracks.getOrPut(entry.track.mediaId) { mutableListOf() } += entry
    }
    for (matches in tracks.values) {
        preferredOfflineDownload(matches, matches.first().track, accountKey)?.let(visible::add)
    }
    return visible
}


internal data class OfflineAudio(val file: File, val quality: String, val fileId: String, val storefront: String)

internal interface OfflineAudioPin : AutoCloseable {
    val audio: OfflineAudio
    fun acquire(): OfflineAudioLease?
}

internal interface OfflineAudioLease : AutoCloseable {
    val file: File
}

/** Durable files are separate from the evictable streaming cache. One worker owns the active file. */
internal class OfflineDownloads(private val context: Context, private val prefs: Prefs, private val transfer: AudioFileTransfer) {
    private val directory = File(context.noBackupFilesDir, "offline-audio")
    private val index = AtomicFile(File(directory, "downloads.json"))
    private val json = Json { ignoreUnknownKeys = true }
    private val state = MutableStateFlow(load())
    val entries = state.asStateFlow()
    private val updates = Channel<List<OfflineDownload>>(Channel.CONFLATED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lifetimeLock = Any()
    private val lifetimes = mutableMapOf<String, FileLifetime>()
    private val active = mutableMapOf<String, Job>()
    private var workerRunning = false
    private val runtime get() = (context.applicationContext as FantasticApp).appleRuntime
    val currentEntries = combine(state, runtime.state) { entries, snapshot ->
        visibleOfflineDownloads(entries, snapshot.accountKey)
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private fun keyFor(track: Track): String = if (track.source == Source.Apple && runtime.state.value.accountKey != null)
        "device:${runtime.state.value.accountKey}:${track.mediaId}" else track.mediaId

    private class FileLifetime(val audio: OfflineAudio) {
        var pins = 0
        var leases = 0
        var retired = false
        var deleteQueued = false
    }

    init {
        scope.launch(Dispatchers.IO) {
            for (snapshot in updates) {
                try {
                    val stream = index.startWrite()
                    try {
                        stream.write(json.encodeToString(snapshot).toByteArray(Charsets.UTF_8))
                        index.finishWrite(stream)
                    } catch (error: Exception) {
                        index.failWrite(stream)
                        throw error
                    }
                } catch (error: IOException) {
                    Log.e("FantasticDownloads", "无法保存下载列表", error)
                }
            }
        }
        scope.launch {
            runtime.state.collect { snapshot ->
                state.value.filter { it.track.source == Source.Apple && it.appleAccountKey != null &&
                    it.appleAccountKey != snapshot.accountKey && it.status in setOf(DownloadStatus.Downloading, DownloadStatus.Queued) }
                    .forEach { cancel(it.key) }
            }
        }
    }
    fun audio(track: Track, requestedQuality: String?): OfflineAudio? = synchronized(lifetimeLock) {
        val accountKey = runtime.state.value.accountKey
        val job = preferredOfflineDownload(state.value, track, accountKey)
            ?.takeIf { it.status == DownloadStatus.Ready } ?: return@synchronized null
        if (track.source == Source.Apple && job.appleAccountKey != null && job.appleAccountKey != accountKey)
            return@synchronized null
        if (requestedQuality != null && requestedQuality != job.quality &&
            track.source.losslessFallback(requestedQuality) != job.quality) return@synchronized null
        val file = completed(job).takeIf(File::isFile) ?: return@synchronized null
        OfflineAudio(file, job.quality, job.fileId, job.storefront)
    }

    fun pin(fileId: String): OfflineAudioPin? = synchronized(lifetimeLock) {
        if (!FILE_ID.matches(fileId)) return@synchronized null
        val job = state.value.firstOrNull { it.fileId == fileId && it.status == DownloadStatus.Ready } ?: return@synchronized null
        if (job.track.source == Source.Apple && job.appleAccountKey != null && job.appleAccountKey != runtime.state.value.accountKey)
            return@synchronized null
        val audio = OfflineAudio(completed(job), job.quality, job.fileId, job.storefront)
        if (!audio.file.isFile) return@synchronized null
        val lifetime = lifetimes.getOrPut(fileId) { FileLifetime(audio) }
        if (lifetime.retired || lifetime.audio.file != audio.file) return@synchronized null
        lifetime.pins++
        object : OfflineAudioPin {
            private var closed = false
            override val audio = lifetime.audio

            override fun acquire(): OfflineAudioLease? = synchronized(lifetimeLock) {
                if (closed || lifetime.pins <= 0 || lifetimes[fileId] !== lifetime || !lifetime.audio.file.isFile) {
                    return@synchronized null
                }
                lifetime.leases++
                object : OfflineAudioLease {
                    private var leaseClosed = false
                    override val file: File = lifetime.audio.file

                    override fun close() {
                        synchronized(lifetimeLock) {
                            if (leaseClosed) return
                            leaseClosed = true
                            lifetime.leases--
                            deleteRetiredWhenIdle(lifetime)
                        }
                    }
                }
            }

            override fun close() {
                synchronized(lifetimeLock) {
                    if (closed) return
                    closed = true
                    lifetime.pins--
                    deleteRetiredWhenIdle(lifetime)
                }
            }
        }
    }

    fun enqueue(tracks: List<Track>, quality: String? = null) {
        val accountKey = runtime.state.value.accountKey
        val requested = tracks.filter { it.source != Source.Apple || accountKey != null }
        fun sameAccount(track: Track): OfflineDownload? = state.value.firstOrNull {
            it.track.mediaId == track.mediaId && (track.source != Source.Apple || it.appleAccountKey == accountKey)
        }
        fun previous(track: Track) = sameAccount(track) ?: preferredOfflineDownload(state.value, track, accountKey)
        fun country(track: Track): String? = if (track.source == Source.Apple)
            track.country.normalizedAppleCountry() ?: previous(track)?.storefront.normalizedAppleCountry() ?: prefs.storefront.normalizedAppleCountry()
        else prefs.storefront
        val new = requested.distinctBy { it.mediaId }.filter { track ->
            val region = country(track) ?: return@filter false
            val old = sameAccount(track)
            val changedAppleRegion = track.source == Source.Apple && old != null &&
                track.country.normalizedAppleCountry() != null && old.storefront != region
            track.source.validSongId(track.id) && (changedAppleRegion || old?.status !in
                setOf(DownloadStatus.Queued, DownloadStatus.Downloading, DownloadStatus.Ready))
        }.mapNotNull { track ->
            val selected = quality?.takeIf { q -> track.source.qualities.any { it.id == q } }
                ?: prefs.preferredQuality(track.source)
            val region = country(track) ?: return@mapNotNull null
            val apple = track.source == Source.Apple
            OfflineDownload(track, UUID.randomUUID().toString(), if (apple) "" else prefs.baseUrl, region, selected,
                appleAccountKey = accountKey.takeIf { apple })
        }
        if (new.isEmpty()) return
        val replaced = new.mapNotNullTo(hashSetOf()) { sameAccount(it.track)?.fileId }
        publish(state.value.filterNot { it.fileId in replaced } + new)
        launchService()
    }

    fun retry(key: String) {
        val job = find(key) ?: return
        if (job.key != keyFor(job.track) &&
            !(job.track.source == Source.Apple && job.appleAccountKey == null && job.key == job.track.mediaId)) return
        if (job.status !in setOf(DownloadStatus.Failed, DownloadStatus.Cancelled)) return
        val accountKey = runtime.state.value.accountKey
        if (job.track.source == Source.Apple && accountKey == null) return
        val quality = job.quality.takeIf { q -> job.track.source.qualities.any { it.id == q } }
            ?: prefs.preferredQuality(job.track.source)
        val apple = job.track.source == Source.Apple
        val queued = job.copy(fileId = if (apple && job.appleAccountKey != null) job.fileId else UUID.randomUUID().toString(),
            status = DownloadStatus.Queued, error = null, percent = null, server = if (apple) "" else prefs.baseUrl,
            quality = quality, appleAccountKey = if (apple) accountKey else job.appleAccountKey)
        publish(state.value.map { if (it.fileId == job.fileId) queued else it })
        launchService()
    }

    fun cancel(key: String) {
        val job = find(key) ?: return
        if (job.status !in setOf(DownloadStatus.Queued, DownloadStatus.Downloading)) return
        update(job.copy(status = DownloadStatus.Cancelled, percent = null))
        if (job.status == DownloadStatus.Downloading) synchronized(lifetimeLock) { active[job.fileId]?.cancel() }
    }

    fun remove(key: String) {
        val job = find(key) ?: return
        if (job.status == DownloadStatus.Downloading) synchronized(lifetimeLock) { active[job.fileId]?.cancel() }
        publish(state.value.filterNot { it.fileId == job.fileId })
    }
    fun removeAll(expected: List<OfflineDownload>) {
        if (expected.isEmpty()) return
        val expectedByKey = expected.associateBy(OfflineDownload::key)
        synchronized(lifetimeLock) {
            val current = state.value
            val removedFileIds = current.asSequence().filter { job -> expectedByKey[job.key] == job }
                .onEach { job -> if (job.status == DownloadStatus.Downloading) active[job.fileId]?.cancel() }
                .mapTo(hashSetOf()) { it.fileId }
            if (removedFileIds.isEmpty()) return@synchronized
            publish(current.filterNot { it.fileId in removedFileIds })
        }
    }

    fun failQueued(reason: String) = publish(state.value.map { job ->
        if (job.status == DownloadStatus.Queued) job.copy(status = DownloadStatus.Failed, error = reason) else job
    })

    suspend fun runPending() = coroutineScope {
        val started = synchronized(lifetimeLock) {
            if (workerRunning) false else { workerRunning = true; true }
        }
        if (!started) return@coroutineScope
        val workers = linkedMapOf<String, Pair<OfflineDownload, Job>>()
        try {
            while (true) {
                val activeApple = workers.values.any { it.first.track.source == Source.Apple }
                val queued = state.value.filter { it.status == DownloadStatus.Queued && it.fileId !in workers }
                val next = if (workers.size == 1 && activeApple) queued.firstOrNull { it.track.source == Source.Apple }
                    else queued.firstOrNull()
                val mayStart = next != null && (workers.isEmpty() ||
                    workers.size == 1 && activeApple && next.track.source == Source.Apple)
                if (mayStart) {
                    val job = checkNotNull(next)
                    val worker = launch { transfer(job) }
                    workers[job.fileId] = job to worker
                    synchronized(lifetimeLock) { active[job.fileId] = worker }
                    continue
                }
                val first = workers.entries.firstOrNull() ?: break
                first.value.second.join()
                workers.remove(first.key)
                synchronized(lifetimeLock) {
                    if (active[first.key] === first.value.second) active.remove(first.key)
                }
            }
        } finally {
            synchronized(lifetimeLock) {
                for ((fileId, pair) in workers) if (active[fileId] === pair.second) active.remove(fileId)
                workerRunning = false
            }
        }
    }

    private suspend fun transfer(job: OfflineDownload) {
        val attempt = kotlinx.coroutines.currentCoroutineContext()[Job]
        val partial = File(directory, job.fileId + ".part")
        update(job.copy(status = DownloadStatus.Downloading), durable = false)
        try {
            val apple = job.track.source == Source.Apple
            val appleKey = if (apple) job.appleAccountKey?.let {
                PlaybackCacheKey.device(it, job.storefront, job.track.id)
            } ?: throw IOException(BackendText.appleCacheSourceMismatch) else null
            withContext(Dispatchers.IO) {
                directory.mkdirs()
                if (!apple) partial.delete()
                else if (!partial.exists() && completed(job).isFile && File(partial.path + ".checkpoint").isFile) {
                    Files.move(completed(job).toPath(), partial.toPath(), StandardCopyOption.ATOMIC_MOVE)
                }
            }
            val report: (Int?) -> Unit = { percent ->
                scope.launch {
                    val current = find(job.key)
                    if (attempt?.isActive == true && current?.fileId == job.fileId &&
                        current.status == DownloadStatus.Downloading && current.percent != percent) {
                        update(current.copy(percent = percent), durable = false)
                    }
                }
            }
            val info = transfer.transfer(
                FullAudioRequest(job.track, job.server, job.storefront, job.quality, MAX_AUDIO_BYTES,
                    appleSegmentPriority = AppleSegmentPriority.Download, appleKey = appleKey),
                partial,
                reserve = {},
                progress = report,
            )
            withContext(Dispatchers.IO) {
                Files.move(partial.toPath(), completed(job).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
            updateActive(job.copy(quality = info.quality, status = DownloadStatus.Ready, percent = 100))
        } catch (error: CancellationException) {
            updateActive(job.copy(status = DownloadStatus.Failed, error = BackendText.downloadInterrupted))
            throw error
        } catch (error: Exception) {
            updateActive(job.copy(status = DownloadStatus.Failed, error = error.localizedMessage?.take(200) ?: BackendText.downloadFailed))
        } finally {
            val saved = find(job.key)?.let { it.fileId == job.fileId && it.status == DownloadStatus.Ready } == true
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                val current = find(job.key)
                val keepCheckpoint = job.track.source == Source.Apple && current?.fileId == job.fileId && !saved
                if (keepCheckpoint && !partial.exists() && completed(job).isFile) {
                    Files.move(completed(job).toPath(), partial.toPath(), StandardCopyOption.ATOMIC_MOVE)
                }
                if (!keepCheckpoint) {
                    partial.delete()
                    File(partial.path + ".checkpoint").delete()
                }
                if (!saved) completed(job).delete()
            }
        }
    }

    private fun launchService() {
        try { ContextCompat.startForegroundService(context, Intent(context, OfflineDownloadService::class.java)) }
        catch (_: IllegalStateException) { failQueued(BackendText.systemDownloadRetry) }
    }

    private fun find(key: String) = state.value.firstOrNull { it.key == key }
    private fun updateActive(job: OfflineDownload) {
        val existing = find(job.key)
        if (existing?.fileId == job.fileId && existing.status == DownloadStatus.Downloading) update(job)
    }
    private fun update(job: OfflineDownload, durable: Boolean = true) =
        publish(state.value.map { if (it.fileId == job.fileId) job else it }, durable)

    private fun publish(list: List<OfflineDownload>, durable: Boolean = true) {
        synchronized(lifetimeLock) {
            val old = state.value
            val retained = list.asSequence().filter { it.status == DownloadStatus.Ready }.mapTo(hashSetOf()) { it.fileId }
            old.filter { it.status == DownloadStatus.Ready && it.fileId !in retained }.forEach(::retireLocked)
            state.value = list
            val fileIds = list.mapTo(hashSetOf()) { it.fileId }
            old.filter { it.fileId !in fileIds && it.status != DownloadStatus.Ready }.forEach { removed ->
                scope.launch(Dispatchers.IO) {
                    val running = synchronized(lifetimeLock) { active[removed.fileId] }
                    running?.join()
                    File(directory, removed.fileId + ".part").delete()
                    File(directory, removed.fileId + ".part.checkpoint").delete()
                }
            }
            if (durable) updates.trySend(list)
        }
    }

    private fun retireLocked(job: OfflineDownload) {
        val fileId = job.fileId
        val lifetime = lifetimes.getOrPut(fileId) {
            FileLifetime(OfflineAudio(completed(job), job.quality, fileId, job.storefront))
        }
        lifetime.retired = true
        deleteRetiredWhenIdle(lifetime)
    }

    private fun deleteRetiredWhenIdle(lifetime: FileLifetime) {
        if (!lifetime.retired || lifetime.pins != 0 || lifetime.leases != 0 || lifetime.deleteQueued) return
        lifetime.deleteQueued = true
        scope.launch(Dispatchers.IO) {
            val removed = !lifetime.audio.file.exists() || lifetime.audio.file.delete()
            synchronized(lifetimeLock) {
                if (lifetimes[lifetime.audio.fileId] !== lifetime) return@synchronized
                if (removed) lifetimes.remove(lifetime.audio.fileId)
                else {
                    lifetime.deleteQueued = false
                    Log.w("FantasticDownloads", BackendText.downloadFileDeleteFailed(lifetime.audio.fileId))
                }
            }
        }
    }

    private fun completed(job: OfflineDownload) = File(directory, job.fileId + ".audio")
    private fun load(): List<OfflineDownload> = runCatching {
        json.decodeFromString<List<OfflineDownload>>(index.readFully().decodeToString()).mapNotNull { job ->
            if (!FILE_ID.matches(job.fileId)) return@mapNotNull null
            when {
                job.status == DownloadStatus.Ready && completed(job).isFile -> job
                job.status == DownloadStatus.Ready -> job.copy(status = DownloadStatus.Failed, percent = null, error = BackendText.offlineFileMissing)
                job.status == DownloadStatus.Downloading || job.status == DownloadStatus.Queued -> {
                    if (job.track.source != Source.Apple) File(directory, job.fileId + ".part").delete()
                    job.copy(status = DownloadStatus.Failed, percent = null, error = BackendText.downloadInterruptedRetry)
                }
                else -> job
            }
        }
    }.getOrDefault(emptyList())

    companion object {
        const val MAX_AUDIO_BYTES = 512L * 1024 * 1024
        private val FILE_ID = Regex("[0-9a-f-]{36}")
    }
}
