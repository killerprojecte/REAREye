package hk.uwu.reareye.hook.scopes.subscreencenter.modules.rearwidget

import android.graphics.Bitmap
import android.view.View
import hk.uwu.reareye.hook.scopes.subscreencenter.modules.hardwareImageSources
import hk.uwu.reareye.hook.scopes.subscreencenter.modules.withSoftwareImageBitmaps
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Called on the UI thread. Only the immutable bitmap readback runs off-thread. */
internal class PanelColorSampler(
    private val currentView: (View) -> View?,
    private val sample: (View) -> Unit,
    private val onFailure: (Exception) -> Unit,
    private val worker: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val pending = mutableMapOf<View, Request>()
    private class Request(val view: View, val sources: Set<Bitmap>, val job: Job)

    fun deferIfNeeded(panel: View): Boolean {
        val view = currentView(panel)
        val sources = view?.hardwareImageSources().orEmpty()
        val previous = pending[panel]
        if (previous != null) {
            if (previous.view === view && previous.sources == sources) return true
            pending.remove(panel)
            previous.job.cancel()
        }
        if (view == null || sources.isEmpty()) return false

        val job = scope.launch {
            try {
                val copies = withContext(worker) {
                    sources.associateWith { source ->
                        ensureActive()
                        checkNotNull(source.copy(Bitmap.Config.ARGB_8888, false)) {
                            "Unable to copy panel bitmap"
                        }
                    }
                }
                if (!panel.isAttachedToWindow || currentView(panel) !== view) return@launch
                // A new image may have arrived during readback. Reschedule it rather than
                // drawing an unprepared image or copying it on the UI thread.
                pending.remove(panel)
                if (!view.withSoftwareImageBitmaps(copies::get) { sample(panel) }) {
                    deferIfNeeded(panel)
                }
            } catch (e: Exception) {
                ensureActive()
                onFailure(e)
            } finally {
                if (pending[panel]?.job === coroutineContext[Job]) pending.remove(panel)
            }
        }
        pending[panel] = Request(view, sources, job)
        return true
    }

    override fun close() = scope.cancel()
}
