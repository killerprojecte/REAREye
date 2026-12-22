package hk.uwu.reareye.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class LyriconCentralFallbackTest {
    private val app = RuntimeEnvironment.getApplication()

    @Test fun onlyRearScreenMayStartCentralAndOnlyOnceWhileLyriconIsSelected() {
        var enabled = false
        var starts = 0
        val fallback = LyriconCentralFallback({ enabled }) { starts++ }
        val rear = "com.xiaomi.subscreencenter"
        fallback.handle(app, rear)
        enabled = true
        fallback.handle(app, null)
        fallback.handle(app, "other")
        assertEquals(0, starts)
        fallback.handle(app, rear)
        fallback.handle(app, rear)
        assertEquals(1, starts)
    }

    @Test fun requestTargetsSystemUiAndReceiverCanBeReleasedForReload() {
        val fallback = LyriconCentralFallback({ true }) { error("Not sent by rear screen") }
        assertTrue(fallback.listen(app))
        assertTrue(fallback.listen(app))
        LyriconCentralFallback.request(app)
        val intent = shadowOf(app).broadcastIntents.last()
        assertEquals("com.android.systemui", intent.`package`)
        assertEquals("hk.uwu.reareye.action.REQUEST_LYRICON_CENTRAL", intent.action)
        assertTrue(fallback.close())
        assertTrue(fallback.close())
    }
}
