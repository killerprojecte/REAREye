package hk.uwu.reareye.lyrics

import hk.uwu.reareye.lyrics.LyricParser.DisplayMode
import io.github.proify.lyricon.lyric.model.LyricWord as SourceWord
import io.github.proify.lyricon.lyric.model.RichLyricLine
import io.github.proify.lyricon.lyric.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricParserTest {
    private val all = DisplayMode.ORIGINAL.mask or DisplayMode.TRANSLATION.mask or DisplayMode.ROMANIZATION.mask
    private val rich = RichLyricLine(
        begin = 1003, duration = 980,
        words = listOf(SourceWord(1003, 1329, text = "He"), SourceWord(1329, duration = 651, text = "llo")),
        secondary = " echo ", translation = "你好", roma = "hello",
    )

    @Test fun plainRowsUseHostMidpointsInDisplayOrder() {
        val song = Song(lyrics = listOf(RichLyricLine(begin = 2004, text = "next", translation = "下句"), rich))
        val rows = LyricParser.lines(song, all)
        assertEquals(listOf("Hello", "echo", "你好", "hello", "next", "下句"), rows.map { it.text })
        assertEquals(listOf(501L, 752L, 877L, 1003L, 1503L, 2004L), rows.map { it.start })
        assertTrue(rows.all { it.words.isEmpty() })
    }

    @Test fun wordModeKeepsTheFirstRowsTimingAndStacksAdditionalText() {
        val row = LyricParser.lines(Song(lyrics = listOf(rich)), all, wordMode = 2).single()
        assertEquals("Hello\necho\n你好\nhello", row.text)
        assertEquals(1003L, row.start)
        assertEquals(1983L, row.end)
        assertEquals(listOf(LyricWord("He", 1003, 1329), LyricWord("llo", 1329, 1980)), row.words)
    }

    @Test fun translationOnlyUsesItsOwnWordsAndLeadInRequiresVisibleLyrics() {
        val mode = DisplayMode.TRANSLATION.mask
        val line = rich.copy(translation = " ", translationWords = listOf(SourceWord(1019, 1999, text = "译文")))
        val song = Song(artist = " A / / B ", lyrics = listOf(line))
        val rows = LyricParser.lines(song, mode, showArtist = true, wordMode = 1)
        assertEquals(listOf(0L, 501L, 1003L), rows.map { it.start })
        assertTrue(rows[0].text.endsWith("A"))
        assertTrue(rows[1].text.endsWith("B"))
        assertEquals("译文", rows.last().text)
        assertEquals(listOf(LyricWord("译文", 1019, 1999)), rows.last().words)
        assertTrue(LyricParser.lines(song, 0, showArtist = true).isEmpty())
        assertTrue(LyricParser.lines(Song(artist = "A"), all, showArtist = true).isEmpty())
    }
}
