package hk.uwu.reareye.hook.scopes.subscreencenter.modules.lyrics

import hk.uwu.reareye.lyrics.LyricWord
import hk.uwu.reareye.hook.scopes.subscreencenter.modules.maml.MamlHostBridge.Companion.method
import org.w3c.dom.Element

// Keep the template's own page selection, seek/resync and AOD entry/exit logic intact.
internal fun enableAodLyricTransitions(function: Element) {
    val (tag, condition) = when (function.getAttribute("name")) {
        "lyricShift" -> "IfCommand" to "ifCondition"
        "lyricIntroEnd" -> "MultiCommand" to "condition"
        else -> return
    }
    val command = function.getElementsByTagName(tag).item(0) as? Element ?: return
    val gate = command.getAttribute(condition)
    if (gate == "((#inAod == 0) ** (#isAodState == 0))") {
        command.setAttribute(condition, "($gate || #isLyricPage)")
    }
}

/** The music control's own frame request survives the root's 300 ms AOD boost. */
internal class AodLyricFrames(music: Class<*>) {
    private val variables = method(music, "getVariables")
    private val number = method(variables.returnType, "getDouble", String::class.java)
    private val visible = method(music, "isVisible")
    private val request = method(music, "requestFramerate", Float::class.javaPrimitiveType!!)

    fun needed(element: Any, words: List<LyricWord>?): Boolean {
        val vars = variables.invoke(element)
        fun value(key: String) = number.invoke(vars, key) as Double
        if (value("inAod") != 1.0 || value("isLyricPage") != 1.0 || value("pause_state") != 0.0) return false
        if (visible.invoke(element) != true || value("isPlay") != 1.0) return false
        val lastWord = words?.lastOrNull { it.text.isNotBlank() && it.end > it.start }
        if (lastWord != null && lastWord.end > value("music_control.music_position") + value("lyricOffsetMs")) return true
        val transition = maxOf(value("lyricShiftAt"), value("lyricHlAt"))
        return transition > 0 && value("time") - transition in 0.0..800.0
    }

    fun start(element: Any) { request.invoke(element, 30f) }
    fun stop(element: Any) { request.invoke(element, 0f) }
}
