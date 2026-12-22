package hk.uwu.reareye.lyrics

import io.github.proify.lyricon.lyric.model.LyricWord as SourceWord
import io.github.proify.lyricon.lyric.model.RichLyricLine
import io.github.proify.lyricon.lyric.model.Song
import java.util.Locale

internal object LyricParser {
    enum class DisplayMode(val mask: Int) {
        ORIGINAL(0x01),
        TRANSLATION(0x02),
        ROMANIZATION(0x04);

        companion object {
            fun shouldShowOriginal(mask: Int) = mask and ORIGINAL.mask != 0
            fun shouldShowTranslation(mask: Int) = mask and TRANSLATION.mask != 0
            fun shouldShowRomanization(mask: Int) = mask and ROMANIZATION.mask != 0
        }
    }

    fun lines(song: Song, displayMode: Int, showArtist: Boolean = false, wordMode: Int = 0): List<LyricLine> = buildList {
        for (line in song.lyrics.orEmpty().sortedBy { it.begin }) {
            val parts = line.displayParts(displayMode, wordMode in 1..2)
            if (parts.isEmpty()) continue
            if (isEmpty() && showArtist && line.begin > 0) addArtists(song.artist, line.begin)
            val first = parts.first()
            if (parts.size > 1 && first.words.isNotEmpty()) {
                // The renderer highlights the first text line. Keep its original millisecond timing.
                add(first.copy(text = parts.joinToString("\n") { it.text }))
            } else {
                addAll(parts)
            }
        }
        // Match MusicLyricParser.correctTime: move each earlier duplicate halfway back to the previous row.
        for (i in 0 until lastIndex) {
            val row = this[i]
            if (row.start == this[i + 1].start) {
                val previous = getOrNull(i - 1)?.start ?: 0L
                this[i] = row.copy(start = previous + (row.start - previous) / 2)
            }
        }
    }

    private fun MutableList<LyricLine>.addArtists(artist: String?, firstStart: Long) {
        val artists = artist.orEmpty().split('/').map { it.trim() }.filter { it.isNotEmpty() }
        val prefix = if (Locale.getDefault().language == Locale.CHINESE.language) "歌手：" else "Artist: "
        artists.forEachIndexed { index, name ->
            add(LyricLine(prefix + name, firstStart * index / artists.size, firstStart * (index + 1) / artists.size))
        }
    }

    private fun RichLyricLine.displayParts(mode: Int, timed: Boolean) = buildList<LyricLine> {
        fun part(raw: String?, tokens: List<SourceWord>? = null) {
            val value = raw?.takeUnless { it.isBlank() } ?: tokens?.joinToString("") { it.text.orEmpty() } ?: return
            val text = value.replace('\n', ' ').replace('\r', ' ').trim()
            if (text.isEmpty()) return
            val timings = if (timed) tokens.orEmpty().map {
                LyricWord(it.text.orEmpty(), it.begin, if (it.end > it.begin) it.end else it.begin + it.duration)
            } else emptyList()
            val stop = when {
                end > begin -> end
                duration > 0 -> begin + duration
                else -> -1L
            }
            add(LyricLine(text, begin.coerceAtLeast(0L), stop, timings))
        }
        if (DisplayMode.shouldShowOriginal(mode)) {
            part(text, words)
            part(secondary, secondaryWords)
        }
        if (DisplayMode.shouldShowTranslation(mode)) part(translation, translationWords)
        if (DisplayMode.shouldShowRomanization(mode)) part(roma)
    }
}
