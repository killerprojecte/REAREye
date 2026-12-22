package hk.uwu.reareye.hook.scopes.subscreencenter.modules.lyrics

import hk.uwu.reareye.lyrics.LyricCursor
import hk.uwu.reareye.lyrics.LyricFrame
import hk.uwu.reareye.lyrics.LyricLine
import hk.uwu.reareye.lyrics.LyricTimeline
import hk.uwu.reareye.lyrics.LyricWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ManagedLyricTimelineTest {
    private val timeline = LyricTimeline(listOf("一", "二", "三", "四", "五").mapIndexed { i, text ->
        LyricLine(text, (i + 1) * 1000L)
    })

    @Test fun providerIndexWinsEvenWithoutTimestampsAndWordsFollowTheLine() {
        val words = listOf(LyricWord("two", 200, 300))
        val indexed = LyricTimeline(listOf(
            LyricLine("one"), LyricLine("two", 200, 300, words), LyricLine("three"),
        ))
        assertEquals(LyricFrame(1, "two", "one", "three", before = "one", after = "three",
            progress = 0.5, words = words), indexed.frameOf(LyricCursor.Indexed(1, 250)))
        val first = indexed.frameOf(LyricCursor.Indexed(0, 350))
        assertEquals("one", first.current)
        assertEquals(0.0, first.progress, 0.0)
        assertEquals(emptyList<LyricWord>(), first.words)
        assertEquals("one", indexed.frameOf(LyricCursor.Indexed(-1, 0)).next)
        assertEquals(LyricFrame(), indexed.frameOf(LyricCursor.Indexed(3, 0)))
    }

    @Test fun idleRendererWakesForEachLineButNotForProgressAlone() {
        val element = MusicElement()
        val first = timeline.frameAt(1000, 0)
        val progress = timeline.frameAt(1400, 0)
        val next = timeline.frameAt(2000, 0)
        requestLyricUpdate(element, first, null)
        assertEquals(1, element.mRoot.requests)
        requestLyricUpdate(element, progress, first)
        assertEquals(1, element.mRoot.requests)
        assertEquals(1, element.requests)
        requestLyricUpdate(element, next, first)
        assertEquals(2, element.mRoot.requests)
        requestLyricUpdate(element, first, next)
        assertEquals(3, element.mRoot.requests)
    }

    @Test fun repeatedLinesAndUnindexedTextChangesStillWakeTheRoot() {
        val element = MusicElement()
        val line = LyricFrame(index = 1, current = "副歌")
        requestLyricUpdate(element, line.copy(index = 2), line)
        val single = LyricFrame(current = "单行")
        requestLyricUpdate(element, single.copy(current = "新句"), single)
        requestLyricUpdate(element, LyricFrame(), single)
        assertEquals(3, element.mRoot.requests)
    }

    class Root {
        var requests = 0
        fun requestUpdate() { requests++ }
    }

    open class ScreenElement {
        @JvmField val mRoot = Root()
        var requests = 0
        fun requestUpdate() { requests++ }
    }

    class MusicElement : ScreenElement()

    @Test fun writesAllHostFieldsAndCommitsIndexLast() {
        val variables = linkedMapOf<String, Any?>()
        timeline.frameAt(3400, 100).publish(true) { field, value -> variables[field] = value }
        assertEquals(mapOf(
            "mLyricAfterVar" to "四\r\n五",
            "mLyricBeforeVar" to "一\r\n二",
            "mLyricCurrentVar" to "三",
            "mLyricLastVar" to "二",
            "mLyricPrevVar" to "二",
            "mLyricLineIndexVar" to 2,
            "mLyricNextNextVar" to "五",
            "mLyricNextVar" to "四",
            "mLyricProgressVar" to 0.5,
        ), variables)
        assertEquals("mLyricLineIndexVar", variables.keys.last())
    }

    @Test fun introAndFirstLineRespectTemplateOffset() {
        assertEquals(LyricFrame(next = "一", nextNext = "二", after = "一\r\n二\r\n三\r\n四\r\n五\r\n"),
            timeline.frameAt(899, 100))
        assertEquals(1L, timeline.nextDelay(899, 100, 200))
        assertEquals(LyricFrame(0, "一", next = "二", nextNext = "三", after = "二\r\n三\r\n四\r\n五"),
            timeline.frameAt(900, 100))
        assertEquals(200L, timeline.nextDelay(900, 100, 200))
        assertEquals(-1, timeline.frameAt(1000, -10).index)
    }

    @Test fun sameLineProgressAdvancesWithoutRewritingText() {
        assertEquals(0.1, timeline.frameAt(2000, 100).progress, 0.00001)
        val writes = mutableMapOf<String, Any?>()
        timeline.frameAt(2400, 100).publish(false) { field, value -> writes[field] = value }
        assertEquals(mapOf("mLyricProgressVar" to 0.5), writes)
    }

    @Test fun lastLineAndBackwardSeekReplaceTheEntireWindow() {
        assertNull(timeline.frameAt(4000, 0).nextNext)
        assertEquals(LyricFrame(4, "五", "四", before = "一\r\n二\r\n三\r\n四", progress = 0.5),
            timeline.frameAt(9000, 0))
        assertEquals(0.0, timeline.frameAt(13000, 0).progress, 0.0)
        assertEquals(LyricFrame(1, "二", "一", "三", "四", "一", "三\r\n四\r\n五"),
            timeline.frameAt(2000, 0))
    }

    @Test fun simultaneousTimestampsSelectTheLastMatchingLine() {
        val sameTime = LyricTimeline(listOf(LyricLine("a", 50), LyricLine("b", 50), LyricLine("c", 150)))
        assertEquals(LyricFrame(1, "b", "a", "c", before = "a", after = "c"), sameTime.frameAt(50, 0))
    }

    @Test fun singleLineAndStopClearAllStaleValues() {
        val variables = mutableMapOf<String, Any?>()
        fun apply(frame: LyricFrame) = frame.publish(true) { field, value -> variables[field] = value }
        apply(timeline.frameAt(3500, 0))
        apply(LyricFrame(current = "单行"))
        assertEquals(mapOf("mLyricProgressVar" to 0.0, "mLyricCurrentVar" to "单行", "mLyricLineIndexVar" to -1),
            variables.filterValues { it != null })
        apply(LyricFrame())
        assertEquals(mapOf("mLyricProgressVar" to 0.0, "mLyricLineIndexVar" to -1),
            variables.filterValues { it != null })
    }
}
