package hk.uwu.reareye.hook.scopes.subscreencenter.modules.lyrics

import android.media.MediaMetadata
import hk.uwu.reareye.lyrics.LyricCursor
import hk.uwu.reareye.lyrics.LyricDocument
import hk.uwu.reareye.lyrics.LyricFrame
import hk.uwu.reareye.lyrics.LyricSnapshot
import hk.uwu.reareye.lyrics.TrackInfo

/** The session owns the song. A binding owns only one host element's output and pending tick. */
internal class MusicControlBinding(
    private val element: Any,
    private val takeOver: () -> Boolean,
) {
    private val host = MusicControlHost(element)
    private enum class Mode { IDLE, NATIVE, TIMED, DIRECT, FALLBACK }
    @Volatile private var mode = Mode.IDLE
    private var document: LyricDocument? = null
    // An initial header and its asynchronously converted document share the same track instance.
    private var rejected: TrackInfo? = null
    private var pending: LyricFrame? = null
    @Volatile private var displayed: LyricFrame? = null
    private var aod: AodLyricFrames? = null
    private var closed = false

    val words get() = displayed?.words?.takeIf { it.isNotEmpty() }
    val ownsLyrics get() = mode == Mode.TIMED || mode == Mode.DIRECT
    val protectsReset get() = ownsLyrics || mode == Mode.FALLBACK
    val metadata get() = host.metadata

    @Synchronized
    fun prepareMetadata(incoming: MediaMetadata, current: LyricSnapshot?, skip: Boolean, remove: Boolean): MediaMetadata? {
        val previous = host.metadata
        val track = current?.document?.track
        if (track != null && incoming.belongsTo(track)) {
            rejected = null
        } else if (track != null && previous != null && previous.belongsTo(track) &&
            !previous.description.mediaId.isNullOrBlank() && !incoming.description.mediaId.isNullOrBlank() &&
            previous.description.mediaId != incoming.description.mediaId) {
            // The controller changed tracks before the provider. Ignore late rows from the old track.
            rejected = track
        }
        val title = track?.takeUnless { it === rejected }?.title
        val result = incoming.forMusicControl(previous, skip, title, remove) ?: return null
        if (previous != null && !previous.sameTrack(result)) release()
        return result
    }

    @Synchronized
    fun show(snapshot: LyricSnapshot?) {
        if (closed) return
        if (snapshot == null) {
            rejected = null
            release()
            return
        }
        val next = snapshot.document
        if (next.track === rejected) return
        rejected = null
        val cursor = snapshot.cursor
        val target = when (cursor) {
            LyricCursor.Timeline -> when {
                next.lines.isEmpty() -> Mode.IDLE
                takeOver() -> Mode.TIMED
                else -> Mode.NATIVE
            }
            is LyricCursor.Single -> if (cursor.fallback) Mode.FALLBACK else Mode.DIRECT
            is LyricCursor.Indexed -> Mode.DIRECT
        }
        if (target == Mode.FALLBACK && host.hasNativeLyrics && mode != Mode.NATIVE) {
            // MAML has already written its own lyrics. Do not clear them when yielding the fallback.
            if (mode == Mode.FALLBACK) release(clearFrame = false)
            return
        }
        if (target != mode || document !== next) {
            release()
            if (target == Mode.IDLE) return
            if (target == Mode.TIMED) host.startTicker(::flush)
            if (target == Mode.TIMED || target == Mode.DIRECT) host.clearNative()
            if (target == Mode.NATIVE && !host.installNative(next)) return
            mode = target
            document = next
            if (mode == Mode.TIMED) host.reschedule(0)
        } else if (mode == Mode.NATIVE && !host.hasNativeLyrics) {
            host.installNative(next)
        }
        when (cursor) {
            LyricCursor.Timeline -> refresh()
            is LyricCursor.Indexed -> display(next.timeline.frameOf(cursor))
            is LyricCursor.Single -> display(LyricFrame(current = cursor.line.text, words = cursor.line.words))
        }
    }

    /** MAML updates duration and position itself. Only shorten its next wake-up at a line boundary. */
    @Synchronized
    fun refresh(seek: Long? = null) {
        if (mode != Mode.TIMED) return
        val active = document ?: return
        if (!takeOver()) {
            release()
            if (host.installNative(active)) {
                mode = Mode.NATIVE
                document = active
            }
            return
        }
        val timeline = active.timeline
        val position = seek ?: host.position ?: return
        val offset = host.offset
        val frame = timeline.frameAt(position, offset)
        if (frame != (pending ?: displayed)) {
            pending = frame
            host.request(frame, displayed)
        }
        if (!host.isPlaying) return
        val interval = host.interval
        val delay = timeline.nextDelay(position, offset, interval)
        if (delay < interval) host.reschedule(delay)
    }

    @Synchronized
    private fun flush() {
        val frame = pending ?: return
        pending = null
        host.publish(frame, displayed)
        displayed = frame
    }

    private fun display(frame: LyricFrame) {
        if (frame == displayed) return
        host.publish(frame, displayed)
        host.request(frame, displayed)
        displayed = frame
    }

    @Synchronized
    fun updateAod(frames: AodLyricFrames?, wordMode: Boolean = false) {
        val active = frames?.takeIf { !closed && it.needed(element, if (wordMode) words else null) }
        if (active === aod) return
        aod?.stop(element)
        active?.start(element)
        aod = active
    }

    @Synchronized
    fun reset(current: LyricSnapshot?) {
        // onClientChange also precedes the first metadata callback of a newly created element.
        val old = host.metadata
        if (old != null) rejected = current?.document?.track?.takeIf { old.belongsTo(it) }
        release()
    }

    private fun release(clearFrame: Boolean = true) {
        val old = mode
        mode = Mode.IDLE
        document = null
        pending = null
        host.stopTicker()
        if (old == Mode.NATIVE) host.clearNative()
        if (clearFrame && old != Mode.IDLE) display(LyricFrame())
        displayed = null
    }

    @Synchronized
    fun close() {
        closed = true
        updateAod(null)
        release()
    }
}
