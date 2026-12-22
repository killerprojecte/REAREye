package hk.uwu.reareye.lyrics

import com.hchen.superlyricapi.LyricListener
import com.hchen.superlyricapi.LyricView
import com.hchen.superlyricapi.Receiver
import com.hchen.superlyricapi.SuperLyric
import com.hchen.superlyricapi.model.Line
import com.hchen.superlyricapi.model.Lyric
import com.hchen.superlyricapi.model.Stop

internal class SuperLyricSource(private val showTranslation: () -> Boolean) : LyricSource {
    private val lock = Any()
    private var receiver: Receiver? = null
    private var listener: LyricSource.Listener? = null
    private var registering = false
    private var closed = false
    private var delivering = false
    private val pending = ArrayDeque<(LyricSource.Listener) -> Unit>()

    private var publisher: String? = null
    private var lyric: Lyric? = null
    private var translated = false
    private lateinit var document: LyricDocument

    private val callbacks = object : LyricListener {
        override fun onLyric(view: LyricView) = enqueue { it.onLyrics(snapshot(view)) }

        override fun onStop(stop: Stop) = enqueue {
            if (publisher.matchesKnown(stop.publisher) && lyric?.id.matchesKnown(stop.id)) {
                publisher = null
                lyric = null
                it.onLyrics(null)
            }
        }
    }

    override fun start(listener: LyricSource.Listener) =
        start(listener, SuperLyric.receiver(), SuperLyric::serverApiVersion)

    internal fun start(listener: LyricSource.Listener, receiver: Receiver, apiVersion: () -> Int) {
        synchronized(lock) {
            if (closed || this.listener != null) return
            this.listener = listener
            registering = true
        }
        var success = false
        try {
            // The SDK also probes an older transport, which reports version 0.
            check(apiVersion() in 40..49) { "SuperLyric 4 service unavailable" }
            synchronized(lock) {
                if (closed) return
                this.receiver = receiver
            }
            val result = receiver.register(callbacks)
            check(result == Receiver.RegisterResult.OK) { "SuperLyric registration failed: $result" }

            // Additional listeners may not get an initial FULL. A live event always wins a slow pull.
            if (synchronized(lock) { !closed && pending.isEmpty() }) replay(receiver)
            check(apiVersion() in 40..49) { "SuperLyric service changed during registration" }
            success = true
        } finally {
            val cleanup = synchronized(lock) {
                registering = false
                if (!success) closed = true
                if (!closed) drain()
                closed
            }
            if (cleanup) stop()
        }
    }

    private fun replay(receiver: Receiver) {
        val view = runCatching { receiver.latest() }.getOrNull()
        val stop = if (view == null) runCatching { receiver.lastStop() }.getOrNull() else null
        synchronized(lock) {
            if (closed || pending.isNotEmpty()) return
            if (view != null) callbacks.onLyric(view) else stop?.let(callbacks::onStop)
        }
    }

    private fun enqueue(event: (LyricSource.Listener) -> Unit) = synchronized(lock) {
        if (closed) return@synchronized
        pending.addLast(event)
        if (!registering) drain()
    }

    // Synchronous and reentrant callbacks must stay in arrival order until registration succeeds.
    private fun drain() {
        if (delivering) return
        delivering = true
        try {
            while (pending.isNotEmpty()) pending.removeFirst()(listener ?: return)
        } finally {
            delivering = false
        }
    }

    override fun stop(): Boolean {
        val active = synchronized(lock) {
            closed = true
            listener = null
            pending.clear()
            if (registering) return false // start() will retry when the SDK finishes adding us.
            receiver ?: return true
        }
        val removed = runCatching {
            active.unregister(callbacks) // false also means other listeners still use the transport.
            !active.isRegistered(callbacks)
        }.getOrDefault(false)
        if (removed) synchronized(lock) { receiver = null }
        return removed
    }

    private fun snapshot(view: LyricView): LyricSnapshot {
        val translate = showTranslation()
        val next = view.lyric
        if (lyric !== next || translated != translate) {
            document = LyricDocument(
                TrackInfo(next.id, next.title, next.artist),
                next.lines.map { it.displayLine(translate) },
            )
            lyric = next
            translated = translate
        }
        publisher = view.publisher
        val cursor = if (document.lines.size > 1) {
            LyricCursor.Indexed(view.index, view.position)
        } else {
            LyricCursor.Single(document.lines.getOrNull(view.index) ?: LyricLine(""))
        }
        return LyricSnapshot(document, cursor)
    }
}

private fun String?.matchesKnown(other: String?) = isNullOrBlank() || other.isNullOrBlank() || this == other

private fun Line.displayLine(translate: Boolean): LyricLine {
    val original = text.replace("\r\n", "\n").replace('\r', '\n')
    val display = if (translate) {
        translation?.takeIf { it.isNotBlank() }
            ?: original.substringAfter('\n', "").substringBefore('\n').ifBlank { original }
    } else original.substringBefore('\n')
    return LyricLine(display.ifBlank { "" }, start, end, words.orEmpty().map { LyricWord(it.text, it.start, it.end) })
}
