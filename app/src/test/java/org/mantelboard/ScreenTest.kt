package org.mantelboard

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mantelboard.data.DeviceStatus
import org.mantelboard.data.HaState
import org.mantelboard.data.Ics
import org.mantelboard.data.OpenMeteo
import org.mantelboard.data.Point
import org.mantelboard.engine.Alert
import org.mantelboard.engine.Board
import org.mantelboard.engine.Engine
import org.mantelboard.engine.Notice
import org.mantelboard.engine.Store
import org.mantelboard.model.ImmichConfig
import org.mantelboard.model.AlbumConfig
import org.mantelboard.model.AppJson
import org.mantelboard.model.Area
import org.mantelboard.model.CalendarConfig
import org.mantelboard.model.CameraConfig
import org.mantelboard.model.CameraType
import org.mantelboard.model.Config
import org.mantelboard.model.Countdown
import org.mantelboard.model.DeviceConfig
import org.mantelboard.model.EntityConfig
import org.mantelboard.model.FeedConfig
import org.mantelboard.model.Message
import org.mantelboard.model.MetricConfig
import org.mantelboard.model.Orientation
import org.mantelboard.model.Place
import org.mantelboard.model.Screen
import org.mantelboard.model.Sighting
import org.mantelboard.model.ThemeName
import org.mantelboard.model.Tile
import org.mantelboard.model.TileStyle
import org.mantelboard.model.TileType
import org.mantelboard.ui.BoardScreen
import org.mantelboard.ui.SetupInfo
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.sin

/** Draws real boards with sample data. The pictures land in app/build/screens. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@org.robolectric.annotation.Config(application = android.app.Application::class, qualifiers = "w960dp-h540dp-land-xhdpi")
class ScreenTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val folder = TemporaryFolder()

    private val zone = ZoneId.of("America/Toronto")
    private val today = LocalDate.parse("2026-12-24")
    private val now = ZonedDateTime.of(2026, 12, 24, 14, 5, 0, 0, zone)
    private val home = FakeHome(today, zone)
    private val context = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val store by lazy { Store(folder.root, context.assets.open("web/presets.json").bufferedReader().readText()) }
    private val engine by lazy { Engine(store, OpenMeteo(home.base, home.base)) }

    @After fun close() {
        engine.close()
        home.close()
    }

    private val config = Config(
        timezone = zone.id, location = Place("Hamilton", 43.25, -79.87),
        calendars = listOf(CalendarConfig("a", "Family", color = "#5b8def"), CalendarConfig("b", "Kids", color = "#2fa37c")),
        feeds = listOf(FeedConfig("f", "Harbour News")),
        devices = listOf(DeviceConfig("r", "Router"), DeviceConfig("n", "NAS"), DeviceConfig("p", "Printer"), DeviceConfig("s", "Server")),
        entities = listOf(EntityConfig("1", "sensor.living_room"), EntityConfig("2", "light.porch", control = true), EntityConfig("3", "binary_sensor.garage"), EntityConfig("4", "lock.front")),
        cameras = listOf("Front door", "Driveway", "Backyard", "Garage").mapIndexed { i, n -> CameraConfig("c$i", n, CameraType.REOLINK, home.host, username = "admin", password = "cam-pass") },
        metrics = listOf(
            MetricConfig("m1", "Power use", unit = "W", target = 1500.0), MetricConfig("m2", "Orders today", target = 160.0),
            MetricConfig("m3", "On-time deliveries", unit = "%", target = 95.0),
        ),
        countdowns = listOf(Countdown("x", "Cottage", "2026-12-27"), Countdown("y", "School starts", "2027-01-05")),
        messages = listOf(Message("w", "Welcome. Please check in at the front desk.")), welcome = "Lakeside Clinic",
    )

    private fun events(filter: (String) -> Boolean): List<org.mantelboard.data.Event> {
        val text = okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder().url("${home.base}/family.ics").build()).execute().use { it.body.string() }
        return Ics.parse(text, today.minusDays(30), today.plusDays(60), zone).filter { filter(it.title) }
    }

    private fun board(screen: Screen): Board {
        val kids = setOf("Swimming", "Piano lesson", "School starts", "Ana’s birthday")
        val start = now.toInstant().toEpochMilli()
        fun wave(base: Double, swing: Double) = (0..95).map { Point(start - (95 - it) * 900_000L, base + swing * sin(it / 9.0) + (it * 37 % 11) * swing / 30) }
        engine.update(config.copy(screen = screen, calendars = emptyList(), feeds = emptyList(), devices = emptyList(), location = Place(), metrics = emptyList()))
        val weather = kotlinx.coroutines.runBlocking { OpenMeteo(home.base).load(config) }
        return Board(
            config = config.copy(screen = engine.config.screen), weather = weather,
            calendars = mapOf("a" to events { it !in kids }, "b" to events { it in kids }),
            news = mapOf("f" to listOf("Ferry service returns to the harbour after a two-year refit", "Volunteers finish the rail trail bridge ahead of spring", "Library extends weekend hours", "Late snow forecast for the lakeshore")),
            devices = mapOf("r" to DeviceStatus(true, 1), "n" to DeviceStatus(true, 2), "p" to DeviceStatus(false), "s" to DeviceStatus(true, 14)),
            metrics = mapOf("m1" to wave(1100.0, 420.0), "m2" to listOf(Point(start, 148.0)), "m3" to listOf(Point(start, 91.0))),
            entities = home.states.mapValues { AppJson.decodeFromString(HaState.serializer(), it.value) },
            photos = store.photos(),
        )
    }

    private fun draw(name: String, screen: Screen, alert: Alert? = null, notice: Notice? = null, screenOn: Boolean? = null, setup: SetupInfo? = null) = draw(name, board(screen), alert, notice, screenOn, setup)

    private fun draw(name: String, b: Board, alert: Alert? = null, notice: Notice? = null, screenOn: Boolean? = null, setup: SetupInfo? = null): Bitmap {
        compose.setContent { BoardScreen(b, engine, alert, notice, screenOn, setup, {}, {}, {}, fixedTime = now) }
        // Camera pictures come over a real connection, so give them a moment.
        repeat(8) { Thread.sleep(150); compose.mainClock.advanceTimeBy(300); org.robolectric.shadows.ShadowLooper.idleMainLooper() }
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File("build/screens").apply { mkdirs() }.resolve("$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return bitmap
    }

    private fun preset(name: String, orientation: Orientation = Orientation.LANDSCAPE, theme: ThemeName = ThemeName.DARK, style: TileStyle = TileStyle.FLOAT) =
        Screen(orientation, theme = theme, style = style, tiles = store.preset(name, orientation))

    private fun shows(vararg texts: String) = texts.forEach { assertTrue(it, compose.onAllNodesWithText(it, substring = true).fetchSemanticsNodes().isNotEmpty()) }

    @Test fun everything() { draw("everything", preset("everything")); shows("Dinner at Mia’s", "Thursday 24 December", "Down", "21.4°C", "Closed") }
    @Test fun calendarLight() { draw("calendar-light", preset("calendar", theme = ThemeName.LIGHT)); shows("December – January") }
    @Test fun business() { draw("business", preset("business")); shows("148", "91%", "Lakeside Clinic") }
    @Test fun camerasSand() { draw("cameras-sand", preset("cameras", theme = ThemeName.SAND, style = TileStyle.LINES)); shows("Front door", "Garage") }
    @Test fun portraitOnItsSide() { draw("portrait", preset("everything", Orientation.PORTRAIT)); shows("Dinner at Mia’s") }

    @Test fun photoClock() {
        store.addPhoto(FakeHome.scene(1, 1920, 1080))
        draw("photo", preset("photo"))
        shows("2:05")
    }

    @Test fun immichAlbum() {
        val photos = Tile(type = TileType.PHOTOS, x = 0, y = 0, w = 24, h = 24)
        val b = board(Screen(tiles = listOf(photos))).let { it.copy(config = it.config.copy(immich = ImmichConfig(home.base, "im-key"), albums = listOf(AlbumConfig("al-1", "Summer"))), albums = mapOf("al-1" to listOf("p1", "p2"))) }
        val shot = draw("immich", b)
        assertTrue("a photo fills the screen", (0 until shot.width step 40).map { shot.getPixel(it, shot.height / 2) }.toSet().size > 2)
    }

    @Test fun flipClockAndLists() = draw("flip", Screen(theme = ThemeName.LIGHT, tiles = listOf(
        Tile(type = TileType.CLOCK, x = 0, y = 0, w = 12, h = 10, opts = AppJson.parseToJsonElement("""{"flip":true}""") as kotlinx.serialization.json.JsonObject),
        Tile(type = TileType.QUOTE, x = 12, y = 0, w = 12, h = 10), Tile(type = TileType.COUNTDOWN, x = 0, y = 10, w = 8, h = 8),
        Tile(type = TileType.CLOCK, x = 8, y = 10, w = 4, h = 3), Tile(type = TileType.WEATHER, x = 12, y = 10, w = 12, h = 14),
    ))).let { }

    @Test fun setupCard() { draw("setup", preset("everything"), setup = SetupInfo("http://192.168.1.50:8088", "402913")); shows("402 913", "192.168.1.50:8088") }
    @Test fun alertCoversTheSetupCard() {
        draw("alert-first", preset("everything"), alert = Alert(config.cameras[0], Sighting.PERSON, 60, 1), setup = SetupInfo("http://192.168.1.50:8088", "402913"))
        shows("Person")
        assertTrue(compose.onAllNodesWithText("402 913").fetchSemanticsNodes().isEmpty())
    }
    @Test fun nightClock() { draw("night", preset("everything"), screenOn = false) }

    @Test fun alertInAPartOfTheScreen() {
        // The camera's picture shows until the video starts, and keeps its whole width.
        val shot = draw("alert", preset("everything").copy(alertArea = Area(4, 3, 16, 18)), Alert(config.cameras[0], Sighting.PERSON, 20, 1), Notice("Dinner is ready", 20, 2))
        shows("Person", "Dinner is ready")
        // The scene has an orange line on its left and right edges. Both must be visible inside the alert.
        val y = shot.height / 2
        val orange = (0 until shot.width).filter { x -> shot.getPixel(x, y).let { (it shr 16 and 255) > 220 && (it shr 8 and 255) in 110..175 && (it and 255) in 80..150 } }
        assertTrue("$orange", orange.first() < shot.width * 0.3 && orange.last() > shot.width * 0.7)
    }
}
