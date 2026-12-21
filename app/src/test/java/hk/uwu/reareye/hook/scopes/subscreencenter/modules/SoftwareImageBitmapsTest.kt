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
import hk.uwu.reareye.hook.scopes.subscreencenter.modules.rearwidget.panelDarkMask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun darkMaskMatchesHostRegionsThresholdAndBlankFrame() {
        val bitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        assertNull(panelDarkMask(bitmap))
        bitmap.eraseColor(Color.rgb(127, 127, 127))
        assertEquals(15, panelDarkMask(bitmap))
        bitmap.eraseColor(Color.rgb(128, 128, 128))
        assertEquals(0, panelDarkMask(bitmap))
        bitmap.eraseColor(Color.WHITE)
        fun shade(left: Int, top: Int, right: Int, bottom: Int) {
            for (x in left until right) for (y in top until bottom) bitmap.setPixel(x, y, Color.BLACK)
        }
        shade(77, 3, 95, 21)
        assertEquals(2, panelDarkMask(bitmap))
        shade(93, 21, 98, 80)
        assertEquals(6, panelDarkMask(bitmap))
        shade(35, 95, 95, 100)
        assertEquals(14, panelDarkMask(bitmap))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun sampleOnlyTheCurrentWindowRegionOnceAndSkipCachedCards() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val panel = FrameLayout(controller.get()).apply { setBackgroundColor(Color.WHITE) }
        controller.get().setContentView(panel)
        val card = View(controller.get()).apply { setBackgroundColor(Color.DKGRAY) }
        panel.addView(card, FrameLayout.LayoutParams(300, 300).apply { leftMargin = 30; topMargin = 50 })
        val main = shadowOf(Looper.getMainLooper())
        fun advance() = main.idleFor(100, TimeUnit.MILLISECONDS)
        advance()
        var widget: Any? = Any()
        val samples = mutableListOf<Int>()
        val sampler = PanelColorSampler(
            current = { widget?.let { PanelColorSampler.Card(it, card) } },
            apply = { _, target, mask ->
                assertSame(widget, target.widget)
                samples.add(mask)
            },
            onFailure = { throw AssertionError(it) },
        )
        try {
            assertTrue(sampler.deferIfNeeded(panel))
            widget = Any()
            advance()
            assertTrue(samples.isEmpty())
            assertTrue(sampler.deferIfNeeded(panel))
            assertTrue(sampler.deferIfNeeded(panel))
            assertTrue(samples.isEmpty())
            advance()
            assertEquals(listOf(15), samples)
            assertTrue(sampler.deferIfNeeded(panel))
            widget = null
            assertFalse(sampler.deferIfNeeded(panel))
            advance()
            assertEquals(1, samples.size)
        } finally {
            sampler.close()
            controller.pause().stop().destroy()
        }
    }
}
