package hk.uwu.reareye.hook.scopes.subscreencenter.modules.lyrics

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Shader
import android.os.SystemClock
import android.text.StaticLayout
import androidx.core.graphics.withSave
import hk.uwu.reareye.lyrics.LyricWord
import hk.uwu.reareye.hook.scopes.subscreencenter.modules.maml.MamlHostBridge.Companion.method
import kotlin.math.sin

/** Only lyric_text2: the stock immersive template uses top-left alignment and no clipping. */
internal class WordLyricRenderer(text: Class<*>, private val dynamic: Boolean, private val animateAod: Boolean) {
    private val name = method(text, "getName")
    private val root = method(text, "getRoot")
    private val find = method(root.returnType, "findElement", String::class.java)
    private val variables = method(text, "getVariables")
    private val number = method(variables.returnType, "getDouble", String::class.java)
    private val layoutField = text.getDeclaredField("mTextLayout").apply { isAccessible = true }
    private val color = method(text, "getColor")
    private val alpha = method(text, "getAlpha")
    private var sampled = -1L
    private var sampledAt = 0L
    private var playing = false

    fun isCurrentLine(element: Any) = name.invoke(element) == "lyric_text2"
    fun musicControl(element: Any): Any? = find.invoke(root.invoke(element), "music_control")

    fun draw(element: Any, canvas: Canvas, words: List<LyricWord>): Boolean {
        val vars = variables.invoke(element)
        fun value(key: String) = number.invoke(vars, key) as Double
        if (value("isLyricPage") != 1.0) return false
        if (!animateAod && (value("inAod") != 0.0 || value("isAodState") != 0.0)) return false
        val layout = layoutField.get(element) as? StaticLayout ?: return false
        val text = layout.text.toString().substringBefore('\n')
        // Interpolate the template's position samples on its own frames, never start a render loop.
        val position = value("music_control.music_position").toLong()
        val running = value("isPlay") == 1.0
        val now = SystemClock.elapsedRealtime()
        if (position != sampled || playing != running) {
            sampled = position
            sampledAt = now
            playing = running
        }
        val time = position + value("lyricOffsetMs").toLong() + if (running) now - sampledAt else 0L
        var cursor = 0
        var start = -1
        var end = 0
        var progress = 0f
        for (word in words) {
            val token = word.text.trim()
            if (token.isEmpty()) continue
            while (cursor < text.length && text[cursor].isWhitespace()) cursor++
            if (!text.startsWith(token, cursor) || word.start < 0 || word.end <= word.start) return false
            if (start < 0 && time < word.end) {
                start = cursor
                end = cursor + token.length
                progress = ((time - word.start).toFloat() / (word.end - word.start)).coerceIn(0f, 1f)
            }
            cursor += token.length
        }
        if (cursor != text.length || start < 0) return false

        val paint = layout.paint
        val original = paint.color
        val rgb = (color.invoke(element) as Int) or Color.BLACK
        val opacity = alpha.invoke(element) as Int
        val dim = (rgb and 0xffffff) or (102 shl 24)
        val lift = if (dynamic) sin(Math.PI * progress).toFloat() else 0f
        val edge = paint.textSize * .22f
        try {
            for (line in 0 until layout.lineCount) {
                val from = layout.getLineStart(line)
                val to = layout.getLineEnd(line)
                val top = layout.getLineTop(line).toFloat()
                val bottom = layout.getLineBottom(line).toFloat()
                val left = layout.getPrimaryHorizontal(start.coerceIn(from, to))
                val right = if (end >= to) layout.getLineRight(line) else layout.getPrimaryHorizontal(maxOf(from, end))
                val active = from < end && to > start
                paint.color = rgb
                paint.alpha = if (from in end until text.length) opacity * 2 / 5 else opacity
                if (active) {
                    val fraction = ((start + (end - start) * progress - maxOf(start, from)) /
                        (minOf(end, to) - maxOf(start, from))).coerceIn(0f, 1f)
                    val x = left + (right - left) * fraction
                    paint.shader = LinearGradient(x - edge, 0f, x + edge, 0f, rgb, dim, Shader.TileMode.CLAMP)
                }
                canvas.withSave {
                    clipRect(0f, top, layout.width.toFloat(), bottom)
                    if (active && lift > 0f) clipOutRect(left, top, right, bottom)
                    layout.draw(this)
                }
                if (active && lift > 0f) canvas.withSave {
                    translate(0f, -paint.textSize * .055f * lift)
                    val scale = 1f + .04f * lift
                    scale(scale, scale, (left + right) / 2, (top + bottom) / 2)
                    clipRect(left, top, right, bottom)
                    paint.setShadowLayer(paint.textSize * .12f * lift, 0f, 0f, (rgb and 0xffffff) or (72 shl 24))
                    layout.draw(this)
                    paint.clearShadowLayer()
                }
                paint.shader = null
            }
        } finally {
            paint.shader = null
            paint.clearShadowLayer()
            paint.color = original
        }
        return true
    }
}
