package hk.uwu.reareye.hook.scopes.subscreencenter.modules

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import hk.uwu.reareye.hook.scopes.subscreencenter.modules.rearwidget.PanelColorSampler
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
// Native Robolectric converts HARDWARE copies back to ARGB_8888 before the test can sample them.
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class SoftwareImageBitmapsTest {
    private val context get() = RuntimeEnvironment.getApplication()

    private fun hardwareImage(): BitmapDrawable {
        val source = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val hardware = requireNotNull(source.copy(Bitmap.Config.HARDWARE, false))
        assertEquals(Bitmap.Config.HARDWARE, hardware.config)
        return BitmapDrawable(context.resources, hardware)
    }

    @Test
    fun sampleNestedCardAndRestoreItsHardwareImage() {
        val image = hardwareImage()
        val original = image.bitmap
        val sibling = image.constantState!!.newDrawable(context.resources) as BitmapDrawable
        val icon = ImageView(context).apply { setImageDrawable(image) }
        val root = FrameLayout(context).apply {
            addView(FrameLayout(context).apply { addView(icon) })
        }
        val size = android.view.View.MeasureSpec.makeMeasureSpec(40, android.view.View.MeasureSpec.EXACTLY)
        root.measure(size, size)
        root.layout(0, 0, 40, 40)
        val sample = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sample).apply { scale(.1f, .1f) }
        assertTrue(root.withSoftwareImageBitmaps {
            assertEquals(Bitmap.Config.ARGB_8888, image.bitmap.config)
            assertSame(original, sibling.bitmap)
            root.draw(canvas)
        })
        assertEquals(Color.RED, sample.getPixel(2, 2))
        assertSame(image, icon.drawable)
        assertSame(original, image.bitmap)
        assertFalse(original.isRecycled)
    }

    @Test
    fun restoreOnDrawFailureAndLeaveSoftwareImagesAlone() {
        val image = hardwareImage()
        val original = image.bitmap
        val icon = ImageView(context).apply { setImageDrawable(image) }
        val failure = IllegalArgumentException("unrelated draw failure")
        assertSame(failure, assertThrows(IllegalArgumentException::class.java) {
            icon.withSoftwareImageBitmaps { throw failure }
        })
        assertSame(original, image.bitmap)
        val updated = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        icon.withSoftwareImageBitmaps { image.setBitmap(updated) }
        icon.withSoftwareImageBitmaps { assertSame(updated, image.bitmap) }
        assertSame(updated, image.bitmap)
    }

    @Test
    fun deferReadbackAndOnlySampleTheLatestAttachedCard() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val panel = FrameLayout(controller.get())
        controller.get().setContentView(panel)
        val icon = ImageView(context)
        panel.addView(icon)
        var current: View? = icon
        val executor = Executors.newSingleThreadExecutor()
        val samples = mutableListOf<Bitmap>()
        val worker = executor.asCoroutineDispatcher()
        fun finishReadback() {
            executor.submit {}.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
        }
        val sampler = PanelColorSampler(
            currentView = { current },
            sample = {
                assertSame(Looper.getMainLooper(), Looper.myLooper())
                samples.add((icon.drawable as BitmapDrawable).bitmap)
            },
            onFailure = { throw AssertionError(it) },
            worker = worker,
        )
        try {
            assertFalse(sampler.deferIfNeeded(panel))
            val first = hardwareImage()
            icon.setImageDrawable(first)
            assertTrue(sampler.deferIfNeeded(panel))
            assertTrue(sampler.deferIfNeeded(panel))
            assertTrue(samples.isEmpty())
            assertEquals(Bitmap.Config.HARDWARE, first.bitmap.config)
            current = FrameLayout(context)
            finishReadback()
            assertTrue(samples.isEmpty())

            current = icon
            assertTrue(sampler.deferIfNeeded(panel))
            val second = hardwareImage()
            val original = second.bitmap
            icon.setImageDrawable(second)
            finishReadback()
            finishReadback()
            assertEquals(Bitmap.Config.ARGB_8888, samples.single().config)
            assertSame(original, second.bitmap)
            assertTrue(sampler.deferIfNeeded(panel))
            current = null
            assertFalse(sampler.deferIfNeeded(panel))
            finishReadback()
            assertEquals(1, samples.size)
        } finally {
            sampler.close()
            worker.close()
            controller.pause().stop().destroy()
        }
    }
}
