package hk.uwu.reareye.lyrics

import com.hchen.superlyricapi.model.Word

/** Ownership is independent of the optional publisher provided by SuperLyric 4.0. */
internal data class SuperLyricSession(
    val publisher: String?,
    val lyricId: String?,
) {
    /** Missing identifiers are unknown, not an instruction to stop a different known session. */
    fun acceptsStop(stop: SuperLyricSession): Boolean {
        val currentPublisher = publisher?.takeIf { it.isNotBlank() }
        val stoppedPublisher = stop.publisher?.takeIf { it.isNotBlank() }
        if (currentPublisher != null && stoppedPublisher != null && currentPublisher != stoppedPublisher) {
            return false
        }
        val currentId = lyricId?.takeIf { it.isNotBlank() }
        val stoppedId = stop.lyricId?.takeIf { it.isNotBlank() }
        return currentId == null || stoppedId == null || currentId == stoppedId
    }
}

internal data class SuperLyricRow(
    val text: String?,
    val translation: String?,
    val start: Long,
    val end: Long,
    val words: List<Word> = emptyList(),
) {
    fun displayText(showTranslation: Boolean) = displayText(text, translation, showTranslation)
}

internal data class SuperLyricSnapshot(
    val session: SuperLyricSession,
    val text: String?,
    val translation: String?,
    val rows: List<SuperLyricRow?> = emptyList(),
    val index: Int = -1,
    val position: Long = -1L,
    val words: List<Word> = rows.getOrNull(index)?.words.orEmpty(),
    /** SuperLyric 的 Lyric.title 必填非空，优先用于背屏标题，避免被蓝牙歌词污染的 MediaMetadata 覆盖。 */
    val title: String? = null,
    /** SuperLyric 的 artist，可传空串，空串视为未知。 */
    val artist: String? = null,
) {
    fun displayText(showTranslation: Boolean) = displayText(text, translation, showTranslation)

    fun lineProgress(): Double {
        val row = rows.getOrNull(index) ?: return 0.0
        if (position < 0 || row.start < 0 || position <= row.start) return 0.0
        val end = row.end.takeIf { it > row.start }
            ?: rows.getOrNull(index + 1)?.start?.takeIf { it > row.start } ?: return 0.0
        return ((position - row.start).toDouble() / (end - row.start)).coerceAtMost(1.0)
    }
}

/** Apply the same preference to the current line and its neighbours. */
private fun displayText(text: String?, translation: String?, showTranslation: Boolean): String {
    val original = text.orEmpty().replace("\r\n", "\n").replace('\r', '\n')
    if (!showTranslation) return original.substringBefore('\n').takeUnless { it.isBlank() }.orEmpty()
    return translation?.takeIf { it.isNotBlank() }
        ?: original.split('\n').getOrNull(1)?.takeIf { it.isNotBlank() }
        ?: original.takeUnless { it.isBlank() }.orEmpty()
}
