package io.github.kid141252010.fantastic.fonts

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.AtomicFile
import io.github.kid141252010.fantastic.data.Prefs
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl

@Serializable
private data class FontInstallation(val version: String, val files: List<FontFileSpec>)

@Serializable
private data class FontIndex(
    val installed: Map<String, FontInstallation> = emptyMap(),
    val pending: Set<String> = emptySet(),
    val retryAt: Map<String, Long> = emptyMap(),
)

/** Application-owned public-resource downloads. No player, account client or foreground service. */
internal class FontRepository(private val context: Context, private val prefs: Prefs) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, _ ->
        _state.value = _state.value.copy(message = FontMessage(FontProblem.Io, "storage"))
    })
    private val root = File(context.noBackupFilesDir, "fonts")
    private val objects = File(root, "objects")
    private val staging = File(root, "staging")
    private val index = AtomicFile(File(root, "index.json"))
    private val catalogs = FontCatalogStore(context, root)
    private val diskLock = Mutex()
    private val transferPermit = Semaphore(1)
    private val initialized = CompletableDeferred<Unit>()
    private val _state = MutableStateFlow(FontState(preferences = prefs.fontPreferences))
    val state: StateFlow<FontState> = _state.asStateFlow()
    private val _snapshot = MutableStateFlow(FontSnapshot.System)
    val snapshot: StateFlow<FontSnapshot> = _snapshot.asStateFlow()
    private var catalog: FontCatalog? = null
    private val installed = linkedMapOf<String, FontInstallation>()
    private val pending = linkedSetOf<String>()
    private val paused = hashSetOf<String>()
    private val jobs = hashMapOf<String, Job>()
    private val http = ConcurrentHashMap<String, FontHttp>()
    private val permits = ConcurrentHashMap<String, Boolean>()
    private val retryAt = hashMapOf<String, Long>()
    private val leasedHashes = hashSetOf<String>()
    private val preparedFonts = HashMap<String, PingFangFont>()
    private var generation = 0L
    private var publication = 0L
    @Volatile private var foreground = false
    @Volatile private var online = false
    @Volatile private var metered = true
    @Volatile private var unmeteredOnly = prefs.fontPreferences.unmeteredOnly
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { scope.launch { networkChanged() } }
        override fun onLost(network: Network) { scope.launch { networkChanged() } }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) { scope.launch { networkChanged() } }
    }

    init {
        connectivity.registerDefaultNetworkCallback(callback)
        scope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) {
                    if (!objects.mkdirs() && !objects.isDirectory || !staging.mkdirs() && !staging.isDirectory) throw IOException("font-directory")
                    val source = catalogs.load()
                    val saved = try { Json.decodeFromString<FontIndex>(index.openRead().bufferedReader().use { it.readText() }) }
                        catch (_: IOException) { FontIndex() } catch (_: IllegalArgumentException) { FontIndex() }
                    val available = saved.installed.filterValues { record -> record.files.isNotEmpty() && record.files.all { spec ->
                        spec.sha256.matches(Regex("[a-f0-9]{64}")) && objectFile(spec).let { it.isFile && it.length() == spec.size }
                    } }
                    source to saved.copy(installed = available)
                }
                catalog = loaded.first
                installed.putAll(loaded.second.installed)
                pending.addAll(loaded.second.pending)
                paused.addAll(pending) // A new process never silently resumes a previously authorized large transfer.
                retryAt.putAll(loaded.second.retryAt)
                val states = catalog!!.packages.associate { pack ->
                    val record = installed[pack.id]
                    pack.id to FontPackageState(record?.version, record?.files?.sumOf { it.size } ?: 0,
                        totalBytes = pack.downloadBytes,
                        phase = when { !pack.supported -> FontPhase.Unsupported; pack.id in paused -> FontPhase.Paused; record != null -> FontPhase.Ready; else -> FontPhase.Idle },
                        updateAvailable = record != null && record.version != pack.version)
                }
                _state.value = _state.value.copy(initializing = false, catalog = catalog, packages = states)
                cleanObjects()
                publishSnapshot()
                refreshStorage()
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { _state.value = _state.value.copy(initializing = false, message = message(error, "initialize")) }
            finally { initialized.complete(Unit) }
            networkChanged()
        }
    }

    fun supportedPackages(): Set<String> = state.value.catalog?.packages?.filter { it.supported }?.mapTo(linkedSetOf()) { it.id }.orEmpty()

    fun missingDownloadBytes(ids: Set<String>): Long = state.value.catalog?.packages?.filter { it.id in ids && it.supported }
        ?.sumOf { if (state.value.packages[it.id]?.installedVersion == it.version) 0 else it.downloadBytes }.orZero()

    fun download(ids: Set<String>, allowMetered: Boolean = false, enableAfterDownload: Boolean = true) = command {
        val accepted = ids.intersect(supportedPackages())
        if (enableAfterDownload) {
            prefs.fontPreferences = prefs.fontPreferences.copy(mode = FontMode.Downloaded)
            updatePreferences()
        }
        for (id in accepted) {
            val pack = packageById(id) ?: continue
            if (installed[id]?.version == pack.version) continue
            pending.add(id); paused.remove(id); permits[id] = allowMetered
            schedule(id)
        }
        persist(); publishSnapshot()
    }

    fun setMode(mode: FontMode) = command {
        prefs.fontPreferences = prefs.fontPreferences.copy(mode = mode)
        updatePreferences(); persist(); publishSnapshot()
    }

    fun setRouteMode(mode: FontRouteMode, consent: Boolean = false) = command {
        prefs.fontPreferences = prefs.fontPreferences.copy(routeMode = mode,
            acceleratorConsent = prefs.fontPreferences.acceleratorConsent || consent)
        updatePreferences()
        for (id in pending.toList()) if (id !in paused && id !in jobs) schedule(id)
    }

    fun setUnmeteredOnly(value: Boolean) = command {
        prefs.fontPreferences = prefs.fontPreferences.copy(unmeteredOnly = value)
        updatePreferences(); networkChanged()
    }

    fun setPackageRoute(id: String, route: FontRoute?) = command {
        val pack = packageById(id) ?: return@command
        if (route != null && route != FontRoute.Direct && !isGithub(pack)) return@command
        if (route != null && route != FontRoute.Direct && !prefs.fontPreferences.acceleratorConsent) {
            update(id) { it.copy(message = FontMessage(FontProblem.AcceleratorConsent)) }; return@command
        }
        stop(id)
        val routes = prefs.fontPreferences.routes.toMutableMap()
        if (route == null) routes.remove(id) else routes[id] = route
        prefs.fontPreferences = prefs.fontPreferences.copy(routes = routes)
        updatePreferences()
        if (id in pending) {
            paused.add(id)
            update(id) { it.copy(phase = FontPhase.Paused, route = route, bytesPerSecond = 0, message = null) }
        }
        persist()
    }

    fun pause(id: String) = command {
        paused.add(id); stop(id)
        update(id) { it.copy(phase = FontPhase.Paused, bytesPerSecond = 0) }; persist(); refreshStorage()
    }

    fun resume(id: String, allowMetered: Boolean = false) = command {
        pending.add(id); paused.remove(id); permits[id] = allowMetered
        schedule(id); persist()
    }

    fun cancel(id: String) = command {
        pending.remove(id); paused.remove(id); permits.remove(id); stop(id)
        update(id) { it.copy(phase = if (installed[id] == null) FontPhase.Idle else FontPhase.Ready, bytesPerSecond = 0, message = null) }
        persist(); refreshStorage()
    }

    fun delete(id: String) = command {
        pending.remove(id); paused.remove(id); stop(id)
        installed.remove(id)
        update(id) { it.copy(installedVersion = null, installedBytes = 0, downloadedBytes = 0, phase = FontPhase.Idle, updateAvailable = false, message = null) }
        persist(); publishSnapshot(); cleanObjects(); refreshStorage()
    }

    fun cleanIncomplete() = command {
        for (id in pending.toList()) { stop(id); paused.add(id); update(id) { it.copy(phase = FontPhase.Paused, downloadedBytes = 0) } }
        transferPermit.withPermit { withContext(Dispatchers.IO) { staging.listFiles()?.forEach { it.delete() } } }
        persist(); refreshStorage()
    }

    fun cleanOldVersions() = command { cleanObjects(); refreshStorage() }

    fun foregroundChanged(visible: Boolean) {
        foreground = visible
        command { networkChanged() }
    }

    fun onAppLanguageChanged() = command { publishSnapshot() }

    private suspend fun networkChanged() {
        val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        online = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        metered = connectivity.isActiveNetworkMetered
        for (id in pending.toList()) {
            if (id in paused) continue
            val blocked = policy(id)
            if (blocked != null) {
                stop(id)
                update(id) { it.copy(phase = if (blocked.problem == FontProblem.Background) FontPhase.Paused else FontPhase.WaitingNetwork,
                    bytesPerSecond = 0, message = blocked) }
            } else schedule(id)
        }
    }

    private fun policy(id: String): FontMessage? = when {
        !foreground -> FontMessage(FontProblem.Background, "network")
        !online -> FontMessage(FontProblem.Offline, "network")
        metered && unmeteredOnly && permits[id] != true -> FontMessage(FontProblem.Metered, "network")
        else -> null
    }

    private fun schedule(id: String) {
        if (id in jobs || id in paused || id !in pending) return
        val pack = packageById(id) ?: return
        if (!pack.supported) return
        val blocked = policy(id)
        if (blocked != null) {
            update(id) { it.copy(phase = FontPhase.WaitingNetwork, message = blocked) }; return
        }
        val retry = retryAt[id] ?: 0
        if (retry > System.currentTimeMillis()) {
            update(id) { it.copy(phase = FontPhase.Failed, message = FontMessage(FontProblem.RateLimited, retryAfterSeconds = (retry - System.currentTimeMillis()) / 1000 + 1)) }; return
        }
        update(id) { it.copy(phase = FontPhase.Queued, message = null) }
        val job = scope.launch {
            val ownJob = currentCoroutineContext()[Job]
            try {
                transferPermit.withPermit {
                    val routes = routes(pack)
                    if (routes.isEmpty()) throw FontFailure(FontMessage(FontProblem.AcceleratorConsent, "route"))
                    var routeError: Exception? = null
                    for ((routeIndex, route) in routes.withIndex()) {
                        currentCoroutineContext().ensureActive()
                        if (route != FontRoute.Direct && !prefs.fontPreferences.acceleratorConsent) throw FontFailure(FontMessage(FontProblem.AcceleratorConsent, "route"))
                        if (routeIndex > 0 && metered && state.value.packages[id]?.downloadedBytes.orZero() > 0) {
                            permits[id] = false
                            throw FontFailure(FontMessage(FontProblem.Metered, "restart-route"))
                        }
                        val connection = FontHttp()
                        http[id] = connection
                        update(id) { it.copy(phase = FontPhase.Downloading, route = route, downloadedBytes = 0, bytesPerSecond = 0, message = null) }
                        try {
                            var completed = 0L
                            for (spec in pack.files) {
                                val prefix = completed
                                val transfer = FontTransfer(staging, objects, connection, { policy(id) }, verifying = {
                                    scope.launch { if (jobs[id] === ownJob) update(id) { it.copy(phase = FontPhase.Verifying, bytesPerSecond = 0) } }
                                }) { bytes, speed ->
                                    scope.launch {
                                        if (jobs[id] === ownJob && state.value.packages[id]?.route == route && state.value.packages[id]?.phase == FontPhase.Downloading) {
                                            update(id) { it.copy(downloadedBytes = prefix + bytes, bytesPerSecond = speed) }
                                        }
                                    }
                                }
                                withContext(Dispatchers.IO) {
                                    val free = android.os.StatFs(root.path).availableBytes
                                    val remaining = spec.size - File(staging, spec.sha256 + ".part").length().coerceAtMost(spec.size)
                                    if (!objectFile(spec).isFile && free < remaining) throw FontFailure(FontMessage(FontProblem.Space, "space"))
                                    transfer.acquire(spec, route)
                                }
                                prepareFont(objectFile(spec), spec.sha256)
                                completed += spec.transport.size
                                update(id) { it.copy(downloadedBytes = completed, bytesPerSecond = 0) }
                            }
                            update(id) { it.copy(phase = FontPhase.Verifying) }
                            currentCoroutineContext().ensureActive()
                            installed[id] = FontInstallation(pack.version, pack.files)
                            pending.remove(id); paused.remove(id); retryAt.remove(id)
                            persist()
                            publishSnapshot()
                            update(id) { it.copy(installedVersion = pack.version, installedBytes = pack.installedBytes,
                                phase = FontPhase.Ready, downloadedBytes = pack.downloadBytes, updateAvailable = false, message = null) }
                            refreshStorage()
                            return@withPermit
                        } catch (error: CancellationException) { throw error }
                        catch (error: Exception) {
                            routeError = error
                            if (error is FontFailure && error.detail.problem in setOf(FontProblem.Metered, FontProblem.Offline, FontProblem.Background,
                                FontProblem.Space, FontProblem.RateLimited, FontProblem.InvalidFont)) throw error
                        } finally { http.remove(id, connection) }
                    }
                    throw routeError ?: FontFailure(FontMessage(FontProblem.Network, "download"))
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                val detail = message(error, "download")
                if (detail.problem == FontProblem.RateLimited) retryAt[id] = System.currentTimeMillis() + detail.retryAfterSeconds * 1000
                update(id) { it.copy(phase = if (detail.problem in setOf(FontProblem.Offline, FontProblem.Metered)) FontPhase.WaitingNetwork else FontPhase.Failed,
                    bytesPerSecond = 0, message = detail) }
                persist(); refreshStorage()
            } finally {
                if (jobs[id] === ownJob) jobs.remove(id)
            }
        }
        jobs[id] = job
    }

    private fun stop(id: String) { http.remove(id)?.cancel(); jobs.remove(id)?.cancel() }

    private fun routes(pack: FontPackage): List<FontRoute> {
        if (!isGithub(pack)) return listOf(FontRoute.Direct)
        prefs.fontPreferences.routes[pack.id]?.let { return listOf(it) }
        return when (prefs.fontPreferences.routeMode) {
            FontRouteMode.Automatic -> listOf(FontRoute.Direct, FontRoute.GhProxy, FontRoute.GhFast)
            FontRouteMode.Direct -> listOf(FontRoute.Direct)
            FontRouteMode.Accelerated -> listOf(FontRoute.GhProxy, FontRoute.GhFast)
        }
    }

    fun checkUpdates() = command {
        if (state.value.checkingUpdates) return@command
        val notBefore = retryAt["catalog"] ?: 0L
        if (notBefore > System.currentTimeMillis()) {
            _state.value = state.value.copy(message = FontMessage(FontProblem.RateLimited,
                retryAfterSeconds = (notBefore - System.currentTimeMillis()) / 1000 + 1))
            return@command
        }
        _state.value = state.value.copy(checkingUpdates = true, message = null)
        try {
            var failure: Exception? = null
            val routes = when (prefs.fontPreferences.routeMode) {
                FontRouteMode.Direct -> listOf(FontRoute.Direct)
                FontRouteMode.Automatic -> listOf(FontRoute.Direct, FontRoute.GhProxy, FontRoute.GhFast)
                FontRouteMode.Accelerated -> listOf(FontRoute.GhProxy, FontRoute.GhFast)
            }
            for (route in routes) {
                if (route != FontRoute.Direct && !prefs.fontPreferences.acceleratorConsent) throw FontFailure(FontMessage(FontProblem.AcceleratorConsent, "catalog"))
                try {
                    val response = withContext(Dispatchers.IO) {
                        val client = FontHttp()
                        val bytes = client.small(FontCatalogStore.URL, route, FontCatalogStore.MAX_BYTES)
                        val sig = client.small(FontCatalogStore.SIGNATURE_URL, route, 4096)
                        Triple(catalogs.verify(bytes, sig), bytes, sig)
                    }
                    if (response.first.version < catalog!!.version) throw FontFailure(FontMessage(FontProblem.CatalogVersion, "rollback"))
                    if (response.first.version == catalog!!.version) {
                        _state.value = state.value.copy(message = FontMessage(FontProblem.CatalogUnchanged)); break
                    }
                    withContext(Dispatchers.IO) { catalogs.save(response.second, response.third) }
                    for (id in jobs.keys.toList()) { stop(id); paused.add(id); update(id) { it.copy(phase = FontPhase.Paused) } }
                    catalog = response.first
                    _state.value = state.value.copy(catalog = catalog, packages = catalog!!.packages.associate { pack ->
                        pack.id to (state.value.packages[pack.id] ?: FontPackageState()).copy(totalBytes = pack.downloadBytes,
                            updateAvailable = installed[pack.id]?.let { it.version != pack.version } ?: false)
                    }, message = FontMessage(FontProblem.CatalogUpdated))
                    break
                } catch (error: CancellationException) { throw error }
                catch (error: Exception) { failure = error; if (error is FontFailure && error.detail.problem == FontProblem.RateLimited) throw error; continue }
            }
            if (state.value.message == null && failure != null) throw failure
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            val detail = message(error, "catalog")
            if (detail.problem == FontProblem.RateLimited) {
                retryAt["catalog"] = System.currentTimeMillis() + detail.retryAfterSeconds * 1000
                persist()
            }
            _state.value = state.value.copy(message = detail)
        }
        finally { _state.value = state.value.copy(checkingUpdates = false) }
    }

    fun importFile(uri: Uri) = command {
        try {
            transferPermit.withPermit {
                val pack = catalog?.packages?.singleOrNull()?.takeIf { it.supported }
                    ?: throw FontFailure(FontMessage(FontProblem.ImportUnknown, "import"))
                val spec = pack.files.single()
                val temporary = File(staging, "import.tmp")
                try {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            var size = 0L
                            val digest = java.security.MessageDigest.getInstance("SHA-256")
                            temporary.outputStream().use { output ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val count = input.read(buffer); if (count < 0) break
                                    size += count
                                    if (size > spec.size) throw FontFailure(FontMessage(FontProblem.ImportUnknown, "import-size"))
                                    if (android.os.StatFs(root.path).availableBytes < count) throw FontFailure(FontMessage(FontProblem.Space, "import"))
                                    digest.update(buffer, 0, count); output.write(buffer, 0, count)
                                }
                                output.fd.sync()
                            }
                            val hash = digest.digest().joinToString("") { "%02x".format(it) }
                            if (size != spec.size || hash != spec.sha256) throw FontFailure(FontMessage(FontProblem.ImportUnknown, "import-hash"))
                        } ?: throw FontFailure(FontMessage(FontProblem.Io, "import"))
                        FontTransfer.install(temporary, spec, objects)
                    }
                    prepareFont(objectFile(spec), spec.sha256)
                    installed[pack.id] = FontInstallation(pack.version, pack.files)
                    pending.remove(pack.id); paused.remove(pack.id)
                    update(pack.id) { it.copy(installedVersion = pack.version, installedBytes = spec.size,
                        phase = FontPhase.Ready, downloadedBytes = spec.size, updateAvailable = false, message = null) }
                    persist(); publishSnapshot(); refreshStorage()
                    _state.value = state.value.copy(message = null)
                } finally { withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { temporary.delete() } }
            }
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) { _state.value = state.value.copy(message = message(error, "import")) }
    }

    fun diagnostics(): String = buildString {
        appendLine("font-catalog=${state.value.catalog?.version ?: 0}; mode=${state.value.preferences.mode}")
        appendLine("active=${state.value.activePackages.sorted().joinToString()}; unmeteredOnly=${state.value.preferences.unmeteredOnly}")
        state.value.packages.toSortedMap().forEach { (id, value) ->
            appendLine("$id: installed=${value.installedVersion ?: "none"}; phase=${value.phase}; route=${value.route}; bytes=${value.downloadedBytes}/${value.totalBytes}; error=${value.message?.problem}; host=${value.message?.host.orEmpty()}; http=${value.message?.httpCode ?: 0}")
        }
    }

    private suspend fun publishSnapshot() {
        val serial = ++publication
        val enabled = prefs.fontPreferences.mode == FontMode.Downloaded && installed.containsKey("pingfang")
        val chosen = if (enabled) installed.filterKeys { packageById(it)?.supported == true } else emptyMap()
        val files = chosen.values.flatMap { it.files }.associate { it.id to InstalledFont(it, objectFile(it)) }
        if (_snapshot.value.files.mapValues { it.value.spec.sha256 } == files.mapValues { it.value.spec.sha256 }) return
        try {
            val resolver = files.values.singleOrNull()?.let { prepareFont(it.file, it.spec.sha256) }
            if (serial != publication) return
            val next = FontSnapshot(++generation, files, chosen.keys.toSet(), resolver)
            leasedHashes.addAll(files.values.map { it.spec.sha256 })
            _snapshot.value = next
            _state.value = state.value.copy(activePackages = next.packages)
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) { _state.value = state.value.copy(message = message(error, "activate")) }
    }

    private suspend fun prepareFont(file: File, hash: String): PingFangFont {
        preparedFonts[hash]?.let { return it }
        val font = withContext(Dispatchers.IO) {
            try { PingFangFont(file) }
            catch (_: IOException) { throw FontFailure(FontMessage(FontProblem.InvalidFont, "font-build")) }
            catch (_: RuntimeException) { throw FontFailure(FontMessage(FontProblem.InvalidFont, "font-build")) }
        }
        preparedFonts[hash] = font
        leasedHashes.add(hash)
        return font
    }

    private suspend fun persist() {
        val value = FontIndex(installed.toMap(), pending.toSet(), retryAt.toMap())
        diskLock.withLock { withContext(Dispatchers.IO) { FontTransfer.writeAtomic(index, Json.encodeToString(value).toByteArray()) } }
    }

    private suspend fun cleanObjects() {
        val keep = installed.values.flatMap { it.files }.mapTo(hashSetOf()) { it.sha256 } +
            pending.flatMap { packageById(it)?.files.orEmpty() }.map { it.sha256 } + leasedHashes
        withContext(Dispatchers.IO) { objects.listFiles()?.filter { it.name.removeSuffix(".font") !in keep }?.forEach { it.delete() } }
    }

    private suspend fun refreshStorage() {
        val live = installed.values.flatMap { it.files }.mapTo(hashSetOf()) { it.sha256 }
        val usage = withContext(Dispatchers.IO) {
            (staging.listFiles()?.sumOf { it.length() } ?: 0L) to
                (objects.listFiles()?.filter { it.name.removeSuffix(".font") !in live }?.sumOf { it.length() } ?: 0L)
        }
        _state.value = state.value.copy(incompleteBytes = usage.first, pendingCleanupBytes = usage.second)
    }

    private fun updatePreferences() {
        unmeteredOnly = prefs.fontPreferences.unmeteredOnly
        _state.value = state.value.copy(preferences = prefs.fontPreferences)
    }
    private fun objectFile(spec: FontFileSpec) = File(objects, spec.sha256 + ".font")
    private fun packageById(id: String) = catalog?.packages?.firstOrNull { it.id == id }
    private fun isGithub(pack: FontPackage) = pack.files.all { it.transport.url.toHttpUrl().host == "github.com" }
    private fun update(id: String, transform: (FontPackageState) -> FontPackageState) {
        val value = state.value.packages[id] ?: return
        _state.value = state.value.copy(packages = state.value.packages + (id to transform(value)))
    }
    private fun command(action: suspend () -> Unit) {
        scope.launch {
            initialized.await()
            try { action() }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) { _state.value = state.value.copy(message = message(error, "storage")) }
        }
    }
    private fun message(error: Exception, stage: String) = (error as? FontFailure)?.detail ?: FontMessage(if (error is IOException && stage !in setOf("storage", "import", "initialize")) FontProblem.Network else FontProblem.Io, stage)
    private fun Long?.orZero() = this ?: 0L
}
