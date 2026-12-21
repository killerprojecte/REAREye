package hk.uwu.reareye.hook.scopes.subscreencenter.modules.rearwidget

import android.graphics.Bitmap
import android.graphics.Rect
import android.view.PixelCopy
import android.view.View

/** Sample the displayed frame, never redraw a live MAML tree or read back its source textures. */
internal class PanelColorSampler(
    private val current: (View) -> Card?,
    private val apply: (View, Card, Int) -> Unit,
    private val onFailure: (String) -> Unit,
) : AutoCloseable {
    class Card(val widget: Any, val view: View) {
        fun matches(other: Card?) = widget === other?.widget && view === other.view
    }

    private val pending = mutableMapOf<View, Card>()
    @Volatile private var closed = false

    // Called on the host main thread, including the callback after a cache write.
    fun deferIfNeeded(panel: View): Boolean {
        val card = current(panel)
        if (card == null) {
            pending.remove(panel)
            return false
        }
        if (closed || card.matches(pending[panel])) return true
        pending.remove(panel)
        if (!panel.isAttachedToWindow) return true
        pending[panel] = card
        // The host may select the next card before the final animation frame is submitted.
        panel.postOnAnimation {
            if (!isCurrent(panel, card)) return@postOnAnimation
            val view = card.view
            val rect = view.windowRect()
            val width = rect.width() / 10
            val height = rect.height() / 10
            if (width < 20 || height < 20 || !view.isShown) {
                pending.remove(panel)
                return@postOnAnimation
            }
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                val request = PixelCopy.Request.Builder.ofWindow(view)
                    .setSourceRect(Rect(rect))
                    .setDestinationBitmap(bitmap)
                    .build()
                PixelCopy.request(request, panel.context.mainExecutor) { result ->
                    try {
                        if (!isCurrent(panel, card)) return@request
                        pending.remove(panel)
                        if (result.status != PixelCopy.SUCCESS) {
                            onFailure("PixelCopy status=${result.status}")
                        } else if (view.isShown && view.windowRect() == rect) {
                            panelDarkMask(bitmap)?.let { apply(panel, card, it) }
                        }
                    } catch (e: ReflectiveOperationException) {
                        onFailure("Cannot apply host color mask: ${e.cause ?: e}")
                    } finally {
                        bitmap.recycle()
                    }
                }
            } catch (e: IllegalArgumentException) {
                // The window surface can disappear between layout and submission.
                pending.remove(panel)
                bitmap.recycle()
                onFailure("PixelCopy: ${e.message}")
            }
        }
        return true
    }

    private fun isCurrent(panel: View, card: Card): Boolean {
        if (closed || pending[panel] !== card) return false
        if (panel.isAttachedToWindow && card.matches(current(panel))) return true
        pending.remove(panel)
        return false
    }

    private fun View.windowRect(): Rect {
        val position = IntArray(2)
        getLocationInWindow(position)
        return Rect(position[0], position[1], position[0] + width, position[1] + height)
    }

    override fun close() {
        closed = true
    }
}

/** SmartAssistantPanel's four luminance regions, sampling strides and dark-view bits. */
internal fun panelDarkMask(bitmap: Bitmap): Int? {
    val w = bitmap.width
    val h = bitmap.height
    val pixels = IntArray(w * h)
    bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
    fun brightness(left: Float, top: Float, right: Float, bottom: Float, stride: Int = 1): Int {
        var total = 0
        var count = 0
        for (y in (top * h).toInt() until (bottom * h).toInt() step stride) {
            for (x in (left * w).toInt() until (right * w).toInt() step stride) {
                val rgb = pixels[y * w + x]
                total += (299 * (rgb shr 16 and 255) + 587 * (rgb shr 8 and 255) + 114 * (rgb and 255)) / 1000
                count++
            }
        }
        return total / count
    }
    val overall = brightness(0f, 0f, 1f, 1f, 10)
    if (overall == 0) return null
    var mask = if (overall < 128) 1 else 0
    if (brightness(.77f, .03f, .95f, .21f) < 128) mask = mask or 2
    if (brightness(.93f, .21f, .98f, .80f) < 128) mask = mask or 4
    if (brightness(.35f, .95f, .95f, 1f) < 128) mask = mask or 8
    return mask
}
