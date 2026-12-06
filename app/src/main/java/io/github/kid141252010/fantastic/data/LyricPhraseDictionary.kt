package io.github.kid141252010.fantastic.data

import android.content.Context
import io.github.kid141252010.fantastic.lyrics.LyricPhraseMatcher
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal data class LyricPhraseDictionarySnapshot(
    val ready: Boolean = false,
    val enabled: Boolean = false,
    val loadFailed: Boolean = false,
    val phrases: List<String> = emptyList(),
    val matcher: LyricPhraseMatcher = LyricPhraseMatcher.EMPTY,
    val updatedAt: Long = 0L,
)

internal data class LyricPhraseUpdate(val added: Int, val duplicates: Int)
internal data class LyricPhraseEditResult(val changed: Boolean, val duplicate: Boolean = false)
internal data class LyricPhraseRead(val phrases: List<String>, val failure: Exception? = null)

/** User-owned, app-private phrase file and its already-built immutable matcher. */
internal class LyricPhraseDictionary(context: Context, private val prefs: Prefs) {
    private val file = File(context.filesDir, "lyrics/custom_phrase_dict.txt")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val _state = MutableStateFlow(LyricPhraseDictionarySnapshot(enabled = prefs.lyricPhraseDictionaryEnabled))
    val state: StateFlow<LyricPhraseDictionarySnapshot> = _state.asStateFlow()

    init {
        scope.launch { load() }
    }

    fun setEnabled(value: Boolean) {
        if (_state.value.enabled == value) return
        prefs.lyricPhraseDictionaryEnabled = value
        _state.update { it.copy(enabled = value) }
    }

    suspend fun add(values: List<String>): LyricPhraseUpdate = withContext(Dispatchers.Default) {
        mutex.withLock {
            ensureReady()
            val (added, duplicates) = LyricPhraseDictionaryCodec.appendUnique(_state.value.phrases, values)
            if (added.isNotEmpty()) persist(_state.value.phrases + added)
            LyricPhraseUpdate(added.size, duplicates)
        }
    }

    suspend fun edit(original: String, replacement: String): LyricPhraseEditResult = withContext(Dispatchers.Default) {
        mutex.withLock {
            ensureReady()
            val value = LyricPhraseDictionaryCodec.validatePhrase(replacement)
            val values = _state.value.phrases
            val index = values.indexOfFirst { LyricPhraseDictionaryCodec.phraseKey(it) == LyricPhraseDictionaryCodec.phraseKey(original) }
            if (index < 0) return@withLock LyricPhraseEditResult(false)
            if (values.indices.any { it != index && LyricPhraseDictionaryCodec.phraseKey(values[it]) == LyricPhraseDictionaryCodec.phraseKey(value) }) {
                return@withLock LyricPhraseEditResult(false, duplicate = true)
            }
            if (values[index] == value) return@withLock LyricPhraseEditResult(false)
            persist(values.toMutableList().also { it[index] = value })
            LyricPhraseEditResult(true)
        }
    }

    suspend fun delete(phrase: String) = withContext(Dispatchers.Default) {
        mutex.withLock {
            ensureReady()
            val values = _state.value.phrases
            val updated = values.filterNot { LyricPhraseDictionaryCodec.phraseKey(it) == LyricPhraseDictionaryCodec.phraseKey(phrase) }
            if (updated.size != values.size) persist(updated)
        }
    }

    suspend fun clear() = withContext(Dispatchers.Default) {
        mutex.withLock {
            ensureReady()
            if (_state.value.phrases.isNotEmpty()) persist(emptyList())
        }
    }

    suspend fun mergeImported(text: String): LyricPhraseUpdate {
        val imported = withContext(Dispatchers.Default) { LyricPhraseDictionaryCodec.parseImport(text) }
        return add(imported)
    }

    private suspend fun load() = mutex.withLock { loadUnlocked() }

    /** Called with [mutex] held by both startup and the first eager mutation. */
    private suspend fun loadUnlocked() {
        val read = withContext(Dispatchers.IO) { LyricPhraseFile.read(file) }
        val matcher = withContext(Dispatchers.Default) { LyricPhraseMatcher.build(read.phrases) }
        _state.update {
            it.copy(ready = true, loadFailed = read.failure != null, phrases = read.phrases,
                matcher = matcher, updatedAt = prefs.lyricPhraseDictionaryUpdatedAt)
        }
    }

    private suspend fun ensureReady() {
        if (!_state.value.ready) loadUnlocked()
    }

    private suspend fun persist(phrases: List<String>) {
        val clean = withContext(Dispatchers.Default) { LyricPhraseDictionaryCodec.normalizeDistinct(phrases) }
        val matcher = withContext(Dispatchers.Default) { LyricPhraseMatcher.build(clean) }
        val updatedAt = System.currentTimeMillis()
        // Once replacement starts, publish its matching state even if the settings page closes.
        withContext(NonCancellable + Dispatchers.IO) {
            LyricPhraseFile.write(file, clean)
            prefs.lyricPhraseDictionaryVersion = LyricPhraseDictionaryCodec.VERSION
            prefs.lyricPhraseDictionaryUpdatedAt = updatedAt
            _state.update { it.copy(ready = true, loadFailed = false, phrases = clean, matcher = matcher, updatedAt = updatedAt) }
        }
    }
}

/** Pure codecs and same-directory atomic file operations; malformed reads never destroy the source. */
internal object LyricPhraseDictionaryCodec {
    const val VERSION = 1
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class Document(val version: Int, val updatedAt: Long, val phrases: List<String>)

    fun parseText(text: String): List<String> = normalizeDistinct(
        text.removePrefix("\uFEFF").lineSequence().filterNot { it.trim().isEmpty() || it.trimStart().startsWith('#') }.toList(),
    )

    fun parseImport(text: String): List<String> {
        val source = text.removePrefix("\uFEFF")
        if (!source.trimStart().startsWith('{')) return parseText(source)
        val document = json.decodeFromString<Document>(source)
        require(document.version == VERSION) { "Unsupported phrase dictionary version: ${document.version}" }
        return normalizeDistinct(document.phrases)
    }

    fun exportText(phrases: List<String>): String = normalizeDistinct(phrases).joinToString("\n", postfix = "\n")

    fun exportJson(phrases: List<String>, updatedAt: Long): String = json.encodeToString(
        Document(VERSION, updatedAt, normalizeDistinct(phrases)),
    )

    fun normalizeDistinct(values: List<String>): List<String> = appendUniqueValues(emptyList(), values).first

    internal fun appendUnique(existing: List<String>, values: List<String>): Pair<List<String>, Int> =
        appendUniqueValues(existing, values)

    internal fun normalizePhrase(value: String): String = value.trim()

    internal fun validatePhrase(value: String): String = normalizePhrase(value).also {
        require(it.isNotEmpty()) { "A phrase cannot be empty." }
        require(!it.startsWith('#')) { "A phrase cannot start with a comment marker." }
        require(!it.any(::isLineBreak)) { "A phrase cannot contain a line break." }
    }

    private fun appendUniqueValues(existing: List<String>, values: List<String>): Pair<List<String>, Int> {
        val seen = existing.mapTo(HashSet()) { phraseKey(it) }
        val added = ArrayList<String>()
        var duplicates = 0
        for (raw in values) {
            val phrase = normalizePhrase(raw)
            if (phrase.isEmpty() || phrase.startsWith('#')) continue
            require(!phrase.any(::isLineBreak)) { "A phrase cannot contain a line break." }
            if (seen.add(phraseKey(phrase))) added += phrase else duplicates++
        }
        return added to duplicates
    }

    internal fun isLineBreak(char: Char): Boolean = char == '\n' || char == '\r' || char == '\u0085' ||
        char == '\u2028' || char == '\u2029'

    internal fun phraseKey(value: String): String = normalizePhrase(value).lowercase(Locale.ROOT)
}

internal object LyricPhraseFile {
    fun read(file: File): LyricPhraseRead = try {
        val phrases = if (!file.exists()) emptyList() else file.inputStream().use { input ->
            InputStreamReader(input, Charsets.UTF_8.newDecoder()).use { LyricPhraseDictionaryCodec.parseText(it.readText()) }
        }
        LyricPhraseRead(phrases)
    } catch (error: Exception) {
        LyricPhraseRead(emptyList(), error)
    }

    fun write(file: File, phrases: List<String>) {
        val parent = file.parentFile ?: throw IOException("Phrase dictionary has no parent directory.")
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Cannot create phrase dictionary directory.")
        }
        val temporary = File(parent, file.name + ".tmp")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(LyricPhraseDictionaryCodec.exportText(phrases).toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            try {
                Files.move(temporary.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (error: AtomicMoveNotSupportedException) {
                throw IOException("Atomic phrase dictionary replacement is unavailable.", error)
            }
        } catch (error: Exception) {
            temporary.delete()
            throw error
        }
    }
}

