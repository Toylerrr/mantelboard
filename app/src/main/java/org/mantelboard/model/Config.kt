package org.mantelboard.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.security.SecureRandom
import java.time.ZoneId

/** Tiles sit on a grid of this many columns and rows. */
const val GRID = 24

/** Shown in the settings page in place of a stored password or token. */
const val MASK = "••••••••"

val AppJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    encodeDefaults = true
}

@Serializable
data class Config(
    val version: Int = 1,
    val hookToken: String = "",
    val clock24: Boolean = false,
    /** 1 is Monday and 7 is Sunday. */
    val weekStart: Int = 1,
    /** Empty means the time zone of the device. */
    val timezone: String = "",
    val units: Units = Units.METRIC,
    val location: Place = Place(),
    val weather: WeatherSource = WeatherSource(),
    val homeassistant: HaConfig = HaConfig(),
    val entities: List<EntityConfig> = emptyList(),
    val calendars: List<CalendarConfig> = emptyList(),
    val feeds: List<FeedConfig> = emptyList(),
    val devices: List<DeviceConfig> = emptyList(),
    val cameras: List<CameraConfig> = emptyList(),
    val metrics: List<MetricConfig> = emptyList(),
    val countdowns: List<Countdown> = emptyList(),
    val messages: List<Message> = emptyList(),
    val quotes: List<Quote> = emptyList(),
    val welcome: String = "",
    val immich: ImmichConfig = ImmichConfig(),
    /** The Immich albums to show. */
    val albums: List<AlbumConfig> = emptyList(),
    val screen: Screen = Screen(),
) {
    val zone: ZoneId
        get() = runCatching { ZoneId.of(timezone) }.getOrNull() ?: ZoneId.systemDefault()
}

@Serializable
enum class Units { @SerialName("metric") METRIC, @SerialName("imperial") IMPERIAL }

@Serializable
data class Place(val name: String = "", val lat: Double? = null, val lon: Double? = null)

@Serializable
enum class Origin { @SerialName("direct") DIRECT, @SerialName("homeassistant") HOME_ASSISTANT }

@Serializable
data class WeatherSource(val source: Origin = Origin.DIRECT, val entity: String = "")

@Serializable
data class HaConfig(val url: String = "", val token: String = "", val insecure: Boolean = false)

@Serializable
data class ImmichConfig(val url: String = "", val key: String = "", val insecure: Boolean = false)

@Serializable
data class AlbumConfig(val id: String, val name: String = "")

@Serializable
data class EntityConfig(val id: String, val entity: String = "", val name: String = "", val control: Boolean = false)

@Serializable
data class CalendarConfig(
    val id: String,
    val name: String = "",
    val source: Origin = Origin.DIRECT,
    /** An ICS address, or `file:name.ics` for an uploaded file. */
    val url: String = "",
    val entity: String = "",
    val color: String = "#5b8def",
    val weekdaysOnly: Boolean = false,
    val refresh: Int = 15,
)

@Serializable
data class FeedConfig(val id: String, val name: String = "", val url: String = "")

@Serializable
enum class Check { @SerialName("host") HOST, @SerialName("port") PORT, @SerialName("web") WEB }

@Serializable
data class DeviceConfig(
    val id: String, val name: String = "", val check: Check = Check.HOST,
    val host: String = "", val port: Int? = null, val url: String = "", val insecure: Boolean = false,
)

@Serializable
enum class CameraType {
    @SerialName("reolink") REOLINK, @SerialName("rtsp") RTSP, @SerialName("snapshot") SNAPSHOT, @SerialName("homeassistant") HOME_ASSISTANT,
}

@Serializable
enum class Via {
    /** Web access and RTSP first, then Reolink's own protocol. */
    @SerialName("auto") AUTO, @SerialName("web") WEB, @SerialName("reolink") REOLINK,
}

@Serializable
enum class Sighting(val label: String) {
    @SerialName("person") PERSON("Person"), @SerialName("vehicle") VEHICLE("Vehicle"), @SerialName("animal") ANIMAL("Animal"),
    @SerialName("package") PACKAGE("Package"), @SerialName("doorbell") DOORBELL("Doorbell"), @SerialName("motion") MOTION("Motion"),
}

@Serializable
data class CameraConfig(
    val id: String,
    val name: String = "",
    val type: CameraType = CameraType.REOLINK,
    val host: String = "",
    val https: Boolean = false,
    val channel: Int = 1,
    val username: String = "",
    val password: String = "",
    /** Address of a still picture, for the "snapshot" type. */
    val url: String = "",
    val rtsp: String = "",
    val entity: String = "",
    val insecure: Boolean = false,
    /** How to reach a Reolink camera. */
    val via: Via = Via.AUTO,
    val refresh: Int = 10,
    val alert: AlertConfig = AlertConfig(),
)

@Serializable
data class AlertConfig(
    val enabled: Boolean = false,
    /** Ask a Reolink camera what it sees, for models that cannot push. */
    val poll: Boolean = false,
    val types: List<Sighting> = Sighting.entries - Sighting.MOTION,
    /** Home Assistant sensors that open this camera when they turn on. */
    val entities: List<String> = emptyList(),
    val seconds: Int = 20,
    val sound: Boolean = true,
)

@Serializable
enum class MetricSource {
    @SerialName("manual") MANUAL, @SerialName("rest") REST, @SerialName("graphql") GRAPHQL,
    @SerialName("influx") INFLUX, @SerialName("homeassistant") HOME_ASSISTANT,
}

@Serializable
data class MetricConfig(
    val id: String, val name: String = "", val source: MetricSource = MetricSource.MANUAL,
    val value: Double? = null, val url: String = "", val token: String = "", val query: String = "", val path: String = "",
    val db: String = "", val entity: String = "", val insecure: Boolean = false, val refresh: Int = 60,
    val prefix: String = "", val unit: String = "", val decimals: Int = 0,
    val min: Double = 0.0, val max: Double = 100.0, val target: Double? = null,
)

@Serializable
data class Countdown(val id: String, val name: String = "", val date: String = "", val yearly: Boolean = false)

@Serializable
data class Message(val id: String, val text: String = "")

@Serializable
data class Quote(val text: String = "", val by: String = "")

@Serializable
enum class Orientation { @SerialName("landscape") LANDSCAPE, @SerialName("portrait") PORTRAIT }

@Serializable
enum class ThemeName { @SerialName("dark") DARK, @SerialName("light") LIGHT, @SerialName("sand") SAND }

@Serializable
enum class TileStyle { @SerialName("float") FLOAT, @SerialName("lines") LINES }

@Serializable
enum class NightMode { @SerialName("clock") CLOCK, @SerialName("off") OFF }

@Serializable
data class Night(val enabled: Boolean = false, val from: String = "22:30", val to: String = "06:30", val mode: NightMode = NightMode.CLOCK)

@Serializable
data class Area(val x: Int = 0, val y: Int = 0, val w: Int = GRID, val h: Int = GRID)

@Serializable
data class Screen(
    val orientation: Orientation = Orientation.LANDSCAPE,
    /** For a TV hung on its side: which way the picture turns. */
    val turnLeft: Boolean = false,
    val theme: ThemeName = ThemeName.DARK,
    val style: TileStyle = TileStyle.FLOAT,
    val accent: String = "",
    /** Percent of the screen left empty, for TVs that cut off the edges. */
    val margin: Double = 1.0,
    val sound: Boolean = true,
    val alertArea: Area = Area(),
    val night: Night = Night(),
    /** The first layout. Its fields are here, not in a list, because older versions had only one. */
    val name: String = "",
    val tiles: List<Tile>? = null,
    /** More layouts, reached with the left and right buttons of the remote. */
    val more: List<Layout> = emptyList(),
) {
    val layouts: List<Layout> get() = listOf(Layout(FIRST_LAYOUT, name, tiles.orEmpty())) + more
}

const val FIRST_LAYOUT = "first"

@Serializable
data class Layout(val id: String = newId(), val name: String = "", val tiles: List<Tile> = emptyList())

@Serializable
enum class TileType {
    @SerialName("clock") CLOCK, @SerialName("weather") WEATHER, @SerialName("month") MONTH, @SerialName("agenda") AGENDA,
    @SerialName("news") NEWS, @SerialName("quote") QUOTE, @SerialName("countdown") COUNTDOWN, @SerialName("devices") DEVICES,
    @SerialName("entities") ENTITIES, @SerialName("camera") CAMERA, @SerialName("photos") PHOTOS, @SerialName("message") MESSAGE,
    @SerialName("logo") LOGO, @SerialName("metric") METRIC, @SerialName("graph") GRAPH, @SerialName("gauge") GAUGE,
}

private val NoOpts = JsonObject(emptyMap())

@Serializable
data class Page(val type: TileType, val opts: JsonObject = NoOpts)

@Serializable
data class Tile(
    val id: String = newId(), val type: TileType, val x: Int, val y: Int, val w: Int, val h: Int,
    val opts: JsonObject = NoOpts,
    /** More content that takes turns in the same space. */
    val also: List<Page> = emptyList(),
    val every: Int = 20,
) {
    val pages: List<Page> get() = listOf(Page(type, opts)) + also
}

fun JsonObject.text(key: String, default: String = "") = (this[key] as? JsonPrimitive)?.contentOrNull ?: default
fun JsonObject.flag(key: String, default: Boolean = false) = (this[key] as? JsonPrimitive)?.booleanOrNull ?: default
fun JsonObject.number(key: String, default: Double) = (this[key] as? JsonPrimitive)?.doubleOrNull ?: default
fun JsonObject.int(key: String, default: Int) = number(key, default.toDouble()).toInt()
fun JsonObject.texts(key: String) = (this[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

private val random = SecureRandom()
fun randomHex(bytes: Int) = ByteArray(bytes).also(random::nextBytes).joinToString("") { "%02x".format(it) }
fun newId() = randomHex(5)

private fun Area.fitted(): Area {
    val w = w.coerceIn(1, GRID)
    val h = h.coerceIn(1, GRID)
    return Area(x.coerceIn(0, GRID - w), y.coerceIn(0, GRID - h), w, h)
}

private fun List<Tile>.fitted() = distinctBy { it.id }.map {
    val a = Area(it.x, it.y, it.w, it.h).fitted()
    it.copy(x = a.x, y = a.y, w = a.w, h = a.h, every = it.every.coerceIn(3, 3600))
}

/** Repairs anything out of range, so that a hand-edited file cannot break the board. */
fun Config.cleaned(defaultTiles: (Orientation) -> List<Tile>): Config = copy(
    version = 1,
    hookToken = hookToken.takeIf { it.length >= 20 && it.all(Char::isLetterOrDigit) } ?: randomHex(16),
    weekStart = weekStart.coerceIn(1, 7),
    location = location.takeIf { (it.lat ?: 999.0) in -90.0..90.0 && (it.lon ?: 999.0) in -180.0..180.0 } ?: Place(location.name),
    homeassistant = homeassistant.copy(url = homeassistant.url.trim().trimEnd('/')),
    immich = immich.copy(
        url = immich.url.trim().trimEnd('/').removeSuffix("/api").trimEnd('/').let { if (it.isEmpty() || "://" in it) it else "http://$it" },
        key = immich.key.trim(),
    ),
    albums = albums.filter { it.id.isNotBlank() }.distinctBy { it.id },
    entities = entities.distinctBy { it.id }.map { it.copy(entity = it.entity.trim()) },
    calendars = calendars.distinctBy { it.id }.map { it.copy(url = it.url.trim(), refresh = it.refresh.coerceIn(1, 1440)) },
    feeds = feeds.distinctBy { it.id }.map { it.copy(url = it.url.trim()) },
    devices = devices.distinctBy { it.id }.map { it.copy(host = it.host.trim(), url = it.url.trim()) },
    cameras = cameras.distinctBy { it.id }.map {
        it.copy(
            name = it.name.ifBlank { "Camera" }, host = it.host.trim().trimEnd('/').substringAfter("://"), url = it.url.trim(), rtsp = it.rtsp.trim(),
            channel = it.channel.coerceIn(1, 64), refresh = it.refresh.coerceIn(1, 3600),
            alert = it.alert.copy(seconds = it.alert.seconds.coerceIn(3, 600)),
        )
    },
    metrics = metrics.distinctBy { it.id }.map { it.copy(url = it.url.trim(), refresh = it.refresh.coerceIn(5, 86_400), decimals = it.decimals.coerceIn(0, 6)) },
    countdowns = countdowns.distinctBy { it.id },
    messages = messages.distinctBy { it.id },
    screen = screen.copy(
        margin = screen.margin.coerceIn(0.0, 6.0),
        alertArea = screen.alertArea.fitted(),
        tiles = (screen.tiles ?: defaultTiles(screen.orientation)).fitted(),
        more = screen.more.filter { it.id.isNotBlank() && it.id != FIRST_LAYOUT }.distinctBy { it.id }.map { it.copy(tiles = it.tiles.fitted()) },
    ),
)

/** A copy that is safe to send to the settings page. */
fun Config.masked(): Config {
    fun hide(s: String) = if (s.isEmpty()) "" else MASK
    return copy(
        homeassistant = homeassistant.copy(token = hide(homeassistant.token)),
        immich = immich.copy(key = hide(immich.key)),
        cameras = cameras.map { it.copy(password = hide(it.password)) },
        metrics = metrics.map { it.copy(token = hide(it.token)) },
    )
}

/** Cameras of one NVR share its sign-in. */
fun CameraConfig.sameLogin(other: CameraConfig) = host.isNotEmpty() && host == other.host && username == other.username && password.isNotEmpty()

/** Puts the stored secrets back wherever the settings page sent the mask. */
fun Config.unmasked(stored: Config): Config {
    fun pick(sent: String, old: String?) = if (sent == MASK) old.orEmpty() else sent
    return copy(
        homeassistant = homeassistant.copy(token = pick(homeassistant.token, stored.homeassistant.token)),
        immich = immich.copy(key = pick(immich.key, stored.immich.key)),
        cameras = cameras.map { c -> c.copy(password = pick(c.password, (stored.cameras.find { it.id == c.id } ?: stored.cameras.find { it.sameLogin(c) })?.password)) },
        metrics = metrics.map { m -> m.copy(token = pick(m.token, stored.metrics.find { it.id == m.id }?.token)) },
    )
}
