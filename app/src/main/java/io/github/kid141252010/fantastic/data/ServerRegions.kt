package io.github.kid141252010.fantastic.data

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
import okhttp3.OkHttpClient

internal data class ServerRegionsState(
    val entries: Map<String, List<String>> = emptyMap(),
    val loading: Boolean = true,
    val refreshingServer: String? = null,
    val persistenceError: String? = null,
)

/** Successful region lists have no expiry. Only startup misses and explicit refreshes use the network. */
internal class ServerRegions(context: Context, private val client: OkHttpClient) {
    private val file = File(context.applicationContext.filesDir, "apple-regions.json")
    private val atomicFile = AtomicFile(file)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val started = AtomicBoolean(false)
    private var loaded = false
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mutableState = MutableStateFlow(ServerRegionsState())
    val state: StateFlow<ServerRegionsState> = mutableState.asStateFlow()

    fun start(baseUrl: String) {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            mutex.withLock {
                load()
                val server = SourceStatus.normalizeBaseUrl(baseUrl) ?: return@withLock
                if (mutableState.value.entries[server] == null) fetch(server)
            }
        }
    }

    /** Read the disk cache and fetch only when this server has no cached list yet. */
    suspend fun regions(baseUrl: String): List<String> = withContext(Dispatchers.IO) {
        val server = SourceStatus.normalizeBaseUrl(baseUrl) ?: throw IOException(BackendText.serverInvalid)
        mutex.withLock {
            load()
            mutableState.value.entries[server] ?: fetch(server).getOrThrow()
        }
    }

    /** Explicit refresh after a verified server status; failures keep the previous cached list. */
    suspend fun refresh(baseUrl: String, status: SourceStatus.Wrapper): List<String> = withContext(Dispatchers.IO) {
        val server = SourceStatus.normalizeBaseUrl(baseUrl) ?: throw IOException(BackendText.serverInvalid)
        mutex.withLock {
            load()
            fetch(server, status).getOrThrow()
        }
    }

    // The mutex covers disk loading, the request, merging, and persistence, including draft servers.
    private suspend fun fetch(server: String, known: SourceStatus.Wrapper? = null): Result<List<String>> {
        mutableState.value = mutableState.value.copy(refreshingServer = server)
        try {
            val result = try {
                val status = known ?: SourceStatus.wrapper(client, server)
                if (status.httpCode !in 200..299 || !status.serverReachable) {
                    throw IOException(status.message)
                }
                val regions = cleanCodes(status.regions)
                if (regions.isEmpty()) throw IOException(BackendText.appleRegionsEmpty)
                Result.success(regions)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Result.failure(error)
            }
            result.getOrNull()?.let { regions ->
                val current = mutableState.value
                mutableState.value = current.copy(entries = current.entries + (server to regions))
                persist()
            }
            return result
        } finally {
            mutableState.value = mutableState.value.copy(refreshingServer = null)
        }
    }

    private fun load() {
        if (loaded) return
        loaded = true
        mutableState.value = try {
            val entries = if (!file.exists() && !File(file.path + ".bak").exists()) emptyMap() else {
                val stored = atomicFile.openRead().use { input ->
                    json.decodeFromString<StoredRegions>(input.bufferedReader(Charsets.UTF_8).readText())
                }
                if (stored.version != 1) throw IOException(BackendText.regionCacheVersionUnsupported)
                stored.servers.mapNotNull { (key, value) ->
                    val server = SourceStatus.normalizeBaseUrl(key) ?: return@mapNotNull null
                    val regions = value.wrapperRegions?.let(::cleanCodes)?.takeIf { it.isNotEmpty() }
                        ?: return@mapNotNull null
                    server to regions
                }.toMap()
            }
            ServerRegionsState(entries = entries, loading = false)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            ServerRegionsState(loading = false, persistenceError = BackendText.regionCacheReadFailed)
        }
    }

    private fun persist() {
        try {
            val stored = StoredRegions(1, mutableState.value.entries.mapValues { (_, regions) ->
                StoredEntry(wrapperRegions = regions)
            })
            val stream = atomicFile.startWrite()
            try {
                stream.write(json.encodeToString(stored).toByteArray(Charsets.UTF_8))
                atomicFile.finishWrite(stream)
            } catch (error: Exception) {
                atomicFile.failWrite(stream)
                throw error
            }
            mutableState.value = mutableState.value.copy(persistenceError = null)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            mutableState.value = mutableState.value.copy(persistenceError = BackendText.regionCacheSaveFailed)
        }
    }

    private fun cleanCodes(values: List<String>): List<String> =
        values.filter { it.length == 2 && it.all { char -> char in 'a'..'z' } }.distinct()

    // Same on-disk schema as the retired AppleRegions cache so existing files keep working.
    @Serializable
    private data class StoredRegions(val version: Int, val servers: Map<String, StoredEntry>)

    @Serializable
    private data class StoredEntry(val wrapperRegions: List<String>? = null)
}
