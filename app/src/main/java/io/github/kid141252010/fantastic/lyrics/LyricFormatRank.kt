package io.github.kid141252010.fantastic.lyrics

/** 格式阶梯：数值越小越优先。无逐词时间的候选一律按逐行计。 */
internal fun lyricFormatRank(format: String): Int = when (format.lowercase()) {
    "ttml" -> 0
    "qrc" -> 1
    "yrc" -> 2
    "lrc" -> 3
    else -> 4
}

/** 只有存在多个不同起始时间的逐词标记才算真实逐词，否则该候选降级按逐行排名。 */
internal fun LyricSong.hasWordTiming(): Boolean = lines.any { line ->
    val timed = line.main.tokens.filter { it.isTimed && it.end > it.begin }
    timed.size > 1 && timed.any { it.begin != timed[0].begin }
}

internal fun effectiveLyricFormat(declared: String, song: LyricSong): String =
    if (song.hasWordTiming()) declared.lowercase() else "lrc"
