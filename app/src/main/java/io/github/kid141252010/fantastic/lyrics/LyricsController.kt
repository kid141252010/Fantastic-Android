package io.github.kid141252010.fantastic.lyrics

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.kid141252010.fantastic.data.AppleCatalogApi
import io.github.kid141252010.fantastic.data.AppleLyricsOptions
import io.github.kid141252010.fantastic.data.FantasticApi
import io.github.kid141252010.fantastic.data.NeteaseApi
import io.github.kid141252010.fantastic.data.NeteaseLyrics
import io.github.kid141252010.fantastic.data.Prefs
import io.github.kid141252010.fantastic.data.QqLyricsDocument
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.playback.PlaybackCacheKey
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.data.BackendText
import io.github.kid141252010.fantastic.playback.PlayerConnection
import io.github.kid141252010.fantastic.playback.PlayerState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** Preload the lyric document on track change; only an attached surface receives clock updates. */
class LyricsController(
    context: Context,
    private val api: FantasticApi,
    private val apple: AppleCatalogApi,
    private val netease: NeteaseApi,
    private val player: PlayerConnection,
    private val prefs: Prefs,
) {
    enum class Status {
        None, Loading, Ready, Missing, Failed;
        val label: String get() = when (this) {
            None -> BackendText.lyricsStatusNone
            Loading -> BackendText.lyricsStatusLoading
            Ready -> BackendText.lyricsStatusReady
            Missing -> BackendText.lyricsStatusMissing
            Failed -> BackendText.lyricsStatusFailed
        }
    }
    private enum class Stage {
        Request, Parse;
        val label: String get() = when (this) {
            Request -> BackendText.lyricStageRequest
            Parse -> BackendText.lyricStageParse
        }
    }

    private val scope = MainScope()
    private val parser = LyricParser()
    private val cache = LyricsCache(context)
    private val qqJson = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val _status = MutableStateFlow(Status.None)
    val status = _status.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()
    private val _diag = MutableStateFlow("")
    val diag = _diag.asStateFlow()
    internal data class Annotations(val translation: Boolean = false, val pronunciation: Boolean = false)
    private val _annotations = MutableStateFlow(Annotations())
    internal val annotations = _annotations.asStateFlow()
    private val _currentLyricMediaId = MutableStateFlow<String?>(null)
    internal val currentLyricMediaId = _currentLyricMediaId.asStateFlow()
    private var loadJob: Job? = null
    private var loadedMediaId: String? = null
    private var loadedCountry: String? = null
    private var pendingAppleRefreshId: String? = null
    private var syncJob: Job? = null
    private var lastSeekGeneration = -1
    private var currentSong: LyricSong? = null
    private var surface: NativeLyricsView? = null
    internal val attachedView get() = surface
    private var translation = true
    private var pronunciation = false

    internal fun createView(context: Context): NativeLyricsView = NativeLyricsView(context).apply {
        onSeek = player::seekLyric
        setSong(currentSong)
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                surface = this@apply
                setSong(currentSong)
                showAnnotations(translation = this@LyricsController.translation, pronunciation = this@LyricsController.pronunciation)
                lastSeekGeneration = -1
                syncJob?.cancel()
                syncJob = null
                val lifecycle = v.findViewTreeLifecycleOwner()?.lifecycle ?: return
                syncJob = scope.launch {
                    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        while (isActive) {
                            sync()
                            delay(if (player.state.value.mediaId?.startsWith("apple:") == true) 100L else 500L)
                        }
                    }
                }
            }

            override fun onViewDetachedFromWindow(v: View) {
                if (surface != v) return
                syncJob?.cancel()
                syncJob = null
                surface = null
            }
        })
    }

    fun showAnnotations(translation: Boolean, pronunciation: Boolean) {
        this.translation = translation
        this.pronunciation = pronunciation
        surface?.showAnnotations(translation, pronunciation)
    }

    init {
        scope.launch {
            var first = true
            var lastPlaying = false
            var lastGeneration = -1
            player.state.collect { state ->
                reconcileLoad(state)
                if (first || state.isPlaying != lastPlaying || state.seekGeneration != lastGeneration) {
                    first = false
                    lastPlaying = state.isPlaying
                    lastGeneration = state.seekGeneration
                    sync()
                }
            }
        }
    }

    internal fun onAppleLyricsOptionsChanged() {
        val state = player.state.value
        val id = state.mediaId ?: return
        if (!id.startsWith("apple:") || id.length == "apple:".length) return
        pendingAppleRefreshId = id
        reconcileLoad(state)
    }

    private var loadedOccurrence = -1
    private var loadedRepeatGeneration = 0

    private fun reconcileLoad(state: PlayerState) {
        val mediaId = state.mediaId
        if (pendingAppleRefreshId != mediaId) pendingAppleRefreshId = null
        val refresh = pendingAppleRefreshId != null
        val country = if (mediaId?.startsWith("apple:") == true)
            state.currentTrack?.country.normalizedAppleCountry() ?: prefs.storefront.normalizedAppleCountry() else null
        if (loadedMediaId == mediaId && loadedOccurrence == state.trackOccurrence && loadedCountry == country &&
            loadedRepeatGeneration == state.repeatGeneration && !(refresh && state.isPlaying)) return
        loadedMediaId = mediaId
        loadedOccurrence = state.trackOccurrence
        loadedCountry = country
        loadedRepeatGeneration = state.repeatGeneration
        pendingAppleRefreshId = null
        load(mediaId, officialOnly = refresh, country = country)
    }

    private class LyricRequest(
        val result: Result<String?>,
        val startedAt: Long,
        val finishedAt: Long,
        val qq: QqLyricsDocument? = null,
    )
    private suspend fun requestLyrics(source: String, id: String, options: AppleLyricsOptions): LyricRequest {
        val startedAt = SystemClock.elapsedRealtime()
        var qq: QqLyricsDocument? = null
        val result: Result<String?> = try {
            Result.success(when (source) {
                "amll" -> apple.amllSongTtml(id)
                "apple" -> apple.songTtml(id, options)
                "ncm" -> Json.encodeToString(NeteaseLyrics.serializer(), netease.lyrics(id))
                else -> api.qqLyrics(id).also { qq = it }.payload
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        return LyricRequest(result, startedAt, SystemClock.elapsedRealtime(), qq)
    }


    private fun load(mediaId: String?, officialOnly: Boolean, country: String?) {
        val occurrence = loadedOccurrence
        loadJob?.cancel()
        _currentLyricMediaId.value = mediaId
        currentSong = null
        _annotations.value = Annotations()
        surface?.setSong(null)
        _error.value = null
        val parts = mediaId?.split(':', limit = 2)
        val kind = parts?.firstOrNull()
        val id = parts?.getOrNull(1)
        if (kind !in setOf("qq", "apple", "ncm") || id.isNullOrEmpty()) {
            _status.value = Status.None
            return
        }
        val options = if (kind == "apple") prefs.appleLyricsOptions else AppleLyricsOptions.DEFAULT
        val preferAmll = kind == "apple" && !officialOnly && options == AppleLyricsOptions.DEFAULT
        val cacheKey = lyricCacheKey(kind!!, id, options, preferAmll, country)
        _status.value = Status.Loading
        loadJob = scope.launch {
            val loadStartedAt = SystemClock.elapsedRealtime()
            var cachePublished = false
            val cached = cacheKey?.let { cache.find(it) }
            if (!isActive || !isCurrent(mediaId, occurrence, country)) return@launch
            if (cached != null && cacheKey == lyricCacheKey(kind, id, options, preferAmll, country)) {
                publishSong(cached.song)
                cachePublished = true
                note(mediaId, BackendText.lyricCacheHit(cached.source, cached.song.lines.size))
            }
            var requestStartedAt = loadStartedAt
            var requestFinishedAt = requestStartedAt
            var parseStartedAt = loadStartedAt
            var stage = Stage.Request
            var source = if (preferAmll) "amll" else kind!!
            var fallback = ""
            val optionsNote = if (kind == "apple") " language=${options.language} script=${options.script}" else ""
            if (preferAmll && isCurrent(mediaId, occurrence, country)) note(mediaId, BackendText.lyricParallelRequest(optionsNote))
            val amllRequest = if (preferAmll) async { requestLyrics("amll", id, options) } else null
            val officialRequest = if (preferAmll) async { requestLyrics("apple", id, options) } else null
            try {
                var payload: String?
                var song: LyricSong?
                var parseElapsedMs: Long
                while (true) {
                    requestStartedAt = SystemClock.elapsedRealtime()
                    requestFinishedAt = requestStartedAt
                    stage = Stage.Request
                    parseElapsedMs = 0L
                    val directOptions = if (source == "apple" && officialRequest == null) optionsNote else ""
                    if (isCurrent(mediaId, occurrence, country)) note(mediaId, BackendText.lyricRequest(source, directOptions, fallback))
                    try {
                        val response = when (source) {
                            "amll" -> amllRequest!!.await()
                            "apple" -> officialRequest?.await() ?: requestLyrics(source, id, options)
                            else -> requestLyrics(source, id, options)
                        }
                        requestStartedAt = response.startedAt
                        requestFinishedAt = response.finishedAt
                        payload = response.result.getOrThrow()
                        val qqDocument = response.qq
                        stage = Stage.Parse
                        if (payload != null && isCurrent(mediaId, occurrence, country)) note(mediaId,
                            BackendText.lyricParseTiming(source, requestFinishedAt - requestStartedAt, fallback))
                        parseStartedAt = SystemClock.elapsedRealtime()
                        song = payload?.let {
                            when {
                                source == "apple" -> parser.parse("apple", it, language = options.language)
                                source == "qq" && qqDocument != null -> parseQqLyrics(qqDocument)
                                else -> parser.parse(kind!!, it)
                            }
                        }
                        if (!isCurrent(mediaId, occurrence, country)) return@launch
                        if (source != "amll" || song != null) break
                        fallback = BackendText.lyricAmllFallbackMissing
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (source != "amll") throw e
                        if (stage == Stage.Parse) parseElapsedMs = SystemClock.elapsedRealtime() - parseStartedAt
                        fallback = BackendText.lyricAmllFallbackError(stage.label, (e.message ?: e.javaClass.simpleName).take(320))
                    }
                    val requestElapsedMs = requestFinishedAt - requestStartedAt
                    if (isCurrent(mediaId, occurrence, country)) note(mediaId, BackendText.lyricTiming(stage.label,
                        requestElapsedMs, parseElapsedMs, fallback))
                    source = "apple"
                }
                if (!isActive || !isCurrent(mediaId, occurrence, country)) return@launch
                if (song == null) {
                    if (cachePublished) {
                        _status.value = Status.Ready
                        if (isCurrent(mediaId, occurrence, country)) note(mediaId, BackendText.lyricCacheNoResult(source))
                    } else {
                        publishSong(null)
                        if (isCurrent(mediaId, occurrence, country)) note(mediaId, BackendText.lyricNoResult(source))
                    }
                } else {
                    if (song != currentSong) publishSong(song) else _status.value = Status.Ready
                    if (isCurrent(mediaId, occurrence, country)) note(mediaId, BackendText.lyricSuccess(source,
                        requestFinishedAt - requestStartedAt, parseElapsedMs, SystemClock.elapsedRealtime() - loadStartedAt,
                        song.lines.size, payload?.length ?: 0, fallback))
                    if (cacheKey != null && cacheKey == lyricCacheKey(kind, id, options, preferAmll, country) &&
                        isCurrent(mediaId, occurrence, country)) {
                        val complete = CachedLyrics(source, song)
                        cache.store(cacheKey, complete)
                    }
                }
            } catch (e: TimeoutCancellationException) {
                if (!isActive || !isCurrent(mediaId, occurrence, country)) return@launch
                if (cachePublished) {
                    _status.value = Status.Ready
                    if (isCurrent(mediaId, occurrence, country)) note(mediaId, BackendText.lyricParseTimeoutCache(source))
                } else {
                    val failedAt = SystemClock.elapsedRealtime()
                    fail(mediaId, BackendText.lyricParseTimeout, BackendText.lyricTimeoutDetails(source,
                        requestFinishedAt - requestStartedAt, failedAt - parseStartedAt, failedAt - loadStartedAt, fallback))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isActive || !isCurrent(mediaId, occurrence, country)) return@launch
                if (cachePublished) {
                    _status.value = Status.Ready
                    if (isCurrent(mediaId, occurrence, country)) note(mediaId,
                        BackendText.lyricNetworkFailedCache(source, stage.label, e.message ?: e.javaClass.simpleName))
                } else {
                    val failedAt = SystemClock.elapsedRealtime()
                    val message = BackendText.lyricLoadFailed(stage.label, e.message ?: e.javaClass.simpleName)
                    val timing = if (stage == Stage.Request) BackendText.lyricRequestTiming(requestFinishedAt - requestStartedAt)
                        else BackendText.lyricParseTimingOnly(requestFinishedAt - requestStartedAt, failedAt - parseStartedAt)
                    fail(mediaId, message, BackendText.lyricFailureDetails(source, stage.label, timing,
                        failedAt - loadStartedAt, fallback, message))
                }
            } finally {
                amllRequest?.cancel()
                officialRequest?.cancel()
            }
        }
    }

    private fun lyricCacheKey(kind: String, id: String, options: AppleLyricsOptions, preferAmll: Boolean, country: String?): String? {
        val source = Source.entries.firstOrNull { it.mediaPrefix == kind } ?: return null
        val key = PlaybackCacheKey.from(prefs.baseUrl, country.orEmpty(), source, id) ?: return null
        return "${key.server}\u0000${key.storefront}\u0000$kind\u0000$id\u0000${options.language}\u0000${options.script}\u0000$preferAmll"
    }

    private fun isCurrent(mediaId: String?, occurrence: Int, country: String?): Boolean {
        val state = player.state.value
        val currentCountry = if (mediaId?.startsWith("apple:") == true)
            state.currentTrack?.country.normalizedAppleCountry() ?: prefs.storefront.normalizedAppleCountry() else null
        return loadedMediaId == mediaId && loadedOccurrence == occurrence && loadedCountry == country &&
            state.mediaId == mediaId && state.trackOccurrence == occurrence &&
            state.repeatGeneration == loadedRepeatGeneration && currentCountry == country
    }

    private fun publishSong(song: LyricSong?) {
        currentSong = song
        if (song != null) {
            var translated = false
            var pronounced = false
            for (line in song.lines) {
                val main = line.main
                val backing = line.background
                translated = translated || main.hasTranslation() || backing.hasTranslation()
                pronounced = pronounced || main.hasPronunciation() || backing.hasPronunciation()
                if (translated && pronounced) break
            }
            _annotations.value = Annotations(translated, pronounced)
        }
        surface?.setSong(song)
        lastSeekGeneration = -1
        sync()
        _status.value = if (song == null) Status.Missing else Status.Ready
    }

    private suspend fun parseQqLyrics(document: QqLyricsDocument): LyricSong? {
        val root = try {
            qqJson.parseToJsonElement(document.payload) as? JsonObject
        } catch (_: Exception) {
            null
        }
        val candidates = root?.get("candidates") as? JsonArray
        val validCandidates = candidates?.filter(::isValidQqCandidate)
        val rawRoma = root?.get("rawRoma")?.let(::isTrueJsonBoolean) == true
        val rawTrans = root?.get("rawTrans")?.let(::isTrueJsonBoolean) == true
        val qrcCandidates = validCandidates?.filter { qqCandidateSource(it) == "qrc" }.orEmpty()
        if (root == null || validCandidates == null || (!rawRoma && !rawTrans) || qrcCandidates.isEmpty()) {
            return parser.parse("qq", document.payload)
        }

        val amllCandidates = validCandidates.filter { qqCandidateSource(it) == "amll" }
        if (amllCandidates.isNotEmpty()) {
            val amllSong = tryParseQqSummary(root, amllCandidates)
            if (amllSong != null) return amllSong
        }

        val annotations = api.qqQrcAnnotations(document, rawRoma, rawTrans)
        val enriched = root.toMutableMap()
        enriched.putAll(annotations)
        return parser.parse("qq", payload = JsonObject(enriched))
    }

    private suspend fun tryParseQqSummary(root: JsonObject, candidates: List<JsonElement>): LyricSong? {
        val payload = JsonObject(root.toMutableMap().apply { put("candidates", JsonArray(candidates)) })
        return try {
            parser.parse("qq", payload = payload)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun isValidQqCandidate(element: JsonElement): Boolean {
        val candidate = element as? JsonObject ?: return false
        return qqCandidateSource(candidate) != null && !qqCandidateText(candidate).isNullOrBlank()
    }

    private fun qqCandidateSource(element: JsonElement): String? =
        (element as? JsonObject)?.get("source")?.let(::qqString)

    private fun qqCandidateText(element: JsonObject): String? = element["text"]?.let(::qqString)

    private fun qqString(element: JsonElement): String? =
        (element as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun isTrueJsonBoolean(element: JsonElement): Boolean {
        val primitive = element as? JsonPrimitive ?: return false
        return !primitive.isString && primitive.booleanOrNull == true
    }

    private fun sync() {
        val view = surface ?: return
        val state = player.state.value
        val seek = state.seekGeneration != lastSeekGeneration
        lastSeekGeneration = state.seekGeneration
        view.sync(player.position(), state.isPlaying, seek, followOutput = state.mediaId?.startsWith("apple:") == true)
    }

    private fun fail(id: String?, message: String, diagnostics: String = message) {
        _error.value = message
        _status.value = Status.Failed
        note(id, diagnostics)
    }

    private fun LyricVoice.hasTranslation() = translation.isNotBlank() && !translation.equals(text, ignoreCase = true)
    private fun LyricVoice.hasPronunciation() = pronunciation.isNotBlank() || tokens.any { token ->
        token.pronunciation.isNotBlank() || token.ruby.any { it.text.isNotBlank() }
    }

    private fun note(id: String?, event: String) {
        val diagnostic = BackendText.lyricDiagnostic(id ?: "-", _status.value.label, event)
        _diag.value = diagnostic
        Log.d("FantasticLyrics", diagnostic)
    }
}
