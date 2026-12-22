package hk.uwu.reareye.lyrics

/** One immutable display window per document. The playback clock and provider index are independent. */
internal class LyricTimeline(private val lines: List<LyricLine>) {
    private val starts = IntArray(lines.size)
    private val fullText = buildString {
        lines.forEachIndexed { index, line ->
            starts[index] = length
            append(line.text).append("\r\n")
        }
    }
    @Volatile private var lastWindow: LyricFrame? = null

    fun frameAt(position: Long, offset: Long): LyricFrame {
        val time = position + offset
        val index = lineIndex(time)
        val progress = when {
            index < 0 -> 0.0
            index == lines.lastIndex -> {
                val elapsed = time - lines[index].start
                if (elapsed < 8000L) elapsed / 8000.0 else 0.0
            }
            else -> (time - lines[index].start).toDouble() / (lines[index + 1].start - lines[index].start)
        }
        return window(index, progress)
    }

    fun frameOf(cursor: LyricCursor.Indexed): LyricFrame {
        val index = cursor.index
        if (index !in -1..lines.lastIndex) return LyricFrame()
        val line = lines.getOrNull(index) ?: return window(-1, 0.0)
        val end = if (line.end > line.start) line.end else lines.getOrNull(index + 1)?.start
        val progress = if (line.start < 0 || end == null || end <= line.start) 0.0 else {
            ((cursor.position - line.start).toDouble() / (end - line.start)).coerceIn(0.0, 1.0)
        }
        return window(index, progress)
    }

    fun nextDelay(position: Long, offset: Long, interval: Long): Long {
        val time = position + offset
        val next = lines.getOrNull(lineIndex(time) + 1) ?: return interval
        return minOf(interval, next.start - time)
    }

    private fun lineIndex(time: Long): Int {
        var left = 0
        var right = lines.lastIndex
        while (left <= right) {
            val middle = (left + right) ushr 1
            if (lines[middle].start <= time) left = middle + 1 else right = middle - 1
        }
        return right
    }

    private fun window(index: Int, progress: Double): LyricFrame {
        val last = lastWindow
        if (last != null && last.index == index) {
            return if (last.progress == progress) last else last.copy(progress = progress)
        }
        val line = lines.getOrNull(index)
        return LyricFrame(
            index = index,
            current = line?.text,
            previous = lines.getOrNull(index - 1)?.text,
            next = lines.getOrNull(index + 1)?.text,
            nextNext = lines.getOrNull(index + 2)?.text,
            before = if (index > 0) fullText.substring(0, starts[index] - 2) else null,
            // MAML expects a trailing CRLF during the intro only.
            after = when (index) {
                -1 -> fullText
                lines.lastIndex -> null
                else -> fullText.substring(starts[index + 1], fullText.length - 2)
            },
            progress = progress,
            words = line?.words.orEmpty(),
        ).also { lastWindow = it }
    }
}

internal data class LyricFrame(
    val index: Int = -1,
    val current: String? = null,
    val previous: String? = null,
    val next: String? = null,
    val nextNext: String? = null,
    val before: String? = null,
    val after: String? = null,
    val progress: Double = 0.0,
    val words: List<LyricWord> = emptyList(),
)
