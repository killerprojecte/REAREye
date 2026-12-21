package hk.uwu.reareye.hook.scopes.subscreencenter.modules

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView

internal fun View.drawOnSoftwareCanvas(canvas: Canvas) {
    check(withSoftwareImageBitmaps { draw(canvas) }) { "Unable to copy hardware preview bitmap" }
}

/** Temporarily make ImageViews drawable on a software Canvas without replacing live drawables. */
internal fun View.withSoftwareImageBitmaps(draw: () -> Unit): Boolean {
    val swaps = mutableListOf<BitmapSwap>()
    try {
        val ready = visitHardwareImages { image, source ->
            val copy = source.copy(Bitmap.Config.ARGB_8888, false) ?: return@visitHardwareImages false
            image.mutate()
            swaps.add(BitmapSwap(image, source, copy))
            image.setBitmap(copy)
            true
        }
        if (!ready) return false
        draw()
        return true
    } finally {
        for ((drawable, original, copy) in swaps) {
            // A callback during drawing may already have supplied a newer bitmap.
            if (drawable.bitmap === copy) drawable.setBitmap(original)
        }
    }
}

private data class BitmapSwap(val drawable: BitmapDrawable, val original: Bitmap, val copy: Bitmap)

private fun View.visitHardwareImages(visit: (BitmapDrawable, Bitmap) -> Boolean): Boolean {
    if (visibility != View.VISIBLE && animation == null) return true
    if (this is ImageView) {
        val image = drawable as? BitmapDrawable ?: return true
        val source = image.bitmap ?: return true
        if (source.config == Bitmap.Config.HARDWARE) return visit(image, source)
    } else if (this is ViewGroup) {
        for (index in 0 until childCount) {
            if (!getChildAt(index).visitHardwareImages(visit)) return false
        }
    }
    return true
}
