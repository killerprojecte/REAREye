package hk.uwu.reareye.hook.scopes.subscreencenter.modules.lyrics

import hk.uwu.reareye.hook.support.YLog
import hk.uwu.reareye.lyrics.LyricSnapshot
import hk.uwu.reareye.lyrics.LyricSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/** One subscriber for the process, independent of how many templates are currently visible. */
internal class LyricSession(private val takeOver: () -> Boolean) : LyricSource.Listener {
    private val job = SupervisorJob()
    val scope = CoroutineScope(job + Dispatchers.Main.immediate)
    private val bindings = ConcurrentHashMap<Any, MusicControlBinding>()
    private var source: LyricSource? = null
    @Volatile var current: LyricSnapshot? = null
        private set

    fun start(provider: LyricSource) {
        source = provider
        runCatching { provider.start(this) }.onFailure { YLog.error("Cannot start lyric source", it) }
    }

    override fun onLyrics(snapshot: LyricSnapshot?) {
        scope.launch {
            current = snapshot
            bindings.values.forEach { render(it) }
        }
    }

    private fun render(binding: MusicControlBinding) {
        runCatching { binding.show(current) }.onFailure { YLog.error("Cannot display lyrics", it) }
    }

    override fun onSeek(position: Long) {
        scope.launch {
            bindings.values.forEach { binding ->
                runCatching { binding.refresh(position) }.onFailure { YLog.error("Cannot seek lyrics", it) }
            }
        }
    }

    operator fun get(element: Any?) = element?.let { bindings[it] }

    fun attach(element: Any): MusicControlBinding {
        val binding = bindings.computeIfAbsent(element) { MusicControlBinding(it, takeOver) }
        scope.launch { render(binding) }
        return binding
    }

    fun detach(element: Any) {
        val binding = bindings[element] ?: return
        binding.close()
        bindings.remove(element, binding)
    }

    fun stop(): Boolean {
        job.cancel()
        if (runCatching { source?.stop() != false }.onFailure { YLog.error(it) }.getOrDefault(false)) source = null
        val joined = runBlocking { withTimeoutOrNull(1500L) { job.join() } } != null
        current = null
        bindings.keys.forEach { runCatching { detach(it) }.onFailure { YLog.error(it) } }
        return joined && bindings.isEmpty() && source == null
    }
}
