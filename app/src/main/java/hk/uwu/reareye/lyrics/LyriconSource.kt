package hk.uwu.reareye.lyrics

import android.content.Context
import hk.uwu.reareye.hook.support.YLog
import io.github.proify.lyricon.lyric.model.Song
import io.github.proify.lyricon.subscriber.ConnectionListener
import io.github.proify.lyricon.subscriber.LyriconFactory
import io.github.proify.lyricon.subscriber.LyriconSubscriber
import io.github.proify.lyricon.subscriber.ProviderInfo
import io.github.proify.lyricon.subscriber.SimpleActivePlayerListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

internal class LyriconSource(
    private val createSubscriber: () -> LyriconSubscriber,
    private val scope: CoroutineScope,
    private val showTranslation: () -> Boolean,
    private val requestCentral: () -> Unit,
    private val parse: suspend (Song) -> List<LyricLine>,
) : LyricSource {
    constructor(
        context: Context,
        scope: CoroutineScope,
        displayMode: () -> Int,
        showArtist: () -> Boolean,
        showTranslation: () -> Boolean,
        wordMode: Int,
    ) : this(
        createSubscriber = { LyriconFactory.createSubscriber(context) },
        scope = scope,
        showTranslation = showTranslation,
        requestCentral = { LyriconCentralFallback.request(context) },
        parse = { song ->
            withContext(Dispatchers.Default) {
                LyricParser.lines(song, displayMode(), showArtist(), wordMode)
            }
        },
    )

    private var subscriber: LyriconSubscriber? = null
    private var registration: Job? = null

    @Synchronized
    override fun start(listener: LyricSource.Listener) {
        check(subscriber == null) { "Lyricon is already registered" }
        val client = createSubscriber()
        subscriber = client
        val job = SupervisorJob(scope.coroutineContext[Job])
        registration = job
        try {
            val player = Player(scope + job, listener)
            client.addConnectionListener(player)
            check(client.subscribeActivePlayer(player)) { "Lyricon subscription failed" }
            client.register()
        } catch (failure: Throwable) {
            stop()
            throw failure
        }
    }

    @Synchronized
    override fun stop(): Boolean {
        val client = subscriber ?: return true
        // Invalidate queued binder events and any pending conversion before disconnecting.
        registration?.cancel()
        registration = null
        val disconnected = runCatching { client.unregister() }
            .onFailure { YLog.error("Failed to unregister Lyricon", it) }
        val destroyed = runCatching { client.destroy() }
            .onFailure { YLog.error("Failed to destroy Lyricon", it) }
        if (disconnected.isFailure || destroyed.isFailure) return false
        subscriber = null
        return true
    }

    /** Each registration owns its handshake; playback events are serialized on the main scope. */
    private inner class Player(
        private val events: CoroutineScope,
        private val listener: LyricSource.Listener,
    ) : SimpleActivePlayerListener, ConnectionListener {
        // Binder success can arrive while a timeout is queued on the main thread.
        private val pendingHandshake = AtomicReference<Any?>(Any())
        private var provider: ProviderInfo? = null
        private var document: LyricDocument? = null
        private var conversion: Job? = null

        override fun onConnected(subscriber: LyriconSubscriber) {
            pendingHandshake.set(null)
        }

        override fun onReconnected(subscriber: LyriconSubscriber) = onConnected(subscriber)

        override fun onDisconnected(subscriber: LyriconSubscriber) {
            val handshake = Any()
            pendingHandshake.set(handshake)
            events.launch {
                if (pendingHandshake.get() !== handshake) return@launch
                provider = null
                clear()
                // Probe again after binder death; a replacement Central may already be available.
                runCatching { subscriber.register() }
                    .onFailure { YLog.error("Cannot reconnect to Lyricon Central", it) }
            }
        }

        override fun onConnectTimeout(subscriber: LyriconSubscriber) {
            val handshake = pendingHandshake.get() ?: return
            events.launch {
                if (!pendingHandshake.compareAndSet(handshake, null)) return@launch
                // The SDK has exhausted its retries. CENTRAL_BOOT_COMPLETED will reconnect it.
                runCatching { requestCentral() }
                    .onFailure { YLog.error("Cannot request bundled Lyricon Central", it) }
            }
        }

        override fun onActiveProviderChanged(providerInfo: ProviderInfo?) {
            events.launch {
                if (provider != providerInfo || providerInfo == null) {
                    provider = providerInfo
                    if (document != null) clear()
                }
            }
        }

        private fun clear() {
            conversion?.cancel()
            document = null
            listener.onLyrics(null)
        }

        override fun onSongChanged(song: Song?) {
            events.launch {
                if (song == null) return@launch clear()
                conversion?.cancel()
                conversion = coroutineContext.job
                // Don't wait for a full document to make the title available to metadata updates.
                val track = TrackInfo(song.id, song.name, song.artist)
                publish(LyricDocument(track, emptyList()))
                if (song.lyrics.isNullOrEmpty()) return@launch
                val lines = try {
                    parse(song)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    YLog.error("Failed to convert Lyricon lyrics", failure)
                    return@launch
                }
                ensureActive()
                // A text event may have arrived while parsing. Only timed rows supersede it.
                if (lines.isNotEmpty()) publish(LyricDocument(track, lines))
            }
        }

        private fun publish(value: LyricDocument) {
            document = value
            listener.onLyrics(LyricSnapshot(value, LyricCursor.Timeline))
        }

        override fun onReceiveText(text: String?) {
            if (text == null) return
            events.launch {
                val current = document ?: LyricDocument(TrackInfo(null, null, null), emptyList()).also { document = it }
                if (current.lines.isNotEmpty()) return@launch
                val rows = text.lines()
                val selected = if (showTranslation()) rows.getOrNull(1)?.takeIf { it.isNotBlank() } else null
                val line = LyricLine(selected ?: rows.first())
                listener.onLyrics(LyricSnapshot(current, LyricCursor.Single(line, fallback = true)))
            }
        }

        override fun onSeekTo(position: Long) {
            events.launch { listener.onSeek(position) }
        }
    }
}
