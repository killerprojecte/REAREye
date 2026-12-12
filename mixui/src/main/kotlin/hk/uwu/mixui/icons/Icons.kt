package hk.uwu.mixui.icons

import androidx.compose.ui.graphics.vector.ImageVector
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Add
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.Create
import top.yukonga.miuix.kmp.icon.symbol.Delete
import top.yukonga.miuix.kmp.icon.symbol.Download
import top.yukonga.miuix.kmp.icon.symbol.ExpandMore1
import top.yukonga.miuix.kmp.icon.symbol.Info
import top.yukonga.miuix.kmp.icon.symbol.Link
import top.yukonga.miuix.kmp.icon.symbol.More
import top.yukonga.miuix.kmp.icon.symbol.MoreCircle
import top.yukonga.miuix.kmp.icon.symbol.Ok
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.Save
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.icon.symbol.SearchBoxClear
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.icon.symbol.Sort1
import top.yukonga.miuix.kmp.icon.symbol.Tune
import top.yukonga.miuix.kmp.symbol.toImageVector

/** Shared vector assets; application layouts never depend on a vendor icon namespace. */
object Icons {
    val Add: ImageVector by lazy { MiuixIcons.Symbol.Add.toImageVector() }
    val Create: ImageVector by lazy { MiuixIcons.Symbol.Create.toImageVector() }
    val Delete: ImageVector by lazy { MiuixIcons.Symbol.Delete.toImageVector() }
    val Download: ImageVector by lazy { MiuixIcons.Symbol.Download.toImageVector() }
    val ExpandMore: ImageVector by lazy { MiuixIcons.Symbol.ExpandMore1.toImageVector() }
    val Info: ImageVector by lazy { MiuixIcons.Symbol.Info.toImageVector() }
    val Link: ImageVector by lazy { MiuixIcons.Symbol.Link.toImageVector() }
    val More: ImageVector by lazy { MiuixIcons.Symbol.More.toImageVector() }
    val MoreCircle: ImageVector by lazy { MiuixIcons.Symbol.MoreCircle.toImageVector() }
    val Refresh: ImageVector by lazy { MiuixIcons.Symbol.Refresh.toImageVector() }
    val Settings: ImageVector by lazy { MiuixIcons.Symbol.Settings.toImageVector() }

    object Basic {
        val ArrowRight: ImageVector by lazy { MiuixIcons.Symbol.ChevronForward.toImageVector() }
        val Check: ImageVector by lazy { MiuixIcons.Symbol.Ok.toImageVector() }
        val Search: ImageVector by lazy { MiuixIcons.Symbol.Search.toImageVector() }
        val SearchCleanup: ImageVector by lazy { MiuixIcons.Symbol.SearchBoxClear.toImageVector() }
    }

    object Glass {
        val Close: ImageVector by lazy { MiuixIcons.Symbol.Close1.toImageVector() }
        val Delete: ImageVector by lazy { MiuixIcons.Symbol.Delete.toImageVector() }
        val Save: ImageVector by lazy { MiuixIcons.Symbol.Save.toImageVector() }
    }

    object Regular {
        val Link: ImageVector by lazy { MiuixIcons.Symbol.Link.toImageVector() }
        val MoreCircle: ImageVector by lazy { MiuixIcons.Symbol.MoreCircle.toImageVector() }
        val Sort: ImageVector by lazy { MiuixIcons.Symbol.Sort1.toImageVector() }
        val Tune: ImageVector by lazy { MiuixIcons.Symbol.Tune.toImageVector() }
    }
}
