package hk.uwu.reareye.lyrics

internal data class TrackInfo(val id: String?, val title: String?, val artist: String?)

internal data class LyricWord(val text: String, val start: Long, val end: Long)

/** Display-ready rows; cursors can change without rebuilding the document. Times are milliseconds. */
internal data class LyricLine(
    val text: String,
    val start: Long = -1,
    val end: Long = -1,
    val words: List<LyricWord> = emptyList(),
)

internal class LyricDocument(val track: TrackInfo, val lines: List<LyricLine>) {
    val timeline by lazy { LyricTimeline(lines) }
}

internal sealed interface LyricCursor {
    data object Timeline : LyricCursor
    data class Indexed(val index: Int, val position: Long) : LyricCursor
    data class Single(val line: LyricLine, val fallback: Boolean = false) : LyricCursor
}

internal data class LyricSnapshot(val document: LyricDocument, val cursor: LyricCursor)

internal interface LyricSource {
    interface Listener {
        fun onLyrics(snapshot: LyricSnapshot?)
        fun onSeek(position: Long)
    }

    fun start(listener: Listener)
    /** False means a registration is still live and cleanup must be retried. */
    fun stop(): Boolean
}
