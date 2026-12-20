package hk.uwu.reareye.hook.scopes.subscreencenter.modules.lyrics

import hk.uwu.reareye.lyrics.SuperLyricRow
import hk.uwu.reareye.lyrics.SuperLyricSnapshot

/** The host already includes the LRC header offset in getTimeArr(). */
internal class ManagedLyricTimeline(private val times: IntArray, lines: List<CharSequence>) {
    private val window = LyricWindow(lines.map { it.toString() })

    init {
        require(times.isNotEmpty() && times.size == lines.size)
    }

    fun frameAt(position: Long, offset: Long): LyricFrame {
        val time = position + offset
        val index = lineIndex(time)
        val progress = when {
            index < 0 -> 0.0
            index == times.lastIndex -> {
                val elapsed = time - times[index]
                if (elapsed < 8000L) elapsed / 8000.0 else 0.0
            }
            else -> (time - times[index]).toDouble() / (times[index + 1].toLong() - times[index])
        }
        return window.frame(index, progress)
    }

    fun nextDelay(position: Long, offset: Long, interval: Long): Long {
        val time = position + offset
        val next = times.getOrNull(lineIndex(time) + 1) ?: return interval
        return minOf(interval, next - time)
    }

    private fun lineIndex(time: Long): Int {
        var left = 0
        var right = times.lastIndex
        while (left <= right) {
            val middle = (left + right) ushr 1
            if (times[middle] <= time) left = middle + 1 else right = middle - 1
        }
        return right
    }
}

/** SuperLyric supplies the cursor directly, including for documents without timestamps. */
internal class SuperLyricFrames {
    private var rows: List<SuperLyricRow?> = emptyList()
    private var translated = false
    private var window: LyricWindow? = null

    fun render(snapshot: SuperLyricSnapshot, showTranslation: Boolean): LyricFrame {
        val current = snapshot.displayText(showTranslation)
        val index = snapshot.index
        if (snapshot.rows.size < 2 || index !in -1..snapshot.rows.lastIndex || (index == -1 && current.isNotEmpty())) {
            return LyricFrame(current = current)
        }
        if (rows !== snapshot.rows || translated != showTranslation) {
            rows = snapshot.rows
            translated = showTranslation
            window = LyricWindow(rows.map { it?.displayText(showTranslation) })
        }
        val frame = checkNotNull(window).frame(index, snapshot.lineProgress())
        // Legacy packets may override the current line or its translation without replacing the document.
        return if (index < 0 || current == frame.current) frame else frame.copy(current = current)
    }
}

private class LyricWindow(private val text: List<String?>) {
    private val starts = IntArray(text.size)
    private val fullText = buildString {
        text.forEachIndexed { index, line ->
            starts[index] = length
            append(line.orEmpty()).append("\r\n")
        }
    }
    private var lastFrame: LyricFrame? = null

    fun frame(index: Int, progress: Double): LyricFrame {
        val last = lastFrame
        if (last != null && last.index == index) {
            return if (last.progress == progress) last else last.copy(progress = progress).also { lastFrame = it }
        }
        return LyricFrame(
            index = index,
            current = text.getOrNull(index),
            previous = text.getOrNull(index - 1),
            next = text.getOrNull(index + 1),
            nextNext = text.getOrNull(index + 2),
            before = if (index > 0) fullText.substring(0, starts[index] - 2) else null,
            // LyricLocator returns the complete CRLF-terminated text during the intro.
            after = when (index) {
                -1 -> fullText
                text.lastIndex -> null
                else -> fullText.substring(starts[index + 1], fullText.length - 2)
            },
            progress = progress,
        ).also { lastFrame = it }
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
) {
    /** Write the index last: immersive lyrics uses it to switch the visible lines. */
    inline fun publish(includeText: Boolean, write: (String, Any?) -> Unit) {
        write("mLyricProgressVar", progress)
        if (!includeText) return
        write("mLyricBeforeVar", before)
        write("mLyricAfterVar", after)
        write("mLyricLastVar", previous)
        write("mLyricPrevVar", previous)
        write("mLyricCurrentVar", current)
        write("mLyricNextVar", next)
        write("mLyricNextNextVar", nextNext)
        write("mLyricLineIndexVar", index)
    }
}
