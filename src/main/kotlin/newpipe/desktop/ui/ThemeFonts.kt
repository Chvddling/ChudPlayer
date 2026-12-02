@file:OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)

package newpipe.desktop.ui

import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.SystemFont
import chud.theme.FontKind

/** Fonts for each theme font kind (Windows 10/11 fonts; common free fonts on Linux). */
private val cache = HashMap<FontKind, FontFamily>()

fun themeFont(kind: FontKind): FontFamily = cache.getOrPut(kind) {
    fun sys(name: String) = runCatching {
        FontFamily(
            SystemFont(name, FontWeight.Normal),
            SystemFont(name, FontWeight.Bold),
        )
    }.getOrDefault(FontFamily.Default)
    val win = newpipe.desktop.Os.isWindows
    when (kind) {
        FontKind.DEFAULT -> FontFamily.Default
        // Linux: common free fonts; anything missing falls back to the default font
        FontKind.CONDENSED -> sys(if (win) "Bahnschrift" else "DejaVu Sans Condensed")
        FontKind.MONO -> if (win) sys("Consolas") else FontFamily.Monospace
        FontKind.TAHOMA -> sys(if (win) "Tahoma" else "DejaVu Sans")
        FontKind.BLACK -> sys(if (win) "Impact" else "Liberation Sans Narrow")
    }
}
