package hk.uwu.reareye.hook.scopes.subscreencenter.modules.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ManagedLyricTimelineTest {
    private val timeline = ManagedLyricTimeline(
        intArrayOf(1000, 2000, 3000, 4000, 5000), listOf("一", "二", "三", "四", "五")
    )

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
        val sameTime = ManagedLyricTimeline(intArrayOf(50, 50, 150), listOf("a", "b", "c"))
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
