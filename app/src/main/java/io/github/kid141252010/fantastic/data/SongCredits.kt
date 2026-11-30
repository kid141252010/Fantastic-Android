package io.github.kid141252010.fantastic.data
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.localization.AppText

internal data class SongCredit(val name: String, val roles: List<String>)
internal data class SongCreditSection(val title: String?, val entries: List<SongCredit>)
internal fun SongCredit.localizedRoles(): List<String> = roles.map(::localizedCreditRole)

private fun localizedCreditRole(role: String): String {
    val id = when (role) {
        "演唱" -> R.string.backend_role_vocal
        "作词" -> R.string.backend_role_lyrics
        "作曲" -> R.string.backend_role_composer
        "编曲" -> R.string.backend_role_arranger
        "制作人" -> R.string.backend_role_producer
        "配唱制作人" -> R.string.backend_role_vocal_producer
        "监制" -> R.string.backend_role_supervisor
        "音乐总监" -> R.string.backend_role_music_director
        "和声" -> R.string.backend_role_harmony
        "和声编写" -> R.string.backend_role_harmony_writer
        "和声编曲" -> R.string.backend_role_harmony_arranger
        "吉他" -> R.string.backend_role_guitar
        "贝斯" -> R.string.backend_role_bass
        "鼓" -> R.string.backend_role_drums
        "键盘" -> R.string.backend_role_keyboard
        "钢琴" -> R.string.backend_role_piano
        "弦乐" -> R.string.backend_role_strings
        "录音" -> R.string.backend_role_recording
        "录音师" -> R.string.backend_role_recording_engineer
        "录音工程" -> R.string.backend_role_recording_engineering
        "录音工程师" -> R.string.backend_role_recording_engineer_full
        "录音助理" -> R.string.backend_role_recording_assistant
        "录音室" -> R.string.backend_role_studio
        "混音" -> R.string.backend_role_mixing
        "混音师" -> R.string.backend_role_mixing_engineer
        "混音工程" -> R.string.backend_role_mixing_engineering
        "混音工程师" -> R.string.backend_role_mixing_engineer_full
        "混音室" -> R.string.backend_role_mixing_studio
        "母带" -> R.string.backend_role_mastering
        "母带工程" -> R.string.backend_role_mastering_engineering
        "母带工程师" -> R.string.backend_role_mastering_engineer
        "音频编辑" -> R.string.backend_role_audio_editing
        "人声编辑" -> R.string.backend_role_vocal_editing
        else -> return role
    }
    return AppText.get(id)
}

internal fun songCreditRole(label: String): String? {
    val role = label.trim()
    return when (role) {
        "演唱者" -> "演唱"
        "词", "詞", "作詞" -> "作词"
        "曲" -> "作曲"
        "編曲" -> "编曲"
        "製作人" -> "制作人"
        "錄音" -> "录音"
        "演唱", "作词", "作曲", "编曲", "制作人", "配唱制作人", "监制", "音乐总监",
        "和声", "和声编写", "和声编曲", "吉他", "贝斯", "鼓", "键盘", "钢琴", "弦乐",
        "录音", "录音师", "录音工程", "录音工程师", "录音助理", "录音室",
        "混音", "混音师", "混音工程", "混音工程师", "混音室",
        "母带", "母带工程", "母带工程师", "音频编辑", "人声编辑" -> role
        else -> null
    }
}

private val lrcCreditTimestamps = Regex("""^(?:\[[0-9]+:[0-5][0-9](?:\.[0-9]{2,3})?\])++""")
private val creditSeparators = charArrayOf(':', '：')

internal fun lrcSongCredits(text: String): List<SongCredit> = buildSet {
    for (line in text.removePrefix("\uFEFF").lineSequence()) {
        val timestamps = lrcCreditTimestamps.find(line) ?: continue
        val start = timestamps.range.last + 1
        val separator = line.indexOfAny(creditSeparators, startIndex = start)
        if (separator < 0) continue
        val role = lrcCreditRole(line.substring(start, separator).trim()) ?: continue
        val name = line.substring(separator + 1).trim()
        if (name.isNotEmpty()) add(SongCredit(name, listOf(role)))
    }
}.toList()

private fun lrcCreditRole(label: String): String? {
    songCreditRole(label)?.let { return it }
    val space = label.indexOfFirst(Char::isWhitespace)
    if (space < 0) return null
    var suffix = space + 1
    while (suffix < label.length && label[suffix].isWhitespace()) suffix++
    val initial = label.getOrNull(suffix) ?: return null
    if (initial !in 'A'..'Z' && initial !in 'a'..'z') return null
    return songCreditRole(label.substring(0, space))
}
