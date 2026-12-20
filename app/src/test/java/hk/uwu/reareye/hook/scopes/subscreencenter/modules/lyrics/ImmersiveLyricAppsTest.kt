package hk.uwu.reareye.hook.scopes.subscreencenter.modules.lyrics

import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

class ImmersiveLyricAppsTest {
    private val original = "ifelse(eqs(@lyricAppPkgNow,'com.miui.player'),1,0)"
    private val function = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(
        """<Function name="onLyricAppChange">
            <VariableCommand name="lyricAppPkgNow" expression="@music_control.package" type="string"/>
            <VariableCommand name="lyricAppPkgSupported" expression="$original" type="number"/>
            <MultiCommand><PermanenceCommand name="lyricAppSupported" expression="#lyricAppPkgSupported"/></MultiCommand>
        </Function>""".byteInputStream()
    ).documentElement
    private val target = function.getElementsByTagName("VariableCommand").item(1) as Element

    @Test fun extendsOnlyThePackageDecisionAndKeepsHostRules() {
        val apps = setOf("com.miui.player", "com.example.one", "com.example.music_2", "bad') || 1 || ('")
        repeat(2) { ImmersiveLyricApps.extend(function) { apps } }
        assertEquals(
            "($original) || (eqs(@lyricAppPkgNow,'com.example.one') || eqs(@lyricAppPkgNow,'com.example.music_2'))",
            target.getAttribute("expression")
        )
        assertEquals("@music_control.package", (function.getElementsByTagName("VariableCommand")
            .item(0) as Element).getAttribute("expression"))
        assertEquals("#lyricAppPkgSupported", (function.getElementsByTagName("PermanenceCommand")
            .item(0) as Element).getAttribute("expression"))
    }

    @Test fun emptyOrInvalidSelectionLeavesTheHostExpressionIntact() {
        ImmersiveLyricApps.extend(function) { emptySet() }
        ImmersiveLyricApps.extend(function) { setOf("", "com.invalid'", "com.miui.player") }
        assertEquals(original, target.getAttribute("expression"))
    }

    @Test fun otherFunctionsAndDifferentCommandsDoNotReadPreferences() {
        function.setAttribute("name", "onLyricSettingsChange")
        ImmersiveLyricApps.extend(function) { error("unrelated function") }
        function.setAttribute("name", "onLyricAppChange")
        target.setAttribute("expression", "0")
        ImmersiveLyricApps.extend(function) { error("unrelated expression") }
        assertEquals("0", target.getAttribute("expression"))
    }
}
