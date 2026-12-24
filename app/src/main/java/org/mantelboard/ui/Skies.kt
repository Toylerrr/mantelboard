package org.mantelboard.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import org.mantelboard.data.Sky
import org.mantelboard.model.ThemeName
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private val Sun = Color(0xFFF5B73C)
private val Moon = Color(0xFFD9DDF0)
private val Water = Color(0xFF5AA9E6)
private val Bolt = Color(0xFFF5C93C)

/** Weather pictures, drawn on a 48 x 48 square. */
@Composable
fun SkyIcon(sky: Sky, night: Boolean, theme: ThemeName, modifier: Modifier) {
    val dark = theme == ThemeName.DARK
    val cloud = if (dark) Color(0xFFC3CEC9) else Color(0xFF8FA09A)
    val ice = if (dark) Color(0xFFE8F2FA) else Color(0xFF7FA6C2)
    val moon = if (dark) Moon else Color(0xFF7C86AD)
    Canvas(modifier) {
        scale(size.minDimension / 48f, pivot = Offset.Zero) {
            when (sky) {
                Sky.CLEAR -> if (night) moon(24f, 24f, 14f, moon) else sun(24f, 24f, 9f)
                Sky.PARTLY -> {
                    if (night) moon(31f, 16f, 9f, moon) else sun(31f, 17f, 6.5f)
                    cloud(20f, 28f, cloud)
                }
                Sky.CLOUD -> cloud(24f, 24f, cloud)
                Sky.FOG -> {
                    cloud(24f, 18f, cloud)
                    for (i in 0..1) line(10f + i * 4, 36f + i * 6, 38f - (1 - i) * 4, 36f + i * 6, cloud)
                }
                Sky.WIND -> {
                    line(6f, 18f, 34f, 18f, cloud); line(12f, 26f, 42f, 26f, cloud); line(8f, 34f, 28f, 34f, cloud)
                }
                Sky.DRIZZLE -> { cloud(24f, 18f, cloud); drops(listOf(18f, 28f), 4f, Water) }
                Sky.RAIN -> { cloud(24f, 18f, cloud); drops(listOf(14f, 23f, 32f), 8f, Water) }
                Sky.SLEET -> { cloud(24f, 18f, cloud); drops(listOf(16f), 7f, Water); flakes(listOf(27f, 35f), ice) }
                Sky.SNOW -> { cloud(24f, 18f, cloud); flakes(listOf(15f, 24f, 33f), ice) }
                Sky.STORM -> {
                    cloud(24f, 18f, cloud)
                    drawPath(Path().apply { moveTo(26f, 28f); lineTo(18f, 38f); lineTo(23f, 38f); lineTo(20f, 46f); lineTo(30f, 35f); lineTo(25f, 35f); close() }, Bolt)
                }
            }
        }
    }
}

private fun DrawScope.line(x1: Float, y1: Float, x2: Float, y2: Float, color: Color, width: Float = 3f) =
    drawLine(color, Offset(x1, y1), Offset(x2, y2), width, StrokeCap.Round)

private fun DrawScope.sun(x: Float, y: Float, r: Float) {
    drawCircle(Sun, r, Offset(x, y))
    for (i in 0 until 8) {
        val a = i * PI.toFloat() / 4
        line(x + cos(a) * r * 1.4f, y + sin(a) * r * 1.4f, x + cos(a) * r * 1.75f, y + sin(a) * r * 1.75f, Sun, r * 0.28f)
    }
}

private fun DrawScope.moon(x: Float, y: Float, r: Float, color: Color) {
    val full = Path().apply { addOval(Rect(Offset(x, y), r)) }
    val bite = Path().apply { addOval(Rect(Offset(x + r * 0.55f, y - r * 0.35f), r * 0.85f)) }
    drawPath(Path.combine(PathOperation.Difference, full, bite), color)
}

private fun DrawScope.cloud(x: Float, y: Float, color: Color) {
    drawCircle(color, 7f, Offset(x - 8f, y + 1f))
    drawCircle(color, 10f, Offset(x + 1f, y - 3f))
    drawCircle(color, 6.5f, Offset(x + 10f, y + 1.5f))
    drawRect(color, Offset(x - 8f, y - 1f), Size(18f, 9f))
}

private fun DrawScope.drops(xs: List<Float>, length: Float, color: Color) = xs.forEachIndexed { i, x ->
    val top = 32f + (i % 2) * 3f
    line(x + length * 0.3f, top, x, top + length, color)
}

private fun DrawScope.flakes(xs: List<Float>, color: Color) = xs.forEachIndexed { i, x -> drawCircle(color, 2.4f, Offset(x, 34f + (i % 2) * 6f)) }
