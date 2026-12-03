package com.xnotes.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xnotes.core.model.Rgba
import com.xnotes.ui.theme.LocalPalette
import com.xnotes.ui.theme.toComposeColor

/**
 * InkAgent v0.6.28: a row of plain one-tap ink colours (黑/深灰/蓝/红/绿/橙/紫) at the top of the pen options
 * popup and of the toolbar swatch picker, so everyday colours are one tap instead of a trip through the
 * hue matrix. On a dark appearance (dark paper) black and dark grey become white and light grey, and the
 * hues are brighter, so every preset stays readable on the page.
 */
object InkPresets {
    data class Preset(val name: String, val color: Rgba)

    val LIGHT = listOf(
        Preset("黑", Rgba(20, 20, 20, 255)),
        Preset("深灰", Rgba(90, 90, 90, 255)),
        Preset("蓝", Rgba(25, 90, 210, 255)),
        Preset("红", Rgba(215, 40, 40, 255)),
        Preset("绿", Rgba(20, 140, 60, 255)),
        Preset("橙", Rgba(235, 120, 20, 255)),
        Preset("紫", Rgba(125, 60, 200, 255)),
    )
    val DARK = listOf(
        Preset("白", Rgba(236, 236, 236, 255)),
        Preset("浅灰", Rgba(170, 170, 170, 255)),
        Preset("蓝", Rgba(100, 160, 255, 255)),
        Preset("红", Rgba(255, 100, 100, 255)),
        Preset("绿", Rgba(80, 205, 120, 255)),
        Preset("橙", Rgba(255, 165, 70, 255)),
        Preset("紫", Rgba(185, 135, 255, 255)),
    )

    fun forDark(dark: Boolean) = if (dark) DARK else LIGHT

    fun same(a: Rgba?, b: Rgba?) = a != null && b != null && a.r == b.r && a.g == b.g && a.b == b.b

    /** Apply [c] as the ink: arm the toolbar swatch already holding it, else recolour the active swatch. */
    fun applyToToolbar(host: ToolPopupHost, c: Rgba) {
        val shown = host.shownSwatches
        val idx = shown.indexOfFirst { same(it, c) }.takeIf { it >= 0 } ?: host.hostActiveColorIndex
        host.setSwatchColor(idx, c)
        host.rememberSwatchColor(idx)
        com.inkagent.AppLog.i("Ink", "ink preset picked rgb=${c.r},${c.g},${c.b} swatch=$idx")
    }
}

/** The preset row: labelled circles, the current colour ringed in the theme accent. */
@Composable
internal fun InkPresetRow(current: Rgba?, modifier: Modifier = Modifier, onPick: (Rgba) -> Unit) {
    val palette = LocalPalette.current
    val presets = InkPresets.forDark(palette.isDark)
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        presets.forEach { p ->
            val sel = InkPresets.same(current, p.color)
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .clip(CircleShape)
                    .semantics { contentDescription = "笔色 ${p.name}" + if (sel) "（当前）" else "" }
                    .clickable { onPick(p.color) }
                    .padding(1.dp),
            ) {
                Box(
                    Modifier
                        .size(30.dp)
                        .border(2.dp, if (sel) palette.accent.toComposeColor() else androidx.compose.ui.graphics.Color.Transparent, CircleShape)
                        .padding(4.dp)
                        .clip(CircleShape)
                        .background(p.color.toComposeColor())
                        .border(1.dp, palette.border.toComposeColor(), CircleShape),
                )
                Text(p.name, fontSize = 10.sp, color = (if (sel) palette.accent else palette.textDim).toComposeColor())
            }
        }
    }
}
