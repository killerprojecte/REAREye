package hk.uwu.reareye.hook.scopes.subscreencenter.modules.lyrics

import org.w3c.dom.Element

internal object ImmersiveLyricApps {
    private val packageName = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    // MAML compiles the commands once, then runs this function on every player change.
    fun extend(function: Element, packages: () -> Set<String>) {
        if (function.getAttribute("name") != "onLyricAppChange") return
        val children = function.childNodes
        for (index in 0 until children.length) {
            val command = children.item(index) as? Element ?: continue
            if (command.tagName != "VariableCommand" ||
                command.getAttribute("name") != "lyricAppPkgSupported" ||
                command.getAttribute("type") != "number"
            ) continue
            val original = command.getAttribute("expression")
            if ("@lyricAppPkgNow" !in original) return

            // Only interpolate package identifiers, never arbitrary preference text.
            val additions = packages().filter { packageName.matches(it) && "'$it'" !in original }
            if (additions.isEmpty()) return
            val matches = additions.joinToString(" || ") { "eqs(@lyricAppPkgNow,'$it')" }
            command.setAttribute("expression", "($original) || ($matches)")
            return
        }
    }
}
