package org.mantelboard.engine

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import org.mantelboard.data.Cameras
import org.mantelboard.data.DeviceStatus
import org.mantelboard.data.Devices
import org.mantelboard.data.Event
import org.mantelboard.data.HaState
import org.mantelboard.data.HomeAssistant
import org.mantelboard.data.Immich
import org.mantelboard.data.Http
import org.mantelboard.data.Ics
import org.mantelboard.data.Link
import org.mantelboard.data.Metrics
import org.mantelboard.data.News
import org.mantelboard.data.OpenMeteo
import org.mantelboard.data.Point
import org.mantelboard.data.Reading
import org.mantelboard.data.StateChange
import org.mantelboard.data.Trouble
import org.mantelboard.data.Weather
import org.mantelboard.data.explain
import org.mantelboard.model.AppJson
import org.mantelboard.model.FIRST_LAYOUT
import org.mantelboard.model.CalendarConfig
import org.mantelboard.model.CameraConfig
import org.mantelboard.model.CameraType
import org.mantelboard.model.Config
import org.mantelboard.model.MetricConfig
import org.mantelboard.model.MetricSource
import org.mantelboard.model.Origin
import org.mantelboard.model.Sighting
import java.io.File
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.math.min

/** Everything the board draws, as one unchanging picture of the moment. */
data class Board(
    val config: Config = Config(),
    val weather: Weather? = null,
    val calendars: Map<String, List<Event>> = emptyMap(),
    val news: Map<String, List<String>> = emptyMap(),
    val devices: Map<String, DeviceStatus> = emptyMap(),
    val metrics: Map<String, List<Point>> = emptyMap(),
    val entities: Map<String, HaState> = emptyMap(),
    val photos: List<File> = emptyList(),
    /** The photos in each Immich album, by id. */
    val albums: Map<String, List<String>> = emptyMap(),
    val logo: File? = null,
    /** What failed last time it was refreshed, by job name such as `calendar:ab12`. */
    val problems: Map<String, String> = emptyMap(),
)

data class Alert(val camera: CameraConfig, val sighting: Sighting, val seconds: Int, val number: Long)
data class Notice(val text: String, val seconds: Int, val number: Long)

/** Keeps every source fresh, remembers the last good answer, and raises alerts. */
class Engine(
    val store: Store,
    private val openMeteo: OpenMeteo = OpenMeteo(),
    /** Whether Android lets the app open itself after a restart. */
    val canStartAtBoot: Boolean = false,
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val ha = HomeAssistant(scope)
    val cameras = Cameras(ha)

    private val mutableBoard = MutableStateFlow(Board())
    val board: StateFlow<Board> = mutableBoard
    val config: Config get() = board.value.config

    val alert = MutableStateFlow<Alert?>(null)
    val notice = MutableStateFlow<Notice?>(null)

    /** Whether something asked for the screen to be on or off. Null follows the night hours. */
    val screenOn = MutableStateFlow<Boolean?>(null)

    /** The id of the layout on the screen. */
    val layout = MutableStateFlow(FIRST_LAYOUT)

    /** Moves to the next layout, or the one before with -1. After the last comes the first. */
    fun turnLayout(step: Int) {
        val ids = config.screen.layouts.map { it.id }
        val at = ids.indexOf(layout.value).coerceAtLeast(0)
        layout.value = ids[(at + step).mod(ids.size)]
    }

    private class Running(val settings: Any?, val job: Job)
    private val running = mutableMapOf<String, Running>()
    private val lastAlert = mutableMapOf<String, Long>()
    private var counter = 0L

    init {
        val history = runCatching { AppJson.decodeFromString<Map<String, List<SavedPoint>>>(store.read(HISTORY) ?: "{}") }.getOrDefault(emptyMap())
        mutableBoard.value = Board(
            config = store.loadConfig(), photos = store.photos(), logo = store.logo(),
            metrics = history.mapValues { (_, points) -> points.map { Point(it.at, it.value) } },
        )
        scope.launch { ha.changes.collect(::onEntity) }
        scope.launch {
            ha.status.collect { s ->
                if (s.link == Link.CONNECTED) refreshEntities()
                problem("homeassistant", s.message.takeIf { s.link == Link.ERROR })
            }
        }
        scope.launch {
            while (true) {
                delay(5 * 60_000)
                saveHistory()
            }
        }
        startJobs()
    }

    fun close() {
        saveHistory()
        scope.cancel()
    }

    @Synchronized
    fun update(next: Config) {
        val clean = store.clean(next)
        store.saveConfig(clean)
        mutableBoard.update { it.copy(config = clean) }
        startJobs()
        refreshEntities()
    }

    fun picturesChanged() = mutableBoard.update { it.copy(photos = store.photos(), logo = store.logo()) }

    private fun saveHistory() {
        val points = board.value.metrics.mapValues { (_, list) -> list.map { SavedPoint(it.at ?: 0, it.value) } }
        runCatching { store.write(HISTORY, AppJson.encodeToString(points)) }.onFailure { Log.w("Engine", "History was not saved", it) }
    }

    /** Starts, restarts and stops jobs so that they match the settings. */
    @Synchronized
    private fun startJobs() {
        val c = config
        ha.configure(c.homeassistant)
        val wanted = mutableMapOf<String, Pair<Any?, suspend () -> Unit>>()
        fun every(name: String, seconds: Int, settings: Any?, usesHa: Boolean = false, work: suspend () -> Unit) {
            wanted[name] = listOf(settings, seconds, if (usesHa) c.homeassistant else null) to { repeatWork(name, seconds, usesHa, work) }
        }

        val haWeather = c.weather.source == Origin.HOME_ASSISTANT
        if (haWeather || c.location.lat != null) every("weather", 900, listOf(c.weather, c.location, c.units, c.zone), haWeather) {
            val w = if (haWeather) ha.weather(c.weather.entity, c.zone) else openMeteo.load(c)
            mutableBoard.update { it.copy(weather = w) }
        } else mutableBoard.update { it.copy(weather = null) }

        for (cal in c.calendars) every("calendar:${cal.id}", cal.refresh * 60, listOf(cal.copy(name = "", color = ""), c.zone), cal.source == Origin.HOME_ASSISTANT) {
            val events = loadCalendar(cal, c)
            mutableBoard.update { it.copy(calendars = it.calendars + (cal.id to events)) }
        }
        for (feed in c.feeds) every("news:${feed.id}", 900, feed.url) {
            val headlines = News.load(feed.url)
            mutableBoard.update { it.copy(news = it.news + (feed.id to headlines)) }
        }
        for (album in c.albums) every("album:${album.id}", 1800, c.immich) {
            val photos = Immich.photos(c.immich, album.id)
            mutableBoard.update { it.copy(albums = it.albums + (album.id to photos)) }
        }
        for (d in c.devices) every("device:${d.id}", 30, d.copy(name = "")) {
            val status = Devices.check(d)
            mutableBoard.update { it.copy(devices = it.devices + (d.id to status)) }
        }
        for (m in c.metrics) {
            val source = m.copy(name = "", prefix = "", unit = "", decimals = 0, min = 0.0, max = 0.0, target = null)
            every("metric:${m.id}", if (m.source == MetricSource.MANUAL) 3600 else m.refresh, source, m.source == MetricSource.HOME_ASSISTANT) {
                if (m.source == MetricSource.HOME_ASSISTANT && board.value.metrics[m.id].isNullOrEmpty()) {
                    val past = runCatching { ha.history(m.entity) }.getOrDefault(emptyList())
                    if (past.isNotEmpty()) mutableBoard.update { it.copy(metrics = it.metrics + (m.id to past.takeLast(HISTORY_POINTS))) }
                }
                onReading(m, Metrics.load(m, ha))
            }
        }
        for (cam in c.cameras) if (cam.type == CameraType.REOLINK && cam.alert.enabled && cam.alert.poll) every("watch:${cam.id}", 3, cam) { watch(cam) }

        for ((name, old) in running.toMap()) {
            if (wanted[name]?.first == old.settings) {
                wanted.remove(name)
                continue
            }
            old.job.cancel()
            running.remove(name)
            problem(name, null)
        }
        forgetRemoved(c)
        for ((name, spec) in wanted) running[name] = Running(spec.first, scope.launch { spec.second() })
    }

    private fun forgetRemoved(c: Config) = mutableBoard.update { b ->
        b.copy(
            calendars = b.calendars.filterKeys { id -> c.calendars.any { it.id == id } },
            news = b.news.filterKeys { id -> c.feeds.any { it.id == id } },
            albums = b.albums.filterKeys { id -> c.albums.any { it.id == id } },
            devices = b.devices.filterKeys { id -> c.devices.any { it.id == id } },
            metrics = b.metrics.filterKeys { id -> c.metrics.any { it.id == id } },
        )
    }

    private suspend fun repeatWork(name: String, seconds: Int, usesHa: Boolean, work: suspend () -> Unit) {
        var failures = 0
        while (true) {
            if (usesHa) ha.awaitConnected()
            try {
                work()
                failures = 0
                problem(name, null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures++
                problem(name, explain(e))
            }
            // After a failure try again soon, then ever more slowly up to the normal pace.
            delay(1000L * if (failures == 0) seconds else min(seconds, 15 shl min(failures - 1, 8)))
        }
    }

    private fun problem(name: String, text: String?) = mutableBoard.update {
        if (it.problems[name] == text) it else it.copy(problems = if (text == null) it.problems - name else it.problems + (name to text))
    }

    suspend fun loadCalendar(cal: CalendarConfig, c: Config): List<Event> {
        val today = LocalDate.now(c.zone)
        val from = today.withDayOfMonth(1).minusDays(7)
        val to = today.plusDays(400) // Far enough to show the next yearly event.
        val events = when {
            cal.source == Origin.HOME_ASSISTANT -> ha.calendar(cal.entity, from, today.plusDays(62), c.zone)
            cal.url.startsWith("file:") -> Ics.parse(store.calendarText(cal.url), from, to, c.zone)
            cal.url.isEmpty() -> throw Trouble("Paste the calendar's ICS address")
            else -> Ics.parse(Http.fetch(cal.url).text, from, to, c.zone)
        }
        return events.filterNot { cal.weekdaysOnly && it.firstDay.dayOfWeek >= DayOfWeek.SATURDAY }.sortedBy { it.start }.take(3000)
    }

    private fun onReading(m: MetricConfig, r: Reading) {
        val now = System.currentTimeMillis()
        mutableBoard.update { b ->
            val points = if (r.replaces) {
                r.points.mapIndexed { i, p -> if (p.at != null) p else p.copy(at = now - (r.points.size - 1 - i) * 60_000L) }
            } else {
                (b.metrics[m.id].orEmpty() + Point(now, r.points.last().value)).takeLast(HISTORY_POINTS)
            }
            b.copy(metrics = b.metrics + (m.id to points))
        }
    }

    private fun refreshEntities() = mutableBoard.update { b ->
        b.copy(entities = b.config.entities.mapNotNull { e -> ha.states[e.entity]?.let { e.entity to it } }.toMap())
    }

    private fun onEntity(change: StateChange) {
        val now = change.now
        if (config.entities.any { it.entity == change.entity }) {
            mutableBoard.update { it.copy(entities = if (now == null) it.entities - change.entity else it.entities + (change.entity to now)) }
        }
        val value = now?.state?.toDoubleOrNull()
        if (value != null && now.state != change.before?.state) {
            config.metrics.filter { it.source == MetricSource.HOME_ASSISTANT && it.entity == change.entity }
                .forEach { onReading(it, Reading(listOf(Point(null, value)), replaces = false)) }
        }
        // `before` is null when a sensor is first seen, which is not a new event.
        if (now?.state == "on" && change.before != null && change.before.state != "on") {
            val seen = Cameras.sightingIn("${now.entity_id.replace('_', ' ')} ${now.name}") ?: Sighting.MOTION
            config.cameras.filter { it.alert.enabled && change.entity in it.alert.entities }.forEach { raise(it, seen) }
        }
    }

    private val lastSeen = mutableMapOf<String, Set<Sighting>>()

    private suspend fun watch(cam: CameraConfig) {
        val now = cameras.sightings(cam)
        val before = lastSeen.put(cam.id, now) ?: now
        (now - before).firstOrNull { it in cam.alert.types }?.let { raise(cam, it) }
    }

    /** Opens a camera on the board. Repeats within a few seconds count as one. */
    @Synchronized
    fun raise(cam: CameraConfig, sighting: Sighting, seconds: Int = cam.alert.seconds, always: Boolean = false): Boolean {
        val now = System.nanoTime() / 1_000_000
        val last = lastAlert[cam.id]
        if (!always && last != null && now - last < 3000) return false
        lastAlert[cam.id] = now
        alert.value = Alert(cam, sighting, seconds, ++counter)
        return true
    }

    @Synchronized
    fun say(text: String, seconds: Int) {
        notice.value = Notice(text, seconds, ++counter)
    }

    fun findCamera(name: String): CameraConfig? {
        fun simple(s: String) = s.lowercase().replace(Regex("[\\s_-]+"), " ").trim()
        return config.cameras.find { it.id == name || simple(it.name) == simple(name) }
    }

    fun tap(entity: String) {
        if (config.entities.none { it.entity == entity && it.control }) return
        scope.launch { runCatching { ha.tap(entity) }.onFailure { say(explain(it), 4) } }
    }

    private companion object {
        const val HISTORY = "history.json"
        const val HISTORY_POINTS = 720
    }
}
