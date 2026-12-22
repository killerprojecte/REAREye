package hk.uwu.reareye.lyrics

import com.hchen.superlyricapi.LyricListener
import com.hchen.superlyricapi.LyricView
import com.hchen.superlyricapi.Receiver
import com.hchen.superlyricapi.model.Line
import com.hchen.superlyricapi.model.Lyric
import com.hchen.superlyricapi.model.PlaybackState
import com.hchen.superlyricapi.model.Stop
import com.hchen.superlyricapi.model.StopReason
import com.hchen.superlyricapi.model.Word
import org.junit.Assert.*
import org.junit.Test

class SuperLyricSourceTest {
    private class TestReceiver : Receiver {
        lateinit var callbacks: LyricListener
        var result = Receiver.RegisterResult.OK
        var registerCount = 0
        var unregisterCount = 0
        var retainListener = false
        var duringRegister: () -> Unit = {}
        var replay: () -> LyricView? = { null }
        var stopped: Stop? = null

        override fun register(listener: LyricListener): Receiver.RegisterResult {
            registerCount++
            callbacks = listener
            duringRegister()
            return result
        }

        override fun unregister(listener: LyricListener): Boolean {
            assertSame(callbacks, listener)
            unregisterCount++
            return false // Another listener still owns the shared transport.
        }

        override fun isRegistered(listener: LyricListener) = retainListener && listener === callbacks
        override fun unregisterAll() = error("Must not remove other listeners")
        override fun latest() = replay()
        override fun lastStop() = stopped
    }

    private var translated = false
    private val source = SuperLyricSource { translated }
    private val receiver = TestReceiver()
    private val events = mutableListOf<LyricSnapshot?>()
    private val listener = object : LyricSource.Listener {
        override fun onLyrics(snapshot: LyricSnapshot?) { events.add(snapshot) }
        override fun onSeek(position: Long) = error("SuperLyric supplies its own cursor")
    }
    private val single = Lyric("song", "title", "artist", "", 3000, listOf(
        Line("one\r\nembedded", 100, 200, listOf(Word("one", 100, 190)), "一", null),
    ))
    private val stop = Stop("song", StopReason.STOPPED, "player")
    private fun view(lyric: Lyric = single, index: Int = 0, publisher: String? = "player") =
        LyricView(lyric, index, 150, 1f, PlaybackState.PAUSED, publisher)
    private fun start() = source.start(listener, receiver) { 40 }

    @Test fun replayAndCursorUpdatesReuseDocumentUntilDisplayModeChanges() {
        val lyric = Lyric("song", "title", "artist", "", 3000, single.lines + listOf(
            Line("two\r二", 200, 300, null, "  ", null), Line("three", 300, 400),
            Line("four\n", 400, 500), Line("  ", 500, 600),
        ))
        receiver.replay = { view(lyric) }
        start()
        val first = events.single()!!
        assertEquals(TrackInfo("song", "title", "artist"), first.document.track)
        assertEquals(listOf("one", "two", "three", "four", ""), first.document.lines.map { it.text })
        assertEquals(LyricLine("one", 100, 200, listOf(LyricWord("one", 100, 190))), first.document.lines.first())
        assertEquals(LyricCursor.Indexed(0, 150), first.cursor)
        for (index in listOf(2, -1, 1)) {
            receiver.callbacks.onLyric(view(lyric, index))
            assertSame(first.document, events.last()!!.document)
            assertEquals(LyricCursor.Indexed(index, 150), events.last()!!.cursor)
        }
        translated = true
        receiver.callbacks.onLyric(view(lyric, 1))
        assertEquals(listOf("一", "二", "three", "four\n", ""), events.last()!!.document.lines.map { it.text })
    }

    @Test fun singleLineKeepsTimingAndUnknownPublisherAndInvalidIndexIsNotStop() {
        start()
        receiver.callbacks.onLyric(view(publisher = null))
        assertEquals(LyricCursor.Single(LyricLine("one", 100, 200, listOf(LyricWord("one", 100, 190)))),
            events.single()!!.cursor)
        for (index in listOf(-1, 1)) {
            receiver.callbacks.onLyric(LyricView(single, index, 0, 1f, null, null))
            assertEquals(LyricCursor.Single(LyricLine("")), events.last()!!.cursor)
        }
        receiver.callbacks.onStop(Stop("previous", StopReason.STOPPED))
        assertEquals(3, events.size)
        receiver.callbacks.onStop(stop)
        assertNull(events.last())
    }

    @Test fun lateStopsCannotClearAnotherTrackOrPublisherButMissingFieldsAreUnknown() {
        start()
        val callbacks = receiver.callbacks
        for (accepted in listOf(stop, Stop(null, StopReason.CLEARED, "player"), Stop(" ", StopReason.ERROR))) {
            callbacks.onLyric(view())
            val count = events.size
            callbacks.onStop(Stop("previous", StopReason.STOPPED))
            callbacks.onStop(Stop("song", StopReason.PROCESS_DIED, "other"))
            callbacks.onStop(Stop(null, StopReason.PROCESS_DIED, "other"))
            assertEquals(count, events.size)
            callbacks.onStop(accepted)
            assertEquals(count + 1, events.size)
            assertNull(events.last())
        }
    }

    @Test fun synchronousReplayAndReentrantUpdatesStayOrderedAndAreNotReplayedTwice() {
        receiver.duringRegister = {
            receiver.callbacks.onLyric(view())
            receiver.callbacks.onStop(stop)
            assertTrue(events.isEmpty())
        }
        var replayed = false
        receiver.replay = { replayed = true; view() }
        source.start(object : LyricSource.Listener by listener {
            override fun onLyrics(snapshot: LyricSnapshot?) {
                events.add(snapshot)
                if (events.size == 1) receiver.callbacks.onLyric(view(index = -1))
            }
        }, receiver) { 40 }
        start()
        assertEquals(1, receiver.registerCount)
        assertFalse(replayed)
        assertEquals(listOf("one", null, ""), events.map { (it?.cursor as? LyricCursor.Single)?.line?.text })
    }

    @Test fun liveStopSuppressesStaleReplay() {
        receiver.replay = { receiver.callbacks.onStop(stop); view() }
        start()
        assertNull(events.single())
    }

    @Test fun liveLyricSuppressesStaleReplay() {
        receiver.replay = { receiver.callbacks.onLyric(view()); view(index = -1) }
        start()
        assertEquals("one", (events.single()!!.cursor as LyricCursor.Single).line.text)
    }

    @Test fun replaysLastStopWhenNoLyricIsAvailable() {
        receiver.stopped = stop
        start()
        assertNull(events.single())
    }

    @Test fun rejectsNonV4BeforeRegisteringAndDropsCallbacksIfTransportChanges() {
        for (version in listOf(0, 37, 50)) {
            assertThrows(IllegalStateException::class.java) {
                SuperLyricSource { false }.start(listener, receiver) { version }
            }
        }
        assertEquals(0, receiver.registerCount)
        receiver.duringRegister = { receiver.callbacks.onLyric(view()) }
        assertThrows(IllegalStateException::class.java) {
            source.start(listener, receiver) { if (receiver.registerCount == 0) 40 else 0 }
        }
        assertTrue(events.isEmpty())
        assertEquals(1, receiver.unregisterCount)
    }

    @Test fun registrationRejectionOrExceptionDropsBufferedAndLateCallbacks() {
        receiver.result = Receiver.RegisterResult.REJECTED_QUOTA
        for (throws in listOf(false, true)) {
            receiver.duringRegister = {
                receiver.callbacks.onLyric(view())
                receiver.callbacks.onStop(stop)
                if (throws) error("registration failed")
            }
            assertThrows(IllegalStateException::class.java) {
                SuperLyricSource { false }.start(listener, receiver) { 40 }
            }
            receiver.callbacks.onLyric(view())
            receiver.callbacks.onStop(stop)
            assertTrue(events.isEmpty())
        }
        assertEquals(2, receiver.unregisterCount)
    }

    @Test fun closeDuringRegistrationDropsPendingAndRetriesAfterRegisterReturns() {
        receiver.duringRegister = {
            receiver.callbacks.onLyric(view())
            assertFalse(source.stop())
        }
        start()
        assertTrue(events.isEmpty())
        assertTrue(source.stop())
        assertEquals(1, receiver.unregisterCount)
    }

    @Test fun stopIsIdempotentAndRetainsOnlyOurListenerForRetry() {
        start()
        receiver.retainListener = true
        assertFalse(source.stop())
        receiver.callbacks.onLyric(view())
        assertTrue(events.isEmpty())
        receiver.retainListener = false
        assertTrue(source.stop())
        assertTrue(source.stop())
        assertEquals(2, receiver.unregisterCount)
    }

    @Test fun stopBeforeStartDoesNotProbeService() {
        assertTrue(source.stop())
        source.start(listener, receiver) { error("source already closed") }
        assertEquals(0, receiver.registerCount)
    }
}
