package org.mantelboard.ui

import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.mantelboard.R
import org.mantelboard.model.Screen
import org.mantelboard.model.ThemeName

val Barlow = FontFamily(
    Font(R.font.barlow_light, FontWeight.Light), Font(R.font.barlow_regular, FontWeight.Normal),
    Font(R.font.barlow_medium, FontWeight.Medium), Font(R.font.barlow_semibold, FontWeight.SemiBold),
)
val BarlowCondensed = FontFamily(
    Font(R.font.barlow_condensed_medium, FontWeight.Medium), Font(R.font.barlow_condensed_semibold, FontWeight.SemiBold),
)

data class Look(
    val ground: Color, val tile: Color, val text: Color, val quiet: Color, val line: Color, val accent: Color, val good: Color, val bad: Color,
    val shadow: Shadow? = null,
)

private val Dark = Look(
    ground = Color(0xFF101614), tile = Color(0xFF19211E), text = Color(0xFFF0F3EC), quiet = Color(0xFF9DABA2),
    line = Color(0xFF2C3733), accent = Color(0xFFFF8F70), good = Color(0xFF55C296), bad = Color(0xFFFF6B63),
)
private val Light = Look(
    ground = Color(0xFFE6EBE7), tile = Color(0xFFFBFCFA), text = Color(0xFF17201C), quiet = Color(0xFF586860),
    line = Color(0xFFCCD5CF), accent = Color(0xFFBF4326), good = Color(0xFF1C7F57), bad = Color(0xFFBE2D26),
)
private val Sand = Look(
    ground = Color(0xFFDFD1B8), tile = Color(0xFFF2E8D5), text = Color(0xFF33271A), quiet = Color(0xFF6F5D47),
    line = Color(0xFFC9B696), accent = Color(0xFF9C421B), good = Color(0xFF4B6E2E), bad = Color(0xFFA62B1F),
)

fun hex(s: String): Color? = Regex("#([0-9a-fA-F]{6})").matchEntire(s)?.let { Color(0xFF000000 or it.groupValues[1].toLong(16)) }

fun lookOf(screen: Screen): Look {
    val base = when (screen.theme) {
        ThemeName.DARK -> Dark
        ThemeName.LIGHT -> Light
        ThemeName.SAND -> Sand
    }
    return hex(screen.accent)?.let { base.copy(accent = it) } ?: base
}

/** For tiles that sit straight on a photo. */
fun Look.overPhoto() = copy(
    text = Color.White, quiet = Color(0xE6FFFFFF), accent = Color.White, line = Color(0x66FFFFFF),
    shadow = Shadow(Color(0xB3000000), blurRadius = 12f),
)

val LocalLook = staticCompositionLocalOf { Dark }

/** One step of the board's scale: 1/54 of the screen's short side, so 20 px on a 1080p TV. */
val LocalUnit = compositionLocalOf { 10.dp }

@Composable
fun units(n: Number): Dp = LocalUnit.current * n.toFloat()

/** Text sizes follow the screen, not the system font setting, so that layouts stay put. */
@Composable
fun textSize(n: Number): TextUnit = with(LocalDensity.current) { units(n).toSp() }

@Composable
fun Text(
    text: String, size: Number, modifier: Modifier = Modifier, color: Color = LocalLook.current.text, weight: FontWeight = FontWeight.Normal,
    condensed: Boolean = false, lines: Int = 1, align: TextAlign = TextAlign.Start,
) {
    BasicText(
        text, modifier, maxLines = lines, overflow = TextOverflow.Ellipsis,
        style = style(color, weight, condensed, align).copy(fontSize = textSize(size), lineHeight = textSize(size.toFloat() * 1.22f)),
    )
}

/** Text that grows until it fills its box. */
@Composable
fun BigText(
    text: String, modifier: Modifier = Modifier, color: Color = LocalLook.current.text, weight: FontWeight = FontWeight.Light,
    lines: Int = 1, align: TextAlign = TextAlign.Start, most: Number = 40, least: Number = 0.8,
) {
    BasicText(
        text, modifier, maxLines = lines, softWrap = lines > 1, style = style(color, weight, false, align).copy(lineHeight = if (lines > 1) 1.15.em else TextUnit.Unspecified),
        autoSize = TextAutoSize.StepBased(minFontSize = textSize(least), maxFontSize = textSize(most), stepSize = 1.sp),
    )
}

private val Double.em get() = TextUnit(toFloat(), androidx.compose.ui.unit.TextUnitType.Em)

@Composable
private fun style(color: Color, weight: FontWeight, condensed: Boolean, align: TextAlign) = TextStyle(
    color = color, fontFamily = if (condensed) BarlowCondensed else Barlow, fontWeight = weight, textAlign = align,
    fontFeatureSettings = "tnum", shadow = LocalLook.current.shadow,
)
