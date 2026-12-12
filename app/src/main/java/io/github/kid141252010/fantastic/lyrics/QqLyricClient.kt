package io.github.kid141252010.fantastic.lyrics

import io.github.kid141252010.fantastic.data.ProviderHttpException
import io.github.kid141252010.fantastic.data.responseText
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** QQ 音乐直连歌词：搜索候选与取词（含 QRC 解密）。全程匿名，不带登录态。 */
internal class QqLyricClient(private val client: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun search(keyword: String, limit: Int = 25): List<LyricSearchHit> = stage("search") {
        val param = buildJsonObject {
            put("search_type", 0)
            put("query", keyword)
            put("page_num", 1)
            put("num_per_page", limit)
            put("highlight", 0)
            put("nqc_flag", 0)
            put("multi_zhida", 0)
            put("cat", 2)
            put("grp", 1)
            put("sin", 0)
            put("sem", 0)
        }
        val data = call("music.search.SearchCgiService", "DoSearchForQQMusicMobile", param)
        val songs = (data["body"] as? JsonObject)?.get("item_song") as? JsonArray
            ?: return@stage emptyList()
        songs.mapNotNull { element -> (element as? JsonObject)?.let(::toHit) }
    }

    suspend fun lyric(hit: LyricSearchHit): QqLyricPayload = stage("lyric") {
        val songId = hit.platformId.toLongOrNull()
            ?: throw DirectLyricFailure("qq", "lyric", DirectLyricFailure.Kind.Business, "候选缺少数字歌曲标识")
        val data = call("music.musichallSong.PlayLyricInfo", "GetPlayLyricInfo", lyricParam(hit, songId, qrc = true))
        val main = decryptOrNull(data.jsonStringValue("lyric"))
        val wordTimed = data.jsonIntValue("qrc_t") != 0
        var qrc: String? = null
        var lrc: String? = null
        if (main != null) {
            if (wordTimed) qrc = main else lrc = main
        }
        if (qrc != null && lrc == null) {
            // 次级请求只为补一份逐行文本；失败不影响主结果。
            val second = try {
                call("music.musichallSong.PlayLyricInfo", "GetPlayLyricInfo", lyricParam(hit, songId, qrc = false))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            lrc = decryptOrNull(second?.jsonStringValue("lyric"))
        }
        QqLyricPayload(
            qrc = qrc?.takeUnless { it.isBlank() },
            lrc = lrc?.takeUnless { it.isBlank() },
            translation = decryptOrNull(data.jsonStringValue("trans"))?.takeUnless { it.isBlank() },
            romanization = decryptOrNull(data.jsonStringValue("roma"))?.takeUnless { it.isBlank() },
        )
    }

    private suspend fun call(module: String, method: String, param: JsonObject): JsonObject {
        val body = buildJsonObject {
            put("comm", COMM)
            put("req_0", buildJsonObject {
                put("module", module)
                put("method", method)
                put("param", param)
            })
        }.toString()
        val request = Request.Builder()
            .url(MUSICU)
            .header("User-Agent", USER_AGENT)
            .header("Referer", REFERER)
            .header("Accept", "application/json")
            .header("Cookie", ANONYMOUS_COOKIE)
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val payload = client.responseText(request)
        if (payload.isBlank()) {
            throw DirectLyricFailure("qq", "call", DirectLyricFailure.Kind.Empty, "响应为空")
        }
        if (payload.length > MAX_RESPONSE_CHARS) {
            throw DirectLyricFailure("qq", "call", DirectLyricFailure.Kind.Oversize, "响应超过大小上限")
        }
        val root = try {
            json.parseToJsonElement(payload) as? JsonObject
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw DirectLyricFailure("qq", "call", DirectLyricFailure.Kind.Business, "响应不是 JSON 对象")
        } ?: throw DirectLyricFailure("qq", "call", DirectLyricFailure.Kind.Business, "响应不是 JSON 对象")
        if (root.jsonIntValue("code") != 0) {
            throw DirectLyricFailure("qq", "call", DirectLyricFailure.Kind.Business, "外层业务码非零")
        }
        val result = root["req_0"] as? JsonObject
            ?: throw DirectLyricFailure("qq", "call", DirectLyricFailure.Kind.Business, "缺少业务段")
        if (result.jsonIntValue("code") != 0) {
            throw DirectLyricFailure("qq", "call", DirectLyricFailure.Kind.Business, "业务码非零")
        }
        return result["data"] as? JsonObject
            ?: throw DirectLyricFailure("qq", "call", DirectLyricFailure.Kind.Business, "缺少业务数据")
    }

    private fun lyricParam(hit: LyricSearchHit, songId: Long, qrc: Boolean): JsonObject = buildJsonObject {
        put("songID", songId)
        put("songName", base64(hit.name))
        put("singerName", base64(hit.artist))
        put("albumName", base64(hit.album))
        put("interval", hit.durationMs / 1000)
        put("crypt", 1)
        put("ct", 19)
        put("cv", 2111)
        put("type", 0)
        put("lrc_t", 0)
        put("qrc", if (qrc) 1 else 0)
        put("qrc_t", 0)
        put("trans", 1)
        put("trans_t", 0)
        put("roma", 1)
        put("roma_t", 0)
    }

    private fun toHit(song: JsonObject): LyricSearchHit? {
        val id = song.jsonLongValue("id")?.toString() ?: return null
        val name = song.jsonStringValue("title") ?: song.jsonStringValue("name") ?: return null
        val singers = (song["singer"] as? JsonArray)
            ?.mapNotNull { (it as? JsonObject)?.jsonStringValue("name") }
            .orEmpty()
        val album = (song["album"] as? JsonObject)?.let { it.jsonStringValue("name") ?: it.jsonStringValue("title") }.orEmpty()
        val durationMs = (song.jsonLongValue("interval") ?: 0L) * 1000
        return LyricSearchHit(
            platform = "qq",
            platformId = id,
            secondaryId = song.jsonStringValue("mid").orEmpty(),
            name = name,
            artist = singers.joinToString(" / "),
            album = album,
            durationMs = durationMs,
        )
    }

    private fun decryptOrNull(hex: String?): String? {
        if (hex.isNullOrBlank()) return null
        return try {
            QrcCodec.decrypt(hex)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun <T> stage(name: String, block: suspend () -> T): T = try {
        withTimeout(STAGE_TIMEOUT_MS) { block() }
    } catch (timeout: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw DirectLyricFailure("qq", name, DirectLyricFailure.Kind.Timeout, "请求超时")
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: DirectLyricFailure) {
        throw failure
    } catch (http: ProviderHttpException) {
        throw DirectLyricFailure("qq", name, DirectLyricFailure.Kind.Http, "HTTP ${http.statusCode}")
    } catch (network: IOException) {
        throw DirectLyricFailure("qq", name, DirectLyricFailure.Kind.Network, network.message ?: "网络失败")
    } catch (error: Exception) {
        throw DirectLyricFailure("qq", name, DirectLyricFailure.Kind.Business, error.message ?: "响应无效")
    }

    private companion object {
        const val MUSICU = "https://u.y.qq.com/cgi-bin/musicu.fcg"
        const val REFERER = "https://y.qq.com"
        const val USER_AGENT = "QQMusic 14090508(android 12)"
        const val ANONYMOUS_COOKIE = "tmeLoginType=-1;"
        const val STAGE_TIMEOUT_MS = 8_000L
        const val MAX_RESPONSE_CHARS = 4 * 1024 * 1024
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val COMM: JsonObject = buildJsonObject {
            put("ct", 11)
            put("cv", 14090508)
            put("v", 14090508)
            put("tmeAppID", "qqmusic")
            put("phonetype", "EBG-AN10")
            put("deviceScore", "553.47")
            put("devicelevel", "50")
            put("newdevicelevel", "20")
            put("rom", "HuaWei/EMOTION/EmotionUI_14.2.0")
            put("os_ver", "12")
            for (key in listOf(
                "OpenUDID", "OpenUDID2", "QIMEI36", "udid", "chid", "aid", "oaid", "taid", "tid", "wid",
                "uid", "sid", "uin",
            )) {
                put(key, "0")
            }
            put("modeSwitch", 6)
            put("teenMode", 0)
            put("ui_mode", 2)
            put("nettype", "1020")
            put("v4ip", "")
        }

        fun base64(value: String): String =
            Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))
    }
}

internal data class QqLyricPayload(
    val qrc: String?,
    val lrc: String?,
    val translation: String?,
    val romanization: String?,
)
