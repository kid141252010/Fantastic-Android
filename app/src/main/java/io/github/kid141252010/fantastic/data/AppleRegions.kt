package io.github.kid141252010.fantastic.data

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.IOException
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class AppleRegionsState(
    val entries: Map<String, AppleRegionEntry> = emptyMap(),
    val loading: Boolean = true,
    val refreshingServer: String? = null,
    val persistenceError: String? = null,
)

internal data class AppleRegionEntry(
    val storefronts: List<AppleStorefront>? = null,
    val wrapperRegions: List<String>? = null,
    val storefrontError: String? = null,
    val wrapperError: String? = null,
)

internal data class AppleRegionRefresh(
    val storefronts: Result<List<AppleStorefront>>,
    val wrapper: Result<SourceStatus.Wrapper>,
)

/** Successful region sets are persistent per origin; only misses and explicit refreshes use network. */
internal class AppleRegions(context: Context, private val apple: AppleCatalogApi, private val client: OkHttpClient) {
    private val file = File(context.applicationContext.filesDir, "apple-regions.json")
    private val atomicFile = AtomicFile(file)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val startedIdentities = mutableSetOf<String>()
    private var loaded = false
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mutableState = MutableStateFlow(AppleRegionsState())
    val state: StateFlow<AppleRegionsState> = mutableState.asStateFlow()

    fun entryKey(baseUrl: String): String? = if (apple.isDeviceOrigin) {
        apple.originCacheKey()?.takeIf { it.startsWith("device:") }
    } else SourceStatus.normalizeBaseUrl(baseUrl)

    private fun currentIdentity(serverBaseUrl: String? = null): String? = if (apple.isDeviceOrigin) {
        apple.originCacheKey()?.takeIf { it.startsWith("device:") }
    } else SourceStatus.normalizeBaseUrl(serverBaseUrl ?: apple.originCacheKey().orEmpty())

    fun start(baseUrl: String) {
        val identity = currentIdentity(baseUrl) ?: return
        synchronized(startedIdentities) { if (!startedIdentities.add(identity)) return }
        scope.launch {
            mutex.withLock {
                load()
                if (currentIdentity(baseUrl) != identity) return@withLock
                val previous = mutableState.value.entries[identity]
                if (apple.isDeviceOrigin) {
                    if (previous?.storefronts == null) fetchDevice(identity)
                } else if (previous?.storefronts == null || previous.wrapperRegions == null) {
                    fetch(identity, previous?.storefronts == null, previous?.wrapperRegions == null)
                }
            }
        }
    }


    // Refresh and follow-up requests survive the settings screen's coroutine scope.
    fun refreshAfterStatusInBackground(
        baseUrl: String,
        status: SourceStatus.Wrapper,
        onComplete: suspend (Result<AppleRegionRefresh>) -> Unit,
    ) {
        scope.launch {
            val result = try {
                Result.success(refresh(baseUrl, status))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Result.failure(error)
            }
            withContext(Dispatchers.Main.immediate) { onComplete(result) }
        }
    }

    suspend fun refresh(
        baseUrl: String,
        checkedWrapper: SourceStatus.Wrapper? = null,
    ): AppleRegionRefresh = withContext(Dispatchers.IO) {
        if (apple.isDeviceOrigin) throw IOException(BackendText.appleDeviceRuntimeUnavailable)
        val server = SourceStatus.normalizeBaseUrl(baseUrl) ?: throw IOException(BackendText.serverInvalid)
        mutex.withLock {
            load()
            if (currentIdentity(server) != server) throw IOException(BackendText.appleCacheSourceMismatch)
            val knownWrapper = checkedWrapper?.let { Result.success(it) }
            val (storefronts, wrapper) = fetch(
                server,
                fetchStorefronts = true,
                fetchWrapper = knownWrapper == null,
                knownWrapper = knownWrapper,
            )
            AppleRegionRefresh(checkNotNull(storefronts), checkNotNull(wrapper))
        }
    }
    // The mutex covers disk loading, requests, merging, and persistence, including draft servers.
    private suspend fun fetch(
        server: String,
        fetchStorefronts: Boolean,
        fetchWrapper: Boolean,
        knownWrapper: Result<SourceStatus.Wrapper>? = null,
    ): Pair<Result<List<AppleStorefront>>?, Result<SourceStatus.Wrapper>?> {
        if (apple.isDeviceOrigin || currentIdentity(server) != server) throw IOException(BackendText.appleCacheSourceMismatch)
        mutableState.value = mutableState.value.copy(refreshingServer = server)
        try {
            val results = coroutineScope {
                val storefronts = if (fetchStorefronts) async {
                    attempt {
                        cleanStorefronts(apple.storefronts(server))
                            ?: throw IOException(BackendText.appleRegionsEmpty)
                    }
                } else null
                val wrapper = if (fetchWrapper) async { attempt { SourceStatus.wrapper(client, server) } } else null
                storefronts?.await() to (knownWrapper ?: wrapper?.await())
            }
            currentCoroutineContext().ensureActive()
            if (apple.isDeviceOrigin || currentIdentity(server) != server) throw IOException(BackendText.appleCacheSourceMismatch)
            val (storefronts, wrapper) = results
            val current = mutableState.value
            val previous = current.entries[server] ?: AppleRegionEntry()
            val status = wrapper?.getOrNull()
            val validWrapper = status?.takeIf { it.httpCode in 200..299 && it.serverReachable && it.available }
            val entry = previous.copy(
                storefronts = storefronts?.getOrNull() ?: previous.storefronts,
                wrapperRegions = validWrapper?.regions?.let(::cleanCodes) ?: previous.wrapperRegions,
                storefrontError = if (storefronts != null) storefronts.exceptionOrNull()?.message else previous.storefrontError,
                wrapperError = if (wrapper == null) previous.wrapperError else when {
                    wrapper.isFailure -> wrapper.exceptionOrNull()?.message ?: BackendText.wrapperRequestFailed
                    validWrapper == null -> status?.message ?: BackendText.wrapperStatusInvalid
                    else -> null
                },
            )
            mutableState.value = current.copy(entries = current.entries + (server to entry))
            persist()
            return results
        } finally {
            if (mutableState.value.refreshingServer == server) mutableState.value = mutableState.value.copy(refreshingServer = null)
        }
    }

    private suspend fun fetchDevice(identity: String) {
        if (!apple.isDeviceOrigin || currentIdentity() != identity) return
        mutableState.value = mutableState.value.copy(refreshingServer = identity)
        try {
            val result = attempt {
                cleanStorefronts(apple.storefronts()) ?: throw IOException(BackendText.appleRegionsEmpty)
            }
            currentCoroutineContext().ensureActive()
            if (!apple.isDeviceOrigin || currentIdentity() != identity) return
            val current = mutableState.value
            val previous = current.entries[identity] ?: AppleRegionEntry()
            val entry = previous.copy(
                storefronts = result.getOrNull() ?: previous.storefronts,
                storefrontError = result.exceptionOrNull()?.message,
            )
            mutableState.value = current.copy(entries = current.entries + (identity to entry))
            persist()
        } finally {
            if (mutableState.value.refreshingServer == identity) mutableState.value = mutableState.value.copy(refreshingServer = null)
        }
    }

    private fun load() {
        if (loaded) return
        loaded = true
        mutableState.value = try {
            val stored = if (!file.exists() && !File(file.path + ".bak").exists()) null else {
                atomicFile.openRead().use { input ->
                    json.decodeFromString<StoredRegions>(input.bufferedReader(Charsets.UTF_8).readText())
                }
            }
            if (stored != null && stored.version != 1) throw IOException(BackendText.regionCacheVersionUnsupported)
            val servers = stored?.servers.orEmpty().mapNotNull { (key, value) ->
                val server = SourceStatus.normalizeBaseUrl(key) ?: return@mapNotNull null
                server to AppleRegionEntry(cleanStorefronts(value.storefronts), value.wrapperRegions?.let(::cleanCodes))
            }
            val devices = stored?.devices.orEmpty().mapNotNull { (key, value) ->
                val identity = key.takeIf { it.startsWith("device:") && it.removePrefix("device:").isNotBlank() }
                    ?: return@mapNotNull null
                identity to AppleRegionEntry(cleanStorefronts(value.storefronts), null)
            }
            AppleRegionsState(entries = servers.toMap() + devices.toMap(), loading = false)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            AppleRegionsState(loading = false, persistenceError = BackendText.regionCacheReadFailed)
        }
    }

    private fun persist() {
        try {
            val entries = mutableState.value.entries
            val stored = StoredRegions(
                version = 1,
                servers = entries.filterKeys { !it.startsWith("device:") }.mapValues { (_, entry) ->
                    StoredEntry(entry.storefronts, entry.wrapperRegions)
                },
                devices = entries.filterKeys { it.startsWith("device:") }.mapValues { (_, entry) ->
                    StoredEntry(entry.storefronts)
                },
            )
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

    private suspend fun <T> attempt(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Result.failure(error)
    }

    private fun cleanStorefronts(values: List<AppleStorefront>?): List<AppleStorefront>? = values
        ?.filter { validCode(it.id) }?.distinctBy { it.id }?.takeIf { it.isNotEmpty() }

    private fun cleanCodes(values: List<String>): List<String> = values.filter(::validCode).distinct()

    private fun validCode(value: String): Boolean = value.length == 2 && value.all { it in 'a'..'z' }

    @Serializable
    private data class StoredRegions(
        val version: Int,
        val servers: Map<String, StoredEntry> = emptyMap(),
        val devices: Map<String, StoredEntry> = emptyMap(),
    )

    @Serializable
    private data class StoredEntry(val storefronts: List<AppleStorefront>? = null, val wrapperRegions: List<String>? = null)
}
