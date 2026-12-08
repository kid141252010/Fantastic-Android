package io.github.kid141252010.fantastic.lyrics

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.kid141252010.fantastic.BuildConfig
import io.github.kid141252010.fantastic.data.AppleCatalogHttpException
import io.github.kid141252010.fantastic.data.AppleCatalogApi
import io.github.kid141252010.fantastic.data.AppleLyricsOptions
import io.github.kid141252010.fantastic.data.FantasticApi
import io.github.kid141252010.fantastic.data.NeteaseApi
import io.github.kid141252010.fantastic.data.NeteaseLyrics
import io.github.kid141252010.fantastic.data.Prefs
import io.github.kid141252010.fantastic.data.QqLyricsDocument
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.data.toTrack
import io.github.kid141252010.fantastic.playback.PlaybackCacheKey
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.data.BackendText
import io.github.kid141252010.fantastic.data.isValidAppleLyricsTag
import io.github.kid141252010.fantastic.localization.AppLanguages
import io.github.kid141252010.fantastic.playback.PlayerConnection
import io.github.kid141252010.fantastic.playback.PlayerState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.TimeoutCancellationException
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
import java.text.Normalizer
import java.util.Locale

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
    private val appContext = context.applicationContext
    private var appleOptions = AppleLyricsOptions(
        language = AppLanguages.effective(context).tag,
        script = prefs.appleLyricsScript,
    )
    private var loadGeneration = 0L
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
    private var displayedSong: LyricSong? = null
    private var surface: NativeLyricsView? = null
    internal val attachedView get() = surface
    private var translation = true
    private var pronunciation = false

    internal fun createView(context: Context): NativeLyricsView = NativeLyricsView(context).apply {
        onSeek = player::seekLyric
        setSong(visibleSong(currentSong))
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                surface = this@apply
                setSong(visibleSong(currentSong))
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

    internal fun onPinyinFilterChanged() {
        val song = currentSong ?: return
        if (visibleSong(song) == displayedSong) return
        publishSong(song)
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

    internal fun onAppleLyricsScriptChanged() {
        val script = prefs.appleLyricsScript
        if (script == appleOptions.script) return
        appleOptions = appleOptions.copy(script = script)
        requestAppleRefresh()
    }

    internal fun onAppLanguageChanged() {
        val language = AppLanguages.effective(appContext).tag
        if (language == appleOptions.language) return
        appleOptions = appleOptions.copy(language = language)
        requestAppleRefresh()
    }

    private fun requestAppleRefresh() {
        val state = player.state.value
        val id = state.mediaId ?: return
        if (!id.startsWith("apple:") || id.length == "apple:".length) return
        pendingAppleRefreshId = id
        loadGeneration++
        loadJob?.cancel()
        reconcileLoad(state)
    }

    private var loadedOccurrence = -1
    private var loadedRepeatGeneration = 0

    private fun reconcileLoad(state: PlayerState) {
        val mediaId = state.mediaId
        if (pendingAppleRefreshId != mediaId) {
            pendingAppleRefreshId = null
        }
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
        load(mediaId, country = country)
    }

    private class LyricRequest(
        val result: Result<String?>,
        val startedAt: Long,
        val finishedAt: Long,
        val qq: QqLyricsDocument? = null,
        val source: String,
    )
    private suspend fun requestLyrics(
        source: String,
        id: String,
        options: AppleLyricsOptions,
        matchingTrack: Track? = null,
        country: String? = null,
    ): LyricRequest {
        val startedAt = SystemClock.elapsedRealtime()
        var qq: QqLyricsDocument? = null
        var resolvedSource = source
        val result: Result<String?> = try {
            Result.success(when (source) {
                "community" -> {
                    val endpoint = apple.communityLyricsEndpoint()
                    resolvedSource = endpoint.source
                    apple.communitySongTtml(id, endpoint)
                }
                "1412" -> api.appleLyrics(id, options.language, options.script)
                "apple" -> apple.songTtml(id, options, storefront = country ?: prefs.storefront)
                "ncm" -> {
                    val lyricId = if (matchingTrack == null) id else matchLyrics(matchingTrack,
                        netease.search("${matchingTrack.title} ${matchingTrack.artist}").songs.asSequence().map { it.toTrack() })?.id
                    lyricId?.let { Json.encodeToString(NeteaseLyrics.serializer(), netease.lyrics(it)) }
                }
                "qq" -> {
                    val lyricId = if (matchingTrack == null) id else matchLyrics(matchingTrack,
                        api.qqSearch("${matchingTrack.title} ${matchingTrack.artist}").asSequence())?.id
                    lyricId?.let { api.qqLyrics(it).also { document -> qq = document }.payload }
                }
                else -> null
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        return LyricRequest(result, startedAt, SystemClock.elapsedRealtime(), qq, resolvedSource)
    }

    /** Provider IDs are not interchangeable; ambiguous recordings cannot supply Apple lyrics. */
    private fun matchLyrics(seed: Track, candidates: Sequence<Track>): Track? {
        fun normalized(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC).trim().lowercase(Locale.ROOT)
        val title = normalized(seed.title)
        val artist = normalized(seed.artist)
        val album = normalized(seed.album)
        if (title.isEmpty() || artist.isEmpty()) return null
        return candidates.filter {
            normalized(it.title) == title && normalized(it.artist) == artist &&
                (album.isEmpty() || normalized(it.album) == album)
        }.distinctBy { it.id }.singleOrNull()
    }

    private suspend fun requestCandidate(
        source: String,
        id: String,
        options: AppleLyricsOptions,
        matchingTrack: Track?,
        country: String?,
    ): ParsedLyrics? {
        if ((source == "qq" || source == "ncm") && matchingTrack == null) return null
        val response = requestLyrics(source, id, options, matchingTrack, country)
        val payload = response.result.getOrThrow()?.takeUnless { it.isBlank() } ?: return null
        val started = SystemClock.elapsedRealtime()
        val song = when (source) {
            "1412", "community", "apple" -> parser.parse("apple", payload, language = options.language)
            "qq" -> response.qq?.let { parseQqLyrics(it) }
            else -> parser.parse("ncm", payload)
        } ?: return null
        return ParsedLyrics(response.source, song, response.finishedAt - response.startedAt,
            SystemClock.elapsedRealtime() - started, payload.length)
    }

    private fun reportSourceResult(source: String, result: Int, error: Exception?) {
        if (!BuildConfig.DEBUG) return
        val sourceCode = when (source) { "1412" -> 1; "community" -> 2; "qq" -> 3; "ncm" -> 4; else -> 5 }
        val http = (error as? AppleCatalogHttpException)?.statusCode ?: 0
        Log.d("FantasticLyrics", "source=$sourceCode result=${if (http in 400..499) 5 else result} http=$http")
    }


    private fun load(mediaId: String?, country: String?) {
        val occurrence = loadedOccurrence
        val generation = ++loadGeneration
        val matchingTrack = player.state.value.currentTrack?.takeIf { it.source == Source.Apple && mediaId == "apple:${it.id}" }
        loadJob?.cancel()
        _currentLyricMediaId.value = mediaId
        currentSong = null
        displayedSong = null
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
        val options = if (kind == "apple") appleOptions else AppleLyricsOptions.DEFAULT
        val preferCommunity = kind == "apple"
        val cacheKey = lyricCacheKey(kind!!, id, options, preferCommunity, country)
        fun isCurrentLoad() = generation == loadGeneration && isCurrent(mediaId, occurrence, country) &&
            (kind != "apple" || options == appleOptions)
        _status.value = Status.Loading
        loadJob = scope.launch {
            val loadStartedAt = SystemClock.elapsedRealtime()
            var cachePublished = false
            val cached = cacheKey?.let { cache.find(it) }
            if (!isActive || !isCurrentLoad()) return@launch
            fun publishCached(value: CachedLyrics) {
                if (!isActive || !isCurrentLoad()) return
                publishSong(value.song)
                cachePublished = true
                note(mediaId, BackendText.lyricCacheHit(value.source, value.song.lines.size) +
                    if (kind == "apple") lyricLanguageNote(value.source, value.song, options) else "")
            }
            if (kind == "apple") {
                val sources = LyricsSourceLoader(
                    timeoutMs = api.client.callTimeoutMillis.toLong(),
                    request = { source -> requestCandidate(source, id, options, matchingTrack, country) },
                    report = ::reportSourceResult,
                )
                val resolved = sources.loadApple(cached, publishCached = ::publishCached, publishResolved = { value ->
                    if (isActive && isCurrentLoad()) {
                        if (value.song != currentSong) publishSong(value.song) else _status.value = Status.Ready
                        note(mediaId, BackendText.lyricSuccess(value.source, value.requestMs, value.parseMs,
                            SystemClock.elapsedRealtime() - loadStartedAt, value.song.lines.size, value.chars, "") +
                            lyricLanguageNote(value.source, value.song, options))
                        if (cacheKey != null && cacheKey == lyricCacheKey(kind, id, options, preferCommunity, country) && isCurrentLoad()) {
                            cache.store(cacheKey, CachedLyrics(value.source, value.song))
                        }
                    }
                }, isCurrent = ::isCurrentLoad)
                if (!isActive || !isCurrentLoad()) return@launch
                if (resolved == null && !cachePublished) {
                    publishSong(null)
                    note(mediaId, BackendText.lyricNoResult(kind))
                }
                return@launch
            }
            if (cached != null) publishCached(cached)
            var requestStartedAt = loadStartedAt
            var requestFinishedAt = requestStartedAt
            var parseStartedAt = loadStartedAt
            var stage = Stage.Request
            val source = kind!!
            try {
                if (isCurrentLoad()) note(mediaId, BackendText.lyricRequest(source, "", ""))
                val response = requestLyrics(source, id, options)
                requestStartedAt = response.startedAt
                requestFinishedAt = response.finishedAt
                val payload = response.result.getOrThrow()
                stage = Stage.Parse
                if (payload != null && isCurrentLoad()) note(mediaId,
                    BackendText.lyricParseTiming(source, requestFinishedAt - requestStartedAt, ""))
                parseStartedAt = SystemClock.elapsedRealtime()
                val song = payload?.let {
                    if (source == "qq" && response.qq != null) parseQqLyrics(response.qq) else parser.parse(source, it)
                }
                val parseElapsedMs = SystemClock.elapsedRealtime() - parseStartedAt
                if (!isActive || !isCurrentLoad()) return@launch
                if (song == null) {
                    if (cachePublished) {
                        _status.value = Status.Ready
                        if (isCurrentLoad()) note(mediaId, BackendText.lyricCacheNoResult(source))
                    } else {
                        publishSong(null)
                        if (isCurrentLoad()) note(mediaId, BackendText.lyricNoResult(source))
                    }
                } else {
                    if (song != currentSong) publishSong(song) else _status.value = Status.Ready
                    if (isCurrentLoad()) note(mediaId, BackendText.lyricSuccess(source,
                        requestFinishedAt - requestStartedAt, parseElapsedMs, SystemClock.elapsedRealtime() - loadStartedAt,
                        song.lines.size, payload?.length ?: 0, ""))
                    if (cacheKey != null && cacheKey == lyricCacheKey(kind, id, options, preferCommunity, country) &&
                        isCurrentLoad()) {
                        val complete = CachedLyrics(source, song)
                        cache.store(cacheKey, complete)
                    }
                }
            } catch (e: TimeoutCancellationException) {
                if (!isActive || !isCurrentLoad()) return@launch
                if (cachePublished) {
                    _status.value = Status.Ready
                    if (isCurrentLoad()) note(mediaId, BackendText.lyricParseTimeoutCache(source))
                } else {
                    val failedAt = SystemClock.elapsedRealtime()
                    fail(mediaId, BackendText.lyricParseTimeout, BackendText.lyricTimeoutDetails(source,
                        requestFinishedAt - requestStartedAt, failedAt - parseStartedAt, failedAt - loadStartedAt, ""))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isActive || !isCurrentLoad()) return@launch
                if (cachePublished) {
                    _status.value = Status.Ready
                    if (isCurrentLoad()) note(mediaId,
                        BackendText.lyricNetworkFailedCache(source, stage.label, e.message ?: e.javaClass.simpleName))
                } else {
                    val failedAt = SystemClock.elapsedRealtime()
                    val message = BackendText.lyricLoadFailed(stage.label, e.message ?: e.javaClass.simpleName)
                    val timing = if (stage == Stage.Request) BackendText.lyricRequestTiming(requestFinishedAt - requestStartedAt)
                        else BackendText.lyricParseTimingOnly(requestFinishedAt - requestStartedAt, failedAt - parseStartedAt)
                    fail(mediaId, message, BackendText.lyricFailureDetails(source, stage.label, timing,
                        failedAt - loadStartedAt, "", message))
                }
            }
        }
    }

    private fun lyricCacheKey(kind: String, id: String, options: AppleLyricsOptions, preferCommunity: Boolean, country: String?): String? {
        val source = Source.entries.firstOrNull { it.mediaPrefix == kind } ?: return null
        val key = PlaybackCacheKey.from(prefs.baseUrl, country.orEmpty(), source, id) ?: return null
        val policy = if (kind == "apple") "server-primary-parallel-v4\u0000" else ""
        return "$policy${key.server}\u0000${key.storefront}\u0000$kind\u0000$id\u0000${options.language}\u0000${options.script}\u0000$preferCommunity"
    }

    private fun lyricLanguageNote(source: String, song: LyricSong, options: AppleLyricsOptions): String {
        fun display(language: String) = language.takeIf(::isValidAppleLyricsTag) ?: BackendText.lyricLanguageUnknown
        val wantedScript = chineseLyricScript(options.language)
        val mismatch = (source == "1412" || source == "AMLL") && wantedScript.isNotEmpty() &&
            song.primaryLanguages.any { chineseLyricScript(it).let { script -> script.isNotEmpty() && script != wantedScript } }
        return " " + BackendText.lyricLanguageDetails(
            options.language,
            display(song.declaredLanguage),
            song.primaryLanguages.takeIf { it.isNotEmpty() }?.joinToString(",", transform = ::display)
                ?: BackendText.lyricLanguageUnknown,
            if (mismatch) " " + BackendText.lyricLanguageMismatchKept else "",
        )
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
        val visible = visibleSong(song)
        displayedSong = visible
        if (visible != null) {
            var translated = false
            var pronounced = false
            for (line in visible.lines) {
                val main = line.main
                val backing = line.background
                translated = translated || main.hasTranslation() || backing.hasTranslation()
                pronounced = pronounced || main.hasPronunciation() || backing.hasPronunciation()
                if (translated && pronounced) break
            }
            _annotations.value = Annotations(translated, pronounced)
        }
        surface?.setSong(visible)
        lastSeekGeneration = -1
        sync()
        _status.value = if (visible == null) Status.Missing else Status.Ready
    }

    private fun visibleSong(song: LyricSong?): LyricSong? =
        song?.let { if (prefs.lyricRejectPinyin) it.withoutPinyinTransliteration() else it }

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
        val safeEvent = event.replace(DIAGNOSTIC_URL, BackendText.addressRedacted)
            .replace(DIAGNOSTIC_BEARER) { "${it.groupValues[1]}${BackendText.credentialRedacted}" }
        val diagnostic = BackendText.lyricDiagnostic(id ?: "-", _status.value.label, safeEvent)
        _diag.value = diagnostic
        Log.d("FantasticLyrics", diagnostic)
    }

    private companion object {
        val DIAGNOSTIC_URL = Regex("(?i)https?://\\S+")
        val DIAGNOSTIC_BEARER = Regex("(?i)(bearer\\s+)\\S+")
    }
}
