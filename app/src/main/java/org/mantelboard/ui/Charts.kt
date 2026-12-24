package org.mantelboard.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import kotlinx.serialization.json.JsonObject
import org.mantelboard.data.Point
import org.mantelboard.model.MetricConfig
import java.time.Instant
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin

fun show(m: MetricConfig, v: Double): String {
    val number = if (abs(v) >= 1_000_000) "%,.1fM".format(v / 1_000_000) else "%,.${m.decimals}f".format(v)
    val gap = if (m.unit.isEmpty() || m.unit.startsWith("%") || m.unit.startsWith("°")) "" else " "
    return "${m.prefix}$number$gap${m.unit}"
}

@Composable
private fun Name(m: MetricConfig) = Text(m.name, 1.05, color = LocalLook.current.quiet, weight = FontWeight.Medium)

@Composable
private fun withMetric(o: JsonObject, s: Scene, content: @Composable (MetricConfig, List<Point>) -> Unit) {
    val m = single(s.config.metrics, o) { it.id } ?: return Hint("Add a number in Settings")
    val points = s.board.metrics[m.id].orEmpty()
    if (points.isEmpty()) return Hint("${m.name}: ${s.board.problems["metric:${m.id}"] ?: "waiting for a value"}")
    content(m, points)
}

@Composable
fun MetricTile(o: JsonObject, s: Scene) = withMetric(o, s) { m, points ->
    Column(Modifier.fillMaxSize()) {
        Name(m)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) { BigText(show(m, points.last().value), weight = FontWeight.Medium, most = 7) }
        m.target?.let { Text("Target ${show(m, it)}", 0.95, color = LocalLook.current.quiet) }
    }
}

@Composable
fun GraphTile(o: JsonObject, s: Scene) = withMetric(o, s) { m, all ->
    val look = LocalLook.current
    val points = thin(all, 240)
    val ticks = ticks(points.minOf { it.value }.let { low -> m.target?.let { minOf(low, it) } ?: low }, points.maxOf { it.value }.let { high -> m.target?.let { maxOf(high, it) } ?: high })
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { Name(m) }
            Text(show(m, points.last().value), 1.9, weight = FontWeight.Medium)
        }
        Spacer(Modifier.height(units(0.5)))
        Row(Modifier.weight(1f)) {
            Box(Modifier.width(units(3.4)).fillMaxHeight()) {
                ticks.forEachIndexed { i, t ->
                    // Each label is centred on its own gridline.
                    Text(axisLabel(t), 0.85, Modifier.align(androidx.compose.ui.BiasAlignment(1f, 1f - 2f * i / (ticks.size - 1))).padding(end = units(0.4)), color = look.quiet, align = TextAlign.End)
                }
            }
            Canvas(Modifier.weight(1f).fillMaxHeight().padding(vertical = units(0.52))) {
                val low = ticks.first()
                val span = ticks.last() - low
                fun y(v: Double) = (size.height * (1 - (v - low) / span)).toFloat()
                ticks.forEach { drawLine(look.line, Offset(0f, y(it)), Offset(size.width, y(it)), 1f) }
                line(points, look, ::y)
                m.target?.let { drawLine(look.quiet, Offset(0f, y(it)), Offset(size.width, y(it)), 1.5f * density, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f * density, 4f * density))) }
            }
        }
        Row(Modifier.fillMaxWidth().padding(start = units(3.4), top = units(0.2))) {
            Text(whenLabel(points.first(), s), 0.85, Modifier.weight(1f), color = look.quiet)
            m.target?.let { Text("Dashed: target ${show(m, it)}", 0.85, color = look.quiet) }
            Text(whenLabel(points.last(), s), 0.85, Modifier.weight(1f), color = look.quiet, align = TextAlign.End)
        }
    }
}

private fun DrawScope.line(points: List<Point>, look: Look, y: (Double) -> Float) {
    val first = points.first().at ?: 0
    val span = ((points.last().at ?: 0) - first).coerceAtLeast(1)
    val r = 4f * density
    // Room on the right so that the end dot is not cut.
    val spots = points.map { Offset(((it.at ?: 0) - first) / span.toFloat() * (size.width - r), y(it.value)) }
    if (spots.size > 1) {
        val path = Path().apply { spots.forEachIndexed { i, p -> if (i == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y) } }
        val area = Path().apply { addPath(path); lineTo(spots.last().x, size.height); lineTo(spots.first().x, size.height); close() }
        drawPath(area, look.accent.copy(alpha = 0.1f))
        drawPath(path, look.accent, style = Stroke(2f * density, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
    val end = if (spots.size > 1) spots.last() else Offset(size.width - r, y(points.last().value))
    drawCircle(look.tile, r + 2f * density, end)
    drawCircle(look.accent, r, end)
}

private fun whenLabel(p: Point, s: Scene): String {
    val at = Instant.ofEpochMilli(p.at ?: return "").atZone(s.now.zone)
    return if (at.toLocalDate() == s.today) s.clock(at) else at.format(java.time.format.DateTimeFormatter.ofPattern("d MMM"))
}

private fun axisLabel(v: Double) = when {
    abs(v) >= 1_000_000 -> "${trimNumber(v / 1_000_000)}M"
    abs(v) >= 10_000 -> "${trimNumber(v / 1000)}K"
    abs(v) < 1 && v != 0.0 -> "%.2f".format(v)
    else -> trimNumber(v)
}

/** Three to five round numbers that cover the range. */
fun ticks(low: Double, high: Double): List<Double> {
    val span = (high - low).takeIf { it > 0 } ?: abs(high).takeIf { it > 0 } ?: 1.0
    val rough = span / 3
    val power = 10.0.pow(floor(log10(rough)))
    val step = listOf(1.0, 2.0, 5.0, 10.0).first { it * power >= rough * 0.999 } * power
    val start = floor(low / step)
    var count = 1
    while ((start + count) * step < high || count < 2) count++
    return (0..count).map { (start + it) * step }
}

/** Keeps the newest point and evenly spaced earlier ones. */
fun thin(points: List<Point>, most: Int): List<Point> {
    val step = (points.size + most - 1) / most
    return if (step <= 1) points else points.filterIndexed { i, _ -> (points.size - 1 - i) % step == 0 }
}

@Composable
fun GaugeTile(o: JsonObject, s: Scene) = withMetric(o, s) { m, points ->
    val look = LocalLook.current
    val value = points.last().value
    fun share(v: Double) = if (m.max > m.min) ((v - m.min) / (m.max - m.min)).coerceIn(0.0, 1.0).toFloat() else 0f
    Column(Modifier.fillMaxSize()) {
        Name(m)
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                // Three quarters of a circle would waste height, so this is a half circle and a little more.
                val stroke = minOf(size.width, size.height * 1.5f) * 0.075f
                val r = minOf(size.width / 2, size.height / 1.32f) - stroke
                val c = Offset(size.width / 2, r + stroke)
                val box = Size(r * 2, r * 2)
                drawArc(look.line, 160f, 220f, false, c - Offset(r, r), box, style = Stroke(stroke, cap = StrokeCap.Round))
                if (share(value) > 0) drawArc(look.accent, 160f, 220f * share(value), false, c - Offset(r, r), box, style = Stroke(stroke, cap = StrokeCap.Round))
                m.target?.let {
                    val a = Math.toRadians(160.0 + 220 * share(it))
                    fun at(d: Float) = c + Offset((cos(a) * d).toFloat(), (sin(a) * d).toFloat())
                    drawLine(look.text, at(r - stroke), at(r + stroke), 2f * density)
                }
            }
            BigText(show(m, value), Modifier.fillMaxWidth(0.52f).fillMaxHeight(0.34f), weight = FontWeight.Medium, most = 4, align = TextAlign.Center)
        }
        Text(m.target?.let { "Target ${show(m, it)}" } ?: "${show(m, m.min)} to ${show(m, m.max)}", 0.95, Modifier.align(Alignment.CenterHorizontally), color = look.quiet)
    }
}
