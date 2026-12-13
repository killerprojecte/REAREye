package hk.uwu.reareye.hook.scopes.subscreencenter.modules

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.kavaref.extension.classOf
import hk.uwu.reareye.hook.support.YLog
import hk.uwu.roxyhook.PackageScope
import hk.uwu.roxyhook.RoxyHooker
import java.lang.reflect.Proxy
import java.util.WeakHashMap

/**
 * 修复：背屏从播放器卡片切换到第三方卡片时 subscreencenter 必崩
 *   java.lang.IllegalArgumentException: Software rendering doesn't support hardware bitmaps
 *   at SmartAssistantPanel.w -> ImageView.onDraw -> BitmapDrawable.draw -> Canvas.drawBitmap
 *
 * 根因：宿主切换动画结束时用软件 Canvas 给卡片拍快照，而音乐卡片封面是 HARDWARE 位图
 * （宿主 ImageDecoder 默认硬件分配；播放器经 MediaMetadata 跨进程传来的封面同样是硬件位图）。
 * 已在 OS4.0.10.0 / subscreencenter RELEASE-1.0.2611061453 上以椒盐音乐、汽水音乐复现。
 *
 * 两层防护（仅 com.xiaomi.subscreencenter 进程）：
 * 1. ImageDecoder.decodeBitmap 强制 ALLOCATOR_SOFTWARE，从源头避免硬件位图；
 * 2. 软件 Canvas 绘制 HARDWARE 位图时自动替换为缓存的软件副本，兜底跨进程位图。
 */
class HardwareBitmapGuardHook : RoxyHooker() {
    private companion object {
        const val TAG = "HwBitmapGuard"

        // 硬件位图 -> 软件副本 弱引用缓存：原图被 GC 时副本自动释放
        val copyCache = WeakHashMap<Bitmap, Bitmap>()

        fun softCopy(bitmap: Bitmap): Bitmap = synchronized(copyCache) {
            copyCache.getOrPut(bitmap) {
                bitmap.copy(Bitmap.Config.ARGB_8888, false).also {
                    YLog.debug("$TAG copied hardware bitmap ${bitmap.width}x${bitmap.height}")
                }
            }
        }
    }

    override fun PackageScope.onHook() {
        loadApp("com.xiaomi.subscreencenter") {
            // ---- 第一层：宿主进程内 ImageDecoder 解码强制软件分配 ----
            runCatching {
                val listenerCls = ImageDecoder.OnHeaderDecodedListener::class.java
                // 1 参 decodeBitmap(Source) 内部调用 2 参版本，hook 2 参即可全覆盖
                "android.graphics.ImageDecoder".toClass().resolve().firstMethod {
                    name = "decodeBitmap"
                    parameters(
                        classOf<ImageDecoder.Source>(),
                        classOf<ImageDecoder.OnHeaderDecodedListener>(),
                    )
                    returnType = classOf<Bitmap>()
                }.hook {
                    before {
                        val original = args[1] as? ImageDecoder.OnHeaderDecodedListener
                        args[1] = Proxy.newProxyInstance(
                            listenerCls.classLoader,
                            arrayOf(listenerCls),
                        ) { _, method, callArgs ->
                            when (method.name) {
                                "onHeaderDecoded" -> {
                                    runCatching {
                                        (callArgs?.get(0) as? ImageDecoder)?.allocator =
                                            ImageDecoder.ALLOCATOR_SOFTWARE
                                    }
                                    if (original != null && callArgs != null) {
                                        method.invoke(original, *callArgs)
                                    }
                                    null
                                }
                                "toString" -> "$TAG listener"
                                "hashCode" -> System.identityHashCode(original ?: this)
                                "equals" -> callArgs?.get(0) === original
                                else -> null
                            }
                        }
                    }
                }
            }.onFailure { YLog.error("$TAG ImageDecoder hook failed", it) }

            // ---- 第二层：软件 Canvas 画硬件位图时自动换软件副本 ----
            val canvasResolver = Canvas::class.java.resolve()
            val overloads = listOf(
                arrayOf(classOf<Bitmap>(), classOf<Float>(), classOf<Float>(), classOf<Paint>()),
                arrayOf(classOf<Bitmap>(), classOf<Rect>(), classOf<Rect>(), classOf<Paint>()),
                arrayOf(classOf<Bitmap>(), classOf<Rect>(), classOf<RectF>(), classOf<Paint>()),
                arrayOf(classOf<Bitmap>(), classOf<Matrix>(), classOf<Paint>()),
            )
            overloads.forEach { params ->
                runCatching {
                    canvasResolver.firstMethod {
                        name = "drawBitmap"
                        parameters(*params)
                    }.hook {
                        before {
                            val canvas = instance as? Canvas ?: return@before
                            if (canvas.isHardwareAccelerated) return@before
                            val bitmap = args[0] as? Bitmap ?: return@before
                            if (bitmap.isRecycled || bitmap.config != Bitmap.Config.HARDWARE) {
                                return@before
                            }
                            args[0] = softCopy(bitmap)
                        }
                    }
                }.onFailure { YLog.error("$TAG drawBitmap hook failed", it) }
            }

            YLog.info("$TAG installed")
        }
    }
}