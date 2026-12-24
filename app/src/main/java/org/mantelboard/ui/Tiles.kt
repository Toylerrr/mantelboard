package org.mantelboard.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import org.mantelboard.data.Event
import org.mantelboard.data.HaState
import org.mantelboard.data.Immich
import org.mantelboard.engine.Board
import org.mantelboard.engine.Engine
import org.mantelboard.model.CameraType
import org.mantelboard.model.Config
import org.mantelboard.model.Countdown
import org.mantelboard.model.Page
import org.mantelboard.model.TileType
import org.mantelboard.model.flag
import org.mantelboard.model.int
import org.mantelboard.model.text
import org.mantelboard.model.texts

/** What every tile needs: the data, the time, and the engine for pictures and taps. */
class Scene(val board: Board, val now: ZonedDateTime, val engine: Engine?) {
    val config: Config get() = board.config
    val today: LocalDate get() = now.toLocalDate()
    val seconds: Long get() = now.toEpochSecond()

    fun clock(at: ZonedDateTime, suffix: Boolean = true): String =
        at.format(DateTimeFormatter.ofPattern(if (config.clock24) "HH:mm" else if (suffix) "h:mm a" else "h:mm", Locale.getDefault()))

    fun clock(at: Instant) = clock(at.atZone(now.zone))
}

@Composable
fun TileContent(page: Page, scene: Scene) {
    val o = page.opts
    when (page.type) {
        TileType.CLOCK -> ClockTile(o, scene)
        TileType.WEATHER -> WeatherTile(o, scene)
        TileType.MONTH -> MonthTile(o, scene)
        TileType.AGENDA -> AgendaTile(o, scene)
        TileType.NEWS -> NewsTile(o, scene)
        TileType.QUOTE -> QuoteTile(scene)
        TileType.COUNTDOWN -> CountdownTile(o, scene)
        TileType.DEVICES -> DevicesTile(o, scene)
        TileType.ENTITIES -> EntitiesTile(o, scene)
        TileType.CAMERA -> CameraTile(o, scene)
        TileType.PHOTOS -> PhotosTile(o, scene)
        TileType.MESSAGE -> MessageTile(o, scene)
        TileType.LOGO -> LogoTile(scene)
        TileType.METRIC -> MetricTile(o, scene)
        TileType.GRAPH -> GraphTile(o, scene)
        TileType.GAUGE -> GaugeTile(o, scene)
    }
}

/** Picks the items a tile was set to show, or all of them. */
fun <T> chosen(all: List<T>, opts: JsonObject, id: (T) -> String): List<T> {
    val ids = opts.texts("ids")
    return if (ids.isEmpty()) all else ids.mapNotNull { want -> all.find { id(it) == want } }
}

/** One item: the one chosen by id, else the one at the tile's place in a starting layout. */
fun <T> single(all: List<T>, opts: JsonObject, id: (T) -> String): T? =
    opts.text("id").takeIf { it.isNotEmpty() }?.let { want -> all.find { id(it) == want } } ?: all.getOrNull(opts.int("slot", 0))

/** A column that leaves out rows that do not fit, instead of cutting one in half. */
@Composable
fun FitColumn(modifier: Modifier = Modifier, gap: Dp = 0.dp, content: @Composable () -> Unit) {
    Layout(content, modifier) { measurables, constraints ->
        val space = gap.roundToPx()
        val loose = Constraints(maxWidth = constraints.maxWidth)
        val placeables = measurables.map { it.measure(loose) }
        var used = 0
        val shown = placeables.takeWhile { p ->
            val next = used + (if (used == 0) 0 else space) + p.height
            (next <= constraints.maxHeight).also { if (it) used = next }
        }
        layout(constraints.maxWidth, if (constraints.hasBoundedHeight) constraints.maxHeight else used) {
            var y = 0
            shown.forEach { p -> p.place(0, y); y += p.height + space }
        }
    }
}

@Composable
private fun Heading(text: String, modifier: Modifier = Modifier) =
    Text(text, 0.95, modifier, color = LocalLook.current.accent, weight = FontWeight.SemiBold, condensed = true)

@Composable
fun Hint(text: String) = Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
    Text(text, 1, color = LocalLook.current.quiet, lines = 4, align = TextAlign.Center)
}

@Composable
private fun Titled(title: String, content: @Composable () -> Unit) = Column(Modifier.fillMaxSize()) {
    Heading(title)
    Spacer(Modifier.height(units(0.45)))
    Box(Modifier.weight(1f)) { content() }
}

// --- Time ------------------------------------------------------------------------------

@Composable
private fun ClockTile(o: JsonObject, s: Scene) {
    val look = LocalLook.current
    val zone = o.text("timezone").takeIf { it.isNotEmpty() }?.let { runCatching { ZoneId.of(it) }.getOrNull() }
    val at = if (zone != null) s.now.withZoneSameInstant(zone) else s.now
    val time = s.clock(at, suffix = false) + if (o.flag("seconds")) at.format(DateTimeFormatter.ofPattern(":ss")) else ""
    val half = if (s.config.clock24) "" else at.format(DateTimeFormatter.ofPattern("a", Locale.getDefault()))
    val date = at.format(DateTimeFormatter.ofPattern(if (o.flag("shortDate")) "EEE d MMM" else "EEEE d MMMM", Locale.getDefault()))
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
        if (o.text("label").isNotEmpty()) Heading(o.text("label"))
        if (o.flag("flip")) {
            Row(Modifier.weight(3f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(units(0.3)), verticalAlignment = Alignment.CenterVertically) {
                time.forEach { c -> if (c.isDigit()) FlipDigit(c, Modifier.weight(1f)) else Text("$c", 3, weight = FontWeight.Medium) }
            }
        } else {
            Box(Modifier.weight(3f), contentAlignment = Alignment.CenterStart) {
                Row {
                    BigText(time, Modifier.weight(1f, fill = false).alignByBaseline(), least = 1)
                    if (half.isNotEmpty()) Text(half, 1.5, Modifier.alignByBaseline().padding(start = units(0.5)), color = look.quiet, weight = FontWeight.Medium)
                }
            }
        }
        if (!o.flag("hideDate")) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
            BigText(date, color = look.accent, weight = FontWeight.Medium, most = 3)
        }
    }
}

@Composable
private fun FlipDigit(digit: Char, modifier: Modifier) {
    val look = LocalLook.current
    Box(modifier.fillMaxHeight().padding(vertical = units(0.3)).clip(RoundedCornerShape(units(0.4))).background(look.line), contentAlignment = Alignment.Center) {
        androidx.compose.animation.AnimatedContent(
            digit, label = "digit",
            transitionSpec = {
                androidx.compose.animation.ContentTransform(
                    androidx.compose.animation.slideInVertically(tween(350)) { -it }, androidx.compose.animation.slideOutVertically(tween(350)) { it },
                )
            },
        ) { BigText("$it", Modifier.fillMaxSize(), weight = FontWeight.Medium, align = TextAlign.Center) }
        Box(Modifier.fillMaxWidth().height(units(0.12)).background(look.tile))
    }
}

@Composable
private fun CountdownTile(o: JsonObject, s: Scene) {
    val list = chosen(s.config.countdowns, o, Countdown::id).mapNotNull { c -> daysUntil(c, s.today)?.let { c to it } }.sortedBy { it.second }
    if (list.isEmpty()) return Hint(if (s.config.countdowns.isEmpty()) "Add a countdown in Settings" else "Nothing to count down to")
    val look = LocalLook.current
    fun words(d: Long) = if (d == 0L) "Today" else if (d == 1L) "day" else "days"
    if (list.size == 1) {
        val (c, days) = list[0]
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.Bottom) {
                BigText(if (days == 0L) "Today" else "$days", Modifier.weight(1f, fill = false), color = look.accent, most = 12)
                if (days > 0) Text(words(days), 1.4, Modifier.padding(start = units(0.5), bottom = units(0.6)), color = look.quiet)
            }
            Text(c.name, 1.3, weight = FontWeight.Medium, lines = 2)
        }
    } else FitColumn(Modifier.fillMaxSize(), units(0.5)) {
        list.forEach { (c, days) ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(c.name, 1.25, Modifier.weight(1f), weight = FontWeight.Medium)
                Text(if (days == 0L) "Today" else "$days ${words(days)}", 1.25, Modifier.padding(start = units(0.6)), color = look.accent, weight = FontWeight.SemiBold)
            }
        }
    }
}

fun daysUntil(c: Countdown, today: LocalDate): Long? {
    val date = runCatching { LocalDate.parse(c.date) }.getOrNull() ?: return null
    val next = if (c.yearly && date < today) date.plusYears(ChronoUnit.YEARS.between(date, today)).let { if (it < today) date.plusYears(ChronoUnit.YEARS.between(date, today) + 1) else it } else date
    return ChronoUnit.DAYS.between(today, next).takeIf { it >= 0 }
}

// --- Weather ---------------------------------------------------------------------------

private fun degrees(v: Double?) = v?.let { "${it.roundToInt()}°" } ?: "–"

@Composable
private fun WeatherTile(o: JsonObject, s: Scene) {
    val w = s.board.weather ?: return Hint(s.board.problems["weather"]?.let { "Weather: $it" } ?: "Choose a location in Settings")
    val look = LocalLook.current
    val theme = s.config.screen.theme
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val days = w.days.filter { it.date > s.today }
        val showDays = !o.flag("hideDays") && days.isNotEmpty() && maxHeight > units(9)
        // A short tile gives its height to the temperature, and names the place beside it.
        val short = maxHeight < units(13)
        val place = s.config.location.name
        val showCredit = w.credit.isNotEmpty() && maxHeight > units(6)
        val columns = floor(maxWidth / units(3.3)).toInt().coerceIn(1, 6)
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.weight(1f).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    if (place.isNotEmpty() && !short) Heading(place)
                    BigText(degrees(w.now.temp), Modifier.weight(1f), most = 9)
                    Text(if (short && place.isNotEmpty()) "${w.now.text} · $place" else w.now.text, 1.2, weight = FontWeight.Medium)
                    val details = listOfNotNull(
                        w.now.feels?.let { "Feels ${degrees(it)}" }, w.now.wind?.let { "Wind ${it.roundToInt()} ${w.now.windUnit}" },
                        w.days.find { it.date == s.today }?.rain?.takeIf { it >= 10 }?.let { "Rain $it%" },
                    )
                    Text(details.joinToString("  ·  "), 0.9, color = look.quiet)
                }
                BoxWithConstraints(Modifier.fillMaxHeight(), contentAlignment = Alignment.Center) {
                    SkyIcon(w.now.sky, w.now.night, theme, Modifier.size(minOf(maxHeight, units(7))))
                }
            }
            if (showDays) Row(Modifier.fillMaxWidth().padding(top = units(0.5))) {
                days.take(columns).forEach { d ->
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(d.date.format(DateTimeFormatter.ofPattern("EEE")), 0.95, color = look.quiet, weight = FontWeight.SemiBold, condensed = true)
                        SkyIcon(d.sky, false, theme, Modifier.size(units(2.1)))
                        Row {
                            Text(degrees(d.high), 1, weight = FontWeight.Medium)
                            Text(degrees(d.low), 1, Modifier.padding(start = units(0.3)), color = look.quiet)
                        }
                    }
                }
            }
            if (showCredit) Text(w.credit, 0.6, Modifier.align(Alignment.End), color = look.quiet)
        }
    }
}

// --- Calendars -------------------------------------------------------------------------

private class Dated(val event: Event, val color: Color)

private fun events(s: Scene, o: JsonObject): List<Dated> = chosen(s.config.calendars, o) { it.id }.flatMap { c ->
    s.board.calendars[c.id].orEmpty().map { Dated(it, hex(c.color) ?: Color.Gray) }
}.sortedWith(compareBy({ !it.event.allDay }, { it.event.start }))

@Composable
private fun MonthTile(o: JsonObject, s: Scene) {
    val look = LocalLook.current
    val weeks = o.int("weeks", 5).coerceIn(1, 8)
    val first = s.today.minusDays(((s.today.dayOfWeek.value - s.config.weekStart + 7) % 7).toLong())
    val last = first.plusDays(weeks * 7L - 1)
    val all = events(s, o)
    val name = DateTimeFormatter.ofPattern("MMMM", Locale.getDefault())
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(bottom = units(0.3))) {
            Heading(if (first.month == last.month) first.format(name) else "${first.format(name)} – ${last.format(name)}")
        }
        Row(Modifier.fillMaxWidth()) {
            for (d in 0L..6L) Text(first.plusDays(d).format(DateTimeFormatter.ofPattern("EEE")), 0.85, Modifier.weight(1f).padding(start = units(0.35)), color = look.quiet, weight = FontWeight.Medium, condensed = true)
        }
        for (w in 0 until weeks) Row(Modifier.weight(1f).fillMaxWidth()) {
            for (d in 0L..6L) {
                val day = first.plusDays(w * 7 + d)
                Day(day, all.filter { it.event.firstDay <= day && it.event.lastDay >= day }, s, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun Day(day: LocalDate, items: List<Dated>, s: Scene, modifier: Modifier) {
    val look = LocalLook.current
    val isToday = day == s.today
    Column(modifier.fillMaxHeight().padding(units(0.12)).clip(RoundedCornerShape(units(0.25))).background(if (isToday) look.accent.copy(alpha = 0.16f) else look.line.copy(alpha = 0.32f))
        .padding(horizontal = units(0.3), vertical = units(0.15)).alpha(if (day < s.today) 0.45f else 1f)) {
        val label = if (day.dayOfMonth == 1) day.format(DateTimeFormatter.ofPattern("d MMM")) else "${day.dayOfMonth}"
        Text(label, 0.95, color = if (isToday) look.accent else look.text, weight = if (isToday) FontWeight.SemiBold else FontWeight.Medium)
        BoxWithConstraints(Modifier.weight(1f)) {
            val rows = floor(maxHeight / units(1.12)).toInt()
            val shown = if (items.size <= rows) items else items.take((rows - 1).coerceAtLeast(0))
            Column {
                shown.forEach { e ->
                    Row(Modifier.height(units(1.12)).padding(vertical = units(0.05)), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.width(units(0.18)).fillMaxHeight().background(e.color))
                        Text(e.event.title, 0.78, Modifier.padding(start = units(0.25)), condensed = true, weight = FontWeight.Medium)
                    }
                }
                if (shown.size < items.size && rows > 0) Text("+${items.size - shown.size}", 0.75, color = look.quiet, condensed = true, weight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun AgendaTile(o: JsonObject, s: Scene) {
    if (s.config.calendars.isEmpty()) return Hint("Add a calendar in Settings")
    val look = LocalLook.current
    val until = s.today.plusDays(o.int("days", 14).coerceIn(1, 60).toLong())
    val now = s.now.toInstant()
    val byDay = events(s, o).filter { it.event.end > now || (it.event.end == it.event.start && it.event.start >= now) }
        .flatMap { e ->
            // An event that lasts several days appears once, on the first day that is still to come.
            listOf(maxOf(e.event.firstDay, s.today) to e)
        }.filter { it.first <= until }.groupBy({ it.first }, { it.second }).toSortedMap()
    if (byDay.isEmpty()) return Hint("Nothing planned")
    FitColumn(Modifier.fillMaxSize(), units(0.4)) {
        byDay.entries.forEachIndexed { i, (day, list) ->
            val title = when (day) {
                s.today -> "Today"
                s.today.plusDays(1) -> "Tomorrow"
                else -> day.format(DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.getDefault()))
            }
            list.forEachIndexed { n, e ->
                // The heading is part of the first row, so it is never left alone at the bottom.
                Column {
                    if (n == 0) Heading(title, Modifier.padding(top = units(if (i == 0) 0 else 0.5), bottom = units(0.35)))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.width(units(0.22)).height(units(1.5)).background(e.color))
                        val time = when {
                            e.event.allDay -> "All day"
                            e.event.start <= now -> "Now"
                            else -> s.clock(e.event.start)
                        }
                        Text(time, 0.95, Modifier.width(units(5.2)).padding(start = units(0.5)), color = look.quiet, weight = FontWeight.Medium)
                        Text(e.event.title, 1.15, Modifier.weight(1f), weight = FontWeight.Medium)
                    }
                }
            }
        }
    }
}

// --- Words -----------------------------------------------------------------------------

@Composable
private fun NewsTile(o: JsonObject, s: Scene) {
    val look = LocalLook.current
    // One from each source in turn, so that a busy source does not crowd out the rest.
    val sources = chosen(s.config.feeds, o) { it.id }.map { f -> s.board.news[f.id].orEmpty().map { f.name to it } }
    val all = (0 until (sources.maxOfOrNull { it.size } ?: 0)).flatMap { i -> sources.mapNotNull { it.getOrNull(i) } }
    if (all.isEmpty()) return Hint(if (s.config.feeds.isEmpty()) "Add a news feed in Settings" else "No headlines yet")
    val start = ((s.seconds / 15) % all.size).toInt()
    FitColumn(Modifier.fillMaxSize(), units(0.55)) {
        for (i in all.indices) {
            val (source, headline) = all[(start + i) % all.size]
            Column {
                if (source.isNotEmpty()) Text(source, 0.8, color = look.accent, weight = FontWeight.SemiBold, condensed = true)
                Text(headline, 1.2, weight = FontWeight.Medium, lines = 2)
            }
        }
    }
}

@Composable
private fun QuoteTile(s: Scene) {
    val list = s.config.quotes.filter { it.text.isNotBlank() }.ifEmpty { BuiltInQuotes }
    val q = list[(s.today.toEpochDay() % list.size).toInt()]
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) { BigText(q.text, weight = FontWeight.Normal, lines = 6, most = 2.4) }
        if (q.by.isNotEmpty()) Text(q.by, 0.95, color = LocalLook.current.quiet)
    }
}

@Composable
private fun MessageTile(o: JsonObject, s: Scene) {
    val own = o.text("text")
    val list = if (own.isNotEmpty()) listOf(own) else chosen(s.config.messages, o) { it.id }.map { it.text }.filter(String::isNotBlank).ifEmpty { listOf(s.config.welcome).filter(String::isNotBlank) }
    if (list.isEmpty()) return Hint("Write a message in Settings")
    val text = list[((s.seconds / 20) % list.size).toInt()]
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { BigText(text, weight = FontWeight.Medium, lines = 6, most = 4, align = TextAlign.Center) }
}

// --- Things at home ----------------------------------------------------------------------

@Composable
private fun DevicesTile(o: JsonObject, s: Scene) {
    val list = chosen(s.config.devices, o) { it.id }
    if (list.isEmpty()) return Hint("Add a device in Settings")
    val look = LocalLook.current
    Titled("Devices") {
        FitColumn(Modifier.fillMaxSize(), units(0.35)) {
            list.forEach { d ->
                val status = s.board.devices[d.id]
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(units(0.6)).background(if (status == null) look.line else if (status.up) look.good else look.bad, CircleShape))
                    Text(d.name.ifEmpty { d.host }, 1.1, Modifier.weight(1f).padding(start = units(0.6)), weight = FontWeight.Medium)
                    Text(if (status == null) "…" else if (status.up) "${status.millis} ms" else "Down", 1, color = if (status?.up == false) look.bad else look.quiet, weight = if (status?.up == false) FontWeight.SemiBold else FontWeight.Normal)
                }
            }
        }
    }
}

/** Plain words for the states that Home Assistant names for machines. */
fun stateWords(e: HaState): String {
    val kind = (e.attributes["device_class"] as? kotlinx.serialization.json.JsonPrimitive)?.content
    val number = e.state.toDoubleOrNull()
    return when {
        e.state == "unavailable" || e.state == "unknown" -> "–"
        number != null && !number.isFinite() -> "–"
        number != null -> "${trimNumber(number)}${if (e.unit.isEmpty() || e.unit.startsWith("°") || e.unit == "%") "" else " "}${e.unit}"
        e.entity_id.startsWith("binary_sensor.") && kind in setOf("door", "garage_door", "opening", "window") -> if (e.state == "on") "Open" else "Closed"
        e.entity_id.startsWith("binary_sensor.") && kind in setOf("motion", "occupancy", "presence", "smoke", "gas", "moisture") -> if (e.state == "on") "Detected" else "Clear"
        else -> e.state.replace('_', ' ').replaceFirstChar(Char::uppercase)
    }
}

fun trimNumber(v: Double): String = if (v % 1.0 == 0.0) "%,d".format(v.toLong()) else "%,.1f".format(v)

@Composable
private fun EntitiesTile(o: JsonObject, s: Scene) {
    val list = chosen(s.config.entities, o) { it.id }
    if (list.isEmpty()) return Hint("Choose Home Assistant entities in Settings")
    val look = LocalLook.current
    val offline = s.board.problems["homeassistant"] != null
    Titled(o.text("title").ifEmpty { "Home" } + if (offline) " (offline)" else "") {
        FitColumn(Modifier.fillMaxSize().alpha(if (offline) 0.5f else 1f), units(0.3)) {
            list.forEach { e ->
                val state = s.board.entities[e.entity]
                val on = state?.state == "on"
                val tap = if (e.control) Modifier.clickable { s.engine?.tap(e.entity) } else Modifier
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(units(0.3))).then(tap).padding(vertical = units(0.1)), verticalAlignment = Alignment.CenterVertically) {
                    Text(e.name.ifEmpty { state?.name ?: e.entity }, 1.1, Modifier.weight(1f), weight = FontWeight.Medium)
                    if (e.control && !e.entity.startsWith("scene.") && !e.entity.startsWith("script.")) Switch(on)
                    else Text(if (e.control) "Run" else state?.let(::stateWords) ?: "–", 1.1, Modifier.padding(start = units(0.5)), color = if (on || e.control) look.accent else look.quiet, weight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun Switch(on: Boolean) {
    val look = LocalLook.current
    Box(Modifier.width(units(2.3)).height(units(1.3)).clip(CircleShape).background(if (on) look.accent else look.line).padding(units(0.18)), contentAlignment = if (on) Alignment.CenterEnd else Alignment.CenterStart) {
        Box(Modifier.size(units(0.94)).background(if (on) look.tile else look.quiet, CircleShape))
    }
}

// --- Pictures ----------------------------------------------------------------------------

@Composable
private fun CameraTile(o: JsonObject, s: Scene) {
    val list = o.texts("ids").mapNotNull { id -> s.config.cameras.find { it.id == id } }.ifEmpty { listOfNotNull(single(s.config.cameras, o) { it.id }) }
    if (list.isEmpty()) return Hint("Add a camera in Settings")
    val every = o.int("every", 10).coerceIn(3, 3600)
    val camera = list[((s.seconds / every) % list.size).toInt()]
    val fill = o.text("fit") == "fill"
    val engine = s.engine
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        var note: String? = null
        if (engine == null) Unit
        else if (o.flag("live") || camera.type == CameraType.RTSP) LiveCamera(engine, camera, sound = false, fill = fill, modifier = Modifier.fillMaxSize())
        else {
            val shot = cameraShots(engine, camera, camera.refresh.toDouble())
            shot.image?.let { Image(it, camera.name, Modifier.fillMaxSize(), contentScale = if (fill) ContentScale.Crop else ContentScale.Fit) }
            note = if (shot.image != null) s.clock(Instant.ofEpochMilli(shot.at)) else shot.problem
        }
        if (!o.flag("hideName")) Text(
            listOfNotNull(camera.name, note).joinToString("  ·  "), 0.9,
            Modifier.align(Alignment.BottomStart).padding(units(0.4)).background(Color(0xA6000000), RoundedCornerShape(units(0.25))).padding(horizontal = units(0.45), vertical = units(0.12)),
            color = Color.White, weight = FontWeight.Medium,
        )
    }
}

@Composable
private fun picture(file: File?, maxSide: Int): ImageBitmap? {
    val image by produceState<ImageBitmap?>(null, file, file?.lastModified()) {
        value = file?.let { f -> runCatching { decodePicture(f.readBytes(), maxSide)?.asImageBitmap() }.getOrNull() }
    }
    return image
}

/** Either a photo stored on the board or the id of one in Immich. */
private data class Photo(val file: File?, val immich: String = "")

@Composable
private fun PhotosTile(o: JsonObject, s: Scene) {
    val chosen = o.texts("ids").filter { id -> s.config.albums.any { it.id == id } }
    val photos = remember(s.board.photos, s.board.albums, s.config.albums, chosen) {
        // Without a choice of albums the tile shows everything there is.
        val albums = chosen.ifEmpty { s.config.albums.map { it.id } }.flatMap { s.board.albums[it].orEmpty() }.distinct()
        (if (chosen.isEmpty()) s.board.photos.map { Photo(it) } else emptyList()) + albums.map { Photo(null, it) }
    }
    if (photos.isEmpty()) {
        if (s.config.albums.isEmpty()) return Hint("Add photos in Settings")
        val problem = s.config.albums.firstNotNullOfOrNull { s.board.problems["album:${it.id}"] }
        return Hint(problem?.let { "Immich: $it" } ?: if (s.config.albums.all { it.id in s.board.albums }) "No photos in these albums" else "Loading photos…")
    }
    val every = o.int("every", 60).coerceIn(5, 86_400)
    val turn = s.seconds / every
    val round = turn / photos.size
    // Each round has its own order, which stays the same while the round lasts.
    val order = remember(photos, round, o.flag("inOrder")) { if (o.flag("inOrder")) photos else photos.shuffled(Random(round)) }
    val photo = order[(turn % photos.size).toInt()]

    // The last photo stays until the next one has arrived.
    var shown by remember { mutableStateOf<ImageBitmap?>(null) }
    val immich = s.config.immich
    LaunchedEffect(photo, immich) {
        val next = try {
            withContext(Dispatchers.IO) { photo.file?.readBytes() ?: Immich.picture(immich, photo.immich) }.let { decodePicture(it, 1920) }?.asImageBitmap()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null // A photo that was just deleted, or a server that is restarting. The next turn tries another.
        }
        if (next != null) shown = next
    }
    Crossfade(shown, Modifier.fillMaxSize(), tween(1500), label = "photo") { image ->
        if (image != null) Image(image, null, Modifier.fillMaxSize(), contentScale = if (o.text("fit") == "fit") ContentScale.Fit else ContentScale.Crop)
    }
}

@Composable
private fun LogoTile(s: Scene) {
    val logo = s.board.logo
    if (logo == null && s.config.welcome.isBlank()) return Hint("Add a logo in Settings")
    if (logo == null) return Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) { BigText(s.config.welcome, weight = FontWeight.SemiBold, lines = 2, most = 4) }
    picture(logo, 1024)?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
}
