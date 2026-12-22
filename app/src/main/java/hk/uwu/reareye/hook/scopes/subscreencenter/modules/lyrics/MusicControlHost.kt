package hk.uwu.reareye.hook.scopes.subscreencenter.modules.lyrics

import android.media.MediaMetadata
import com.highcapable.kavaref.KavaRef.Companion.asResolver
import hk.uwu.reareye.hook.scopes.subscreencenter.modules.maml.MamlHostBridge.Companion.method
import hk.uwu.reareye.lyrics.LyricDocument
import hk.uwu.reareye.lyrics.LyricFrame
import java.lang.reflect.Proxy
import java.util.Locale

internal fun Any.isMusicControlVisible() = method(javaClass, "isVisible").invoke(this) == true

/** Only this adapter touches MAML variables and the host's native lyric object. */
internal class MusicControlHost(private val element: Any) {
    private val type = element.javaClass
    private val root = element.readSuperFieldValue("mRoot")!!
    private val controller = field("mMusicController")
    private val getPosition = method(controller.type, "getPosition")
    private val getOffset = runCatching { method(type, "getLyricOffset") }.getOrNull()
    private val getInterval = runCatching { method(type, "getProgressInterval") }.getOrNull()
    private val intervalField = optionalField("mUpdateProgressInterval") ?: optionalField("mProgressInterval")
    private val startProgress = method(type, "startProgressUpdate", Boolean::class.javaPrimitiveType!!, Long::class.javaPrimitiveType!!)
    private val playing = field("mPlaying")
    private val media = field("mMetadata")
    private val lyric = field("mLyric")
    private val lastRaw = optionalField("mLastRawLyric")
    private val variableType = field("mLyricCurrentVar").type
    private val setNumber = method(variableType, "set", Double::class.javaPrimitiveType!!)
    private val setValue = method(variableType, "set", Any::class.java)
    private val variables = mutableMapOf<String, Any?>()
    private var ticker: Any? = null

    private fun field(name: String) = type.getDeclaredField(name).apply { isAccessible = true }
    private fun optionalField(name: String) = try { field(name) } catch (_: NoSuchFieldException) { null }

    val metadata get() = media.get(element) as MediaMetadata?
    val isPlaying get() = playing.getBoolean(element)
    val hasNativeLyrics get() = lyric.get(element) != null
    val position get() = controller.get(element)?.let { getPosition.invoke(it) as Long }?.takeIf { it >= 0 }
    val offset get() = getOffset?.invoke(element) as? Long ?: 0L
    val interval get() = (getInterval?.invoke(element) as? Long ?: intervalField?.getInt(element)?.toLong() ?: 100L)
        .coerceAtLeast(100L)

    fun reschedule(delay: Long) {
        if (isPlaying) startProgress.invoke(element, true, delay)
    }

    fun clearNative() {
        lyric.set(element, null)
        lastRaw?.set(element, null)
    }

    fun installNative(document: LyricDocument): Boolean {
        val loader = type.classLoader!!
        val parser = try {
            loader.loadClass("com.miui.maml.elements.MusicLyricParser")
        } catch (_: ClassNotFoundException) {
            loader.loadClass("com.miui.maml.music.MusicLyricParser")
        }
        val parsed = method(parser, "parseLyric", String::class.java).invoke(null, document.nativeLrc()) ?: return false
        method(parsed.javaClass, "decorate").invoke(parsed)
        lyric.set(element, parsed)
        method(type, "updateLyric", lyric.type).invoke(element, parsed)
        position?.let { method(type, "updateLyricVar", Long::class.javaPrimitiveType!!).invoke(element, it) }
        return true
    }

    fun publish(frame: LyricFrame, previous: LyricFrame?) {
        frame.publish(previous == null || frame.index != previous.index || frame.current != previous.current ||
            frame.before != previous.before || frame.after != previous.after) write@{ name, value ->
            if (name !in variables) {
                val field = if (name == "mLyricProgressVar") {
                    optionalField(name) ?: optionalField("mLyricCurrentLineProgressVar")
                } else optionalField(name)
                variables[name] = field?.get(element)
            }
            val variable = variables[name] ?: return@write
            if (value is Number) setNumber.invoke(variable, value.toDouble()) else setValue.invoke(variable, value)
        }
    }

    fun request(frame: LyricFrame, previous: LyricFrame?) = requestLyricUpdate(element, frame, previous)

    fun startTicker(apply: () -> Unit) {
        if (ticker != null) return
        val add = root.javaClass.methods.single { it.name == "addPreTicker" && it.parameterCount == 1 }
        val api = add.parameterTypes.single()
        val proxy = Proxy.newProxyInstance(api.classLoader, arrayOf(api)) { self, call, args ->
            when (call.name) {
                "tick" -> { apply(); null }
                "equals" -> self === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(self)
                "toString" -> "REAREyeLyricTicker"
                else -> null
            }
        }
        add.invoke(root, proxy)
        ticker = proxy
    }

    fun stopTicker() {
        val proxy = ticker ?: return
        method(root.javaClass, "removePreTicker", proxy.javaClass.interfaces.first()).invoke(root, proxy)
        ticker = null
    }
}

/** Only the opt-out path still needs MAML's LRC parser. */
internal fun LyricDocument.nativeLrc(): String = lines.joinToString("\r\n") { line ->
    val ms = line.start.coerceAtLeast(0)
    String.format(Locale.ROOT, "[%02d:%02d.%02d]", ms / 60000, ms / 1000 % 60, ms / 10 % 100) +
        line.text.replace("\n", "<br/>")
}

private fun Any.readSuperFieldValue(name: String): Any? = asResolver().firstField {
    this.name = name
    superclass()
}.get()

internal fun requestLyricUpdate(element: Any, frame: LyricFrame, previous: LyricFrame?) {
    // Only the root sets mShouldUpdate. At 0 FPS, forceUpdate alone skips the pre-ticker.
    val windowChanged = previous == null || frame.index != previous.index ||
        frame.current != previous.current || frame.previous != previous.previous ||
        frame.next != previous.next || frame.nextNext != previous.nextNext
    val target = if (windowChanged) element.readSuperFieldValue("mRoot") ?: return else element
    target.asResolver().firstMethod { name = "requestUpdate"; superclass() }.invoke()
}

/** Write the index last: immersive lyrics uses it to switch the visible lines. */
internal inline fun LyricFrame.publish(includeText: Boolean, write: (String, Any?) -> Unit) {
    write("mLyricProgressVar", progress)
    if (!includeText) return
    write("mLyricBeforeVar", before)
    write("mLyricAfterVar", after)
    write("mLyricLastVar", previous)
    write("mLyricPrevVar", previous)
    write("mLyricCurrentVar", current)
    write("mLyricNextVar", next)
    write("mLyricNextNextVar", nextNext)
    write("mLyricLineIndexVar", index)
}
