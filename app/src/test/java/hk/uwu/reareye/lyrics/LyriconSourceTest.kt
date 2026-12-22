package hk.uwu.reareye.lyrics

import io.github.proify.lyricon.lyric.model.RichLyricLine
import io.github.proify.lyricon.lyric.model.Song
import io.github.proify.lyricon.subscriber.ActivePlayerListener
import io.github.proify.lyricon.subscriber.ConnectionListener
import io.github.proify.lyricon.subscriber.LyriconSubscriber
import io.github.proify.lyricon.subscriber.SubscriberInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

class LyriconSourceTest {
    private val subscriber = Subscriber()
    private val snapshots = mutableListOf<LyricSnapshot?>()
    private val seeks = mutableListOf<Long>()
    private val listener = object : LyricSource.Listener {
        override fun onLyrics(snapshot: LyricSnapshot?) { snapshots += snapshot }
        override fun onSeek(position: Long) { seeks += position }
    }
    private val song = Song("id", "Title", "Artist", lyrics = listOf(RichLyricLine(begin = 201, text = "line")))
    private val pending = ArrayDeque<Continuation<List<LyricLine>>>()
    private var requests = 0
    private val source = LyriconSource({ subscriber }, CoroutineScope(Dispatchers.Unconfined), { true }, { requests++ }) {
        // Deliberately non-cancellable: a late result must be rejected even if conversion completes.
        suspendCoroutine { pending.addLast(it) }
    }

    @Test fun successfulConnectionAndReconnectSuppressCentralFallback() {
        source.start(listener)
        val connection = subscriber.connection
        connection.onConnected(subscriber)
        connection.onConnectTimeout(subscriber)
        assertEquals(0, requests)
        connection.onDisconnected(subscriber)
        assertEquals(listOf("register", "register"), subscriber.calls)
        connection.onReconnected(subscriber)
        connection.onConnectTimeout(subscriber)
        assertEquals(0, requests)
        assertTrue(source.stop())
    }

    @Test fun queuedTimeoutIsDiscardedWhenConnectionSucceedsOrHandshakeChanges() {
        val dispatcher = StandardTestDispatcher()
        val client = LyriconSource({ subscriber }, CoroutineScope(dispatcher), { true }, { requests++ }) { emptyList() }
        client.start(listener)
        val connection = subscriber.connection
        connection.onConnectTimeout(subscriber)
        connection.onConnected(subscriber)
        connection.onDisconnected(subscriber)
        dispatcher.scheduler.runCurrent()
        assertEquals(0, requests)
        assertEquals(listOf("register", "register"), subscriber.calls)
        connection.onConnectTimeout(subscriber)
        connection.onReconnected(subscriber)
        dispatcher.scheduler.runCurrent()
        assertEquals(0, requests)
        connection.onDisconnected(subscriber)
        dispatcher.scheduler.runCurrent()
        connection.onConnectTimeout(subscriber)
        dispatcher.scheduler.runCurrent()
        assertEquals(1, requests)
        assertTrue(client.stop())
    }

    @Test fun timeoutRequestsOnceAndStoppedSubscriberCannotRestartCentral() {
        source.start(listener)
        val connection = subscriber.connection
        connection.onConnectTimeout(subscriber)
        connection.onConnectTimeout(subscriber)
        assertEquals(1, requests)
        assertEquals(listOf("register"), subscriber.calls)
        connection.onReconnected(subscriber)
        connection.onDisconnected(subscriber)
        assertTrue(source.stop())
        connection.onConnectTimeout(subscriber)
        connection.onDisconnected(subscriber)
        assertEquals(1, requests)
        assertEquals(listOf("register", "register", "unregister", "destroy"), subscriber.calls)
    }

    @Test fun metadataArrivesBeforeConversionAndTimedRowsSupersedeFallback() {
        source.start(listener)
        val player = subscriber.player
        player.onSongChanged(song)
        val initial = snapshots.single()!!
        assertEquals(TrackInfo("id", "Title", "Artist"), initial.document.track)
        assertTrue(initial.document.lines.isEmpty())
        player.onReceiveText("line\r\n翻译")
        assertSame(initial.document, snapshots.last()!!.document)
        assertEquals(LyricCursor.Single(LyricLine("翻译"), fallback = true), snapshots.last()!!.cursor)
        pending.removeFirst().resume(listOf(LyricLine("line", 201)))
        player.onReceiveText("ignored")
        player.onSeekTo(1031)
        assertEquals(3, snapshots.size)
        assertEquals(LyricCursor.Timeline, snapshots.last()!!.cursor)
        assertEquals("line", snapshots.last()!!.document.lines.single().text)
        assertEquals(listOf(1031L), seeks)
        assertTrue(source.stop())
    }

    @Test fun emptyConversionKeepsTextAndSongRemovalClearsItsTitle() {
        source.start(listener)
        val player = subscriber.player
        player.onSongChanged(song)
        player.onReceiveText("plain")
        val fallback = snapshots.last()
        pending.removeFirst().resume(emptyList())
        assertSame(fallback, snapshots.last())
        player.onSongChanged(null)
        assertNull(snapshots.last())
        player.onReceiveText("text only")
        assertNull(snapshots.last()!!.document.track.title)
        assertEquals(LyricCursor.Single(LyricLine("text only"), fallback = true), snapshots.last()!!.cursor)
        assertTrue(source.stop())
    }

    @Test fun songChangeProviderLossAndStopInvalidatePendingResults() {
        source.start(listener)
        val player = subscriber.player
        player.onSongChanged(song)
        player.onSongChanged(Song(name = "New"))
        player.onReceiveText("new text")
        pending.removeFirst().resume(listOf(LyricLine("old")))
        assertEquals("New", snapshots.last()!!.document.track.title)
        assertEquals(LyricCursor.Single(LyricLine("new text"), fallback = true), snapshots.last()!!.cursor)

        player.onSongChanged(song)
        player.onActiveProviderChanged(null)
        pending.removeFirst().resume(listOf(LyricLine("lost")))
        assertNull(snapshots.last())

        player.onSongChanged(song)
        assertTrue(source.stop())
        assertTrue(source.stop())
        val count = snapshots.size
        pending.removeFirst().resume(listOf(LyricLine("late")))
        player.onSongChanged(null)
        player.onSeekTo(12)
        assertEquals(count, snapshots.size)
        assertTrue(seeks.isEmpty())
        assertEquals(listOf("register", "unregister", "destroy"), subscriber.calls)
    }

    private class Subscriber : LyriconSubscriber {
        lateinit var player: ActivePlayerListener
        val calls = mutableListOf<String>()
        override val subscriberInfo: SubscriberInfo get() = error("Unused")
        lateinit var connection: ConnectionListener
        override fun addConnectionListener(listener: ConnectionListener) { connection = listener }
        override fun removeConnectionListener(listener: ConnectionListener) = Unit
        override fun subscribeActivePlayer(listener: ActivePlayerListener): Boolean {
            player = listener
            return true
        }
        override fun unsubscribeActivePlayer(listener: ActivePlayerListener) = listener === player
        override fun register() { calls += "register" }
        override fun unregister() { calls += "unregister" }
        override fun destroy() { calls += "destroy" }
    }
}
