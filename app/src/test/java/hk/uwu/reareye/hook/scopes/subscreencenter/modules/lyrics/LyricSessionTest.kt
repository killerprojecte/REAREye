package hk.uwu.reareye.hook.scopes.subscreencenter.modules.lyrics

import android.media.MediaMetadata
import hk.uwu.reareye.lyrics.LyricCursor
import hk.uwu.reareye.lyrics.LyricDocument
import hk.uwu.reareye.lyrics.LyricLine
import hk.uwu.reareye.lyrics.LyricSnapshot
import hk.uwu.reareye.lyrics.LyricWord
import hk.uwu.reareye.lyrics.TrackInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class LyricSessionTest {
    private val session = LyricSession { true }
    private val element = Control()
    private val words = listOf(LyricWord("one", 1000, 2000))
    private val track = TrackInfo("a", "Song A", "artist")
    private val doc = LyricDocument(track, listOf(LyricLine("one", 1000, words = words), LyricLine("two", 2000)))
    private val timed = LyricSnapshot(doc, LyricCursor.Timeline)
    private val direct = LyricSnapshot(doc, LyricCursor.Indexed(1, 2000))
    private fun metadata(id: String, title: String) = MediaMetadata.Builder()
        .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, id)
        .putString(MediaMetadata.METADATA_KEY_TITLE, title)
        .build()

    @Test fun firstClientChangeThenMetadataReplaysAndCorrectsTitle() {
        session.onLyrics(direct)
        val binding = session.attach(element)
        assertEquals("two", element.current)
        binding.reset(session.current)
        assertNull(element.current)
        val updated = binding.prepareMetadata(metadata("a", "Bluetooth"), session.current, true, false)!!
        assertEquals("Song A", updated.getString(MediaMetadata.METADATA_KEY_TITLE))
        element.mMetadata = updated
        binding.show(session.current)
        assertEquals("two", element.current)
        session.detach(element)
        assertNull(session[element])
        session.attach(element)
        assertEquals("two", element.current)
        assertTrue(session.stop())
        session.onLyrics(direct)
        assertNull(element.current)
        assertNull(session.current)
    }

    @Test fun oldCursorAndLateConversionCannotOverwriteANewMediaId() {
        element.mMetadata = metadata("a", "Song A")
        val binding = session.attach(element)
        session.onLyrics(direct)
        val incoming = metadata("b", "Song B")
        assertSame(incoming, binding.prepareMetadata(incoming, direct, true, false))
        element.mMetadata = incoming
        binding.show(direct)
        binding.show(timed.copy(document = LyricDocument(track, doc.lines)))
        assertNull(element.current)
        val next = LyricDocument(TrackInfo("b", "Song B", null), listOf(LyricLine("three")))
        session.onLyrics(LyricSnapshot(next, LyricCursor.Single(next.lines.single())))
        assertEquals("three", element.current)
        assertTrue(session.stop())
    }

    @Test fun timedSeekUsesOffsetAndReleasesPendingTickerBeforeDirectPlayback() {
        element.mPlaying = true
        element.mMusicController.time = 1850
        val binding = session.attach(element)
        session.onLyrics(timed)
        val ticker = element.mRoot.tickers.single()
        assertEquals(50L, element.delay)
        assertNull(element.current)
        ticker.tick(0)
        assertEquals("one", element.current)
        assertEquals(words, binding.words)
        assertEquals(0.95, element.mLyricCurrentLineProgressVar.value)
        element.mPlaying = false
        session.onSeek(1900)
        ticker.tick(0)
        assertEquals("two", element.current)
        assertNull(binding.words)
        session.onSeek(1000)
        session.onLyrics(direct)
        assertTrue(element.mRoot.tickers.isEmpty())
        ticker.tick(0)
        assertEquals("two", element.current)
        session.onLyrics(null)
        assertNull(element.current)
        assertFalse(binding.ownsLyrics)
        assertTrue(session.stop())
    }

    @Test fun fallbackYieldsToNativeLyricsWithoutErasingThem() {
        val binding = session.attach(element)
        val fallback = LyricSnapshot(doc, LyricCursor.Single(LyricLine("text"), fallback = true))
        session.onLyrics(fallback)
        assertTrue(binding.protectsReset)
        assertFalse(binding.ownsLyrics)
        element.mLyric = Any()
        element.mLyricCurrentVar.set("native")
        session.onLyrics(fallback)
        assertFalse(binding.protectsReset)
        assertEquals("native", element.current)
        assertTrue(session.stop())
        assertEquals("native", element.current)
    }

    @Test fun newLyricsArrivingBeforeTheNewMediaIdRemainBound() {
        element.mMetadata = metadata("old", "Previous")
        val binding = session.attach(element)
        session.onLyrics(direct)
        val corrected = binding.prepareMetadata(metadata("a", "Bluetooth"), session.current, true, false)!!
        assertEquals("Song A", corrected.getString(MediaMetadata.METADATA_KEY_TITLE))
        element.mMetadata = corrected
        binding.show(session.current)
        assertEquals("two", element.current)
        assertTrue(session.stop())
    }

    @Test fun detachingOneControlDoesNotInterruptAnotherOrLeaveOldTicks() {
        val other = Control()
        session.attach(element)
        session.attach(other)
        session.onLyrics(timed)
        val oldTick = element.mRoot.tickers.single()
        session.detach(element)
        assertTrue(element.mRoot.tickers.isEmpty())
        session.onSeek(1100)
        oldTick.tick(0)
        other.mRoot.tickers.single().tick(0)
        assertNull(element.current)
        assertEquals("one", other.current)
        assertTrue(session.stop())
        assertTrue(other.mRoot.tickers.isEmpty())
    }

    @Test fun nativeExportUsesCentisecondsAndKeepsStackedLinesTogether() {
        val lyrics = LyricDocument(track, listOf(LyricLine("one\n一", 1059), LyricLine("two", 62000)))
        assertEquals("[00:01.05]one<br/>一\r\n[01:02.00]two", lyrics.nativeLrc())
    }

    // Only the narrow MAML contract exercised by MusicControlHost is needed here.
    interface Ticker { fun tick(time: Long) }
    class Root {
        val tickers = mutableListOf<Ticker>()
        fun addPreTicker(ticker: Ticker) { tickers.add(ticker) }
        fun removePreTicker(ticker: Ticker) { tickers.remove(ticker) }
        fun requestUpdate() = Unit
    }
    class Controller {
        var time = 0L
        fun getPosition() = time
    }
    class Variable {
        var value: Any? = null
        fun set(input: Any?) { value = input }
        fun set(input: Double) { value = input }
    }
    open class Screen {
        @JvmField val mRoot = Root()
        fun requestUpdate() = Unit
    }
    class Control : Screen() {
        @JvmField val mMusicController = Controller()
        @JvmField var mPlaying = false
        @JvmField var mMetadata: MediaMetadata? = null
        @JvmField var mLyric: Any? = null
        @JvmField val mLyricCurrentVar = Variable()
        @JvmField val mLyricCurrentLineProgressVar = Variable()
        val current get() = mLyricCurrentVar.value
        var delay = -1L
        fun getLyricOffset() = 100L
        fun getProgressInterval() = 500L
        fun startProgressUpdate(playing: Boolean, delay: Long) { if (playing) this.delay = delay }
    }
}
