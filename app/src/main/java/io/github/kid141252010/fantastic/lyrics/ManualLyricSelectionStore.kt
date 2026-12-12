package io.github.kid141252010.fantastic.lyrics

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 用户对某首曲目手动选定的歌词来源；永久保留，只有「恢复自动匹配」会删除。 */
@Serializable
internal data class ManualLyricSelection(
    val platform: String,
    val platformId: String,
    val secondaryId: String = "",
    val name: String,
    val artist: String,
    val album: String = "",
    val durationMs: Long = 0L,
    val pickedAt: Long = 0L,
)

@Serializable
private data class ManualLyricSelectionFile(
    val version: Int = 1,
    val entries: Map<String, ManualLyricSelection> = emptyMap(),
)

/** 手动选择的持久化存储；放在 filesDir，不随歌词正文缓存清理。 */
internal class ManualLyricSelectionStore(context: Context) {
    private val file = File(context.filesDir, "lyrics/manual-lyric-selections.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mutex = Mutex()
    private val _snapshot = MutableStateFlow<Map<String, ManualLyricSelection>>(emptyMap())
    val snapshot: StateFlow<Map<String, ManualLyricSelection>> = _snapshot.asStateFlow()
    private var loaded = false

    suspend fun find(key: String): ManualLyricSelection? {
        ensureLoaded()
        return _snapshot.value[key]
    }

    suspend fun put(key: String, selection: ManualLyricSelection) {
        mutex.withLock {
            ensureLoadedLocked()
            val next = _snapshot.value + (key to selection)
            persist(next)
            _snapshot.value = next
        }
    }

    suspend fun clear(key: String) {
        mutex.withLock {
            ensureLoadedLocked()
            if (! _snapshot.value.containsKey(key)) return@withLock
            val next = _snapshot.value - key
            persist(next)
            _snapshot.value = next
        }
    }

    private suspend fun ensureLoaded() {
        if (loaded) return
        mutex.withLock { ensureLoadedLocked() }
    }

    private suspend fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        _snapshot.value = withContext(Dispatchers.IO) { read() }
    }

    private fun read(): Map<String, ManualLyricSelection> {
        if (!file.isFile) return emptyMap()
        return try {
            val content = file.readText()
            if (content.isBlank()) return emptyMap()
            json.decodeFromString(ManualLyricSelectionFile.serializer(), content).entries
        } catch (error: Exception) {
            Log.d("FantasticLyrics", "无法读取手动歌词选择", error)
            emptyMap()
        }
    }

    private fun persist(entries: Map<String, ManualLyricSelection>) {
        try {
            val parent = file.parentFile ?: return
            if (!parent.isDirectory && !parent.mkdirs()) return
            val temporary = File(parent, "${file.name}.tmp")
            temporary.writeText(
                json.encodeToString(ManualLyricSelectionFile.serializer(), ManualLyricSelectionFile(entries = entries)),
            )
            Files.move(
                temporary.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (error: IOException) {
            Log.d("FantasticLyrics", "无法写入手动歌词选择", error)
        }
    }
}

/** 手动选择键：与歌词缓存键同维度（服务器 / 区域 / 来源 / 曲目标识）。 */
internal fun manualLyricSelectionKey(server: String, storefront: String, kind: String, id: String): String =
    listOf("manual-lyric-v1", server, storefront, kind, id).joinToString("\u0000")
