package org.mantelboard

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mantelboard.data.Link
import org.mantelboard.data.OpenMeteo
import org.mantelboard.data.Sky
import org.mantelboard.engine.Engine
import org.mantelboard.engine.Store
import org.mantelboard.model.AlertConfig
import org.mantelboard.model.AppJson
import org.mantelboard.model.CalendarConfig
import org.mantelboard.data.Discovery
import org.mantelboard.data.Immich
import org.mantelboard.model.masked
import org.mantelboard.model.AlbumConfig
import org.mantelboard.model.FIRST_LAYOUT
import org.mantelboard.model.Layout
import org.mantelboard.model.ImmichConfig
import org.mantelboard.model.CameraConfig
import org.mantelboard.model.CameraType
import org.mantelboard.model.EntityConfig
import org.mantelboard.model.FeedConfig
import org.mantelboard.model.HaConfig
import org.mantelboard.model.MASK
import org.mantelboard.model.MetricConfig
import org.mantelboard.model.MetricSource
import org.mantelboard.model.Origin
import org.mantelboard.model.Place
import org.mantelboard.model.Sighting
import org.mantelboard.model.WeatherSource
import org.mantelboard.server.Access
import org.mantelboard.server.WebServer
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The whole app apart from its screen, against a pretend house, over real connections. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class BoardTest {
    @get:Rule val folder = TemporaryFolder()
    private val home = FakeHome()
    private val context = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val store by lazy { Store(folder.root, context.assets.open("web/presets.json").bufferedReader().readText()) }
    private val engine by lazy { Engine(store, OpenMeteo(home.base, home.base)) }
    private val access by lazy { Access(store) }
    private val http = OkHttpClient()
    private var cookie = ""
    private val web by lazy { WebServer(engine, access, 0, { n -> runCatching { context.assets.open("web/$n") }.getOrNull() }, OpenMeteo(home.base, home.base)) { null }.apply { start(5000, true) } }

    @After fun close() {
        web.stop()
        engine.close()
        home.close()
    }

    private fun waitFor(what: String, seconds: Int = 10, check: () -> Boolean) {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (!check()) {
            if (System.nanoTime() > end) throw AssertionError("Timed out waiting for $what. Problems: ${engine.board.value.problems}")
            Thread.sleep(20)
        }
    }

    private fun call(method: String, path: String, body: String? = null, headers: Map<String, String> = emptyMap()): Pair<Int, String> {
        val request = Request.Builder().url("http://127.0.0.1:${web.listeningPort}$path").method(method, body?.toByteArray()?.toRequestBody("application/json".toMediaType()))
            .header("Cookie", cookie).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
        return http.newCall(request).execute().use { r ->
            r.header("Set-Cookie")?.let { cookie = it.substringBefore(';') }
            r.code to r.body.string()
        }
    }

    private fun signIn() = assertEquals(200, call("POST", "/api/session", """{"code":"${access.code.value}"}""").first)

    private val reolink get() = CameraConfig("cam1", "Front door", CameraType.REOLINK, host = home.host, username = "admin", password = "cam-pass")
    private val haConfig get() = HaConfig(home.base, "long-lived")

    @Test fun `every direct source reaches the board`() {
        engine.update(engine.config.copy(
            location = Place("Hamilton", 43.25, -79.87), calendars = listOf(CalendarConfig("c", "Family", url = "${home.base}/family.ics")),
            feeds = listOf(FeedConfig("f", "Local", "${home.base}/news.xml")),
            metrics = listOf(MetricConfig("m", "Orders", MetricSource.REST, url = "${home.base}/orders", token = "secret", path = "data.today")),
        ))
        waitFor("all sources") { engine.board.value.run { weather != null && calendars["c"] != null && news["f"] != null && metrics["m"] != null } }
        val b = engine.board.value
        assertEquals(Sky.PARTLY to 7, b.weather!!.now.sky to b.weather.days.size)
        assertTrue(b.calendars.getValue("c").count { it.title == "Swimming" } > 8)
        assertEquals(148.0, b.metrics.getValue("m").last().value, 0.0)
        assertEquals(emptyMap<String, String>(), b.problems)
    }

    @Test fun `the last good answer stays when a source fails`() {
        engine.update(engine.config.copy(feeds = listOf(FeedConfig("f", "Local", "${home.base}/news.xml"))))
        waitFor("news") { engine.board.value.news["f"] != null }
        engine.update(engine.config.copy(feeds = listOf(FeedConfig("f", "Local", "${home.base}/missing.xml"))))
        waitFor("a problem") { "news:f" in engine.board.value.problems }
        assertEquals(4, engine.board.value.news.getValue("f").size)
        engine.update(engine.config.copy(feeds = emptyList()))
        assertTrue(engine.board.value.problems.isEmpty() && engine.board.value.news.isEmpty())
    }

    @Test fun `home assistant feeds the board live`() {
        engine.update(engine.config.copy(
            homeassistant = haConfig, weather = WeatherSource(Origin.HOME_ASSISTANT, "weather.home"),
            entities = listOf(EntityConfig("1", "sensor.living_room"), EntityConfig("2", "light.porch", control = true), EntityConfig("3", "lock.front", control = true)),
            calendars = listOf(CalendarConfig("c", "House", Origin.HOME_ASSISTANT, entity = "calendar.house")),
            metrics = listOf(MetricConfig("m", "Power", MetricSource.HOME_ASSISTANT, entity = "sensor.power")),
        ))
        waitFor("home assistant") { engine.board.value.run { entities.size == 3 && weather?.days?.isNotEmpty() == true && calendars["c"]?.size == 2 && (metrics["m"]?.size ?: 0) >= 3 } }
        assertEquals(listOf(900.0, 1100.0, 1240.0), engine.board.value.metrics.getValue("m").map { it.value })
        home.setState("sensor.living_room", "22.0")
        home.setState("sensor.power", "1300")
        waitFor("a live change") { engine.board.value.entities["sensor.living_room"]?.state == "22.0" && engine.board.value.metrics.getValue("m").last().value == 1300.0 }

        engine.tap("light.porch")
        waitFor("the tap") { home.haCalls.any { "\"service\":\"toggle\"" in it && "light.porch" in it } }
        engine.tap("lock.front")
        waitFor("the refusal") { engine.notice.value != null }
        assertFalse(home.haCalls.any { "lock.front" in it })
    }

    @Test fun `a home assistant sensor opens a camera once`() {
        val cam = reolink.copy(alert = AlertConfig(enabled = true, entities = listOf("binary_sensor.drive_person")))
        engine.update(engine.config.copy(homeassistant = haConfig, cameras = listOf(cam)))
        waitFor("connection") { engine.ha.status.value.link == Link.CONNECTED }
        assertNull(engine.alert.value)
        home.setState("binary_sensor.drive_person", "on")
        waitFor("the alert") { engine.alert.value != null }
        assertEquals("cam1" to Sighting.PERSON, engine.alert.value!!.camera.id to engine.alert.value!!.sighting)
    }

    @Test fun `a wrong home assistant token is explained`() {
        engine.update(engine.config.copy(homeassistant = haConfig.copy(token = "nope")))
        waitFor("the refusal") { engine.ha.status.value.link == Link.ERROR }
        assertEquals("Home Assistant did not accept the access token", engine.ha.status.value.message)
    }

    @Test fun `cameras give pictures and polled detections`() {
        val bytes = runBlocking { engine.cameras.picture(reolink) }
        assertEquals(0xFF.toByte(), bytes[0])
        assertNotNull(runBlocking { engine.cameras.picture(CameraConfig("d", type = CameraType.SNAPSHOT, url = "${home.base}/digest.jpg", username = "viewer", password = "x")) })
        val wrong = runCatching { runBlocking { engine.cameras.picture(reolink.copy(password = "bad")) } }
        assertEquals("The camera answered: login failed", wrong.exceptionOrNull()?.message)

        engine.update(engine.config.copy(cameras = listOf(reolink.copy(alert = AlertConfig(enabled = true, poll = true)))))
        Thread.sleep(500)
        assertNull(engine.alert.value)
        home.person = true
        waitFor("a polled person") { engine.alert.value?.sighting == Sighting.PERSON }
    }

    @Test fun `settings need the code from the board`() {
        assertEquals(401, call("GET", "/api/config").first)
        assertEquals(401, call("GET", "/api/backup").first)
        repeat(5) { assertEquals(401, call("POST", "/api/session", """{"code":"x"}""").first) }
        assertEquals(429, call("POST", "/api/session", """{"code":"${access.code.value}"}""").first)
    }

    @Test fun `saving keeps secrets on the board`() {
        engine.update(engine.config.copy(cameras = listOf(reolink)))
        val used = access.code.value
        signIn()
        assertTrue("a code works once", used != access.code.value)
        val (_, sent) = call("GET", "/api/config")
        assertTrue(MASK in sent && "cam-pass" !in sent)
        assertEquals(200, call("PUT", "/api/config", sent.replace("Front door", "Porch")).first)
        assertEquals("Porch" to "cam-pass", engine.config.cameras.single().let { it.name to it.password })
        assertTrue("cam-pass" in call("GET", "/api/backup").second)
        assertEquals("the saved file is read back", engine.config, store.loadConfig())
        val test = AppJson.parseToJsonElement(call("POST", "/api/test", """{"kind":"cameras","id":"cam1","config":$sent}""").second) as JsonObject
        assertTrue(test["image"].toString().startsWith("\"data:image/jpeg;base64,/9j"))
        access.forgetAll()
        assertEquals(401, call("GET", "/api/config").first)
    }

    @Test fun `other sites cannot use a signed in browser`() {
        signIn()
        assertEquals(403, call("POST", "/api/sign-out-all", "{}", mapOf("Origin" to "http://evil.example")).first)
        assertEquals(421, call("GET", "/api/config", headers = mapOf("Host" to "evil.example")).first)
        assertEquals(404, call("GET", "/../AndroidManifest.xml").first)
    }

    @Test fun `a camera that does not answer says why`() {
        fun problem(host: String) = runCatching { runBlocking { engine.cameras.picture(reolink.copy(host = host)) } }.exceptionOrNull()!!.message!!
        assertTrue(problem("127.0.0.1:1"), "Reolink" in problem("127.0.0.1:1"))
        // The web server for the settings answers, but it is no camera.
        assertTrue(problem("127.0.0.1:${web.listeningPort}"), "not like a Reolink camera" in problem("127.0.0.1:${web.listeningPort}"))
        val silent = runBlocking { engine.cameras.videoProblem(CameraConfig("v", type = CameraType.RTSP, rtsp = "rtsp://127.0.0.1:1/x")) }
        assertTrue(silent, "port 1" in silent!!)
    }

    @Test fun `immich albums give photos, in old and new versions`() {
        val immich = ImmichConfig(home.base + "/", "im-key")
        home.newImmich = false
        assertEquals(listOf("From Mia", "Summer"), runBlocking { Immich.albums(immich.copy(url = home.base)) }.map { it.name })
        assertEquals(listOf("p1", "p2"), runBlocking { Immich.photos(immich.copy(url = home.base), "al-1") })
        home.newImmich = true
        engine.update(engine.config.copy(immich = immich, albums = listOf(AlbumConfig("al-1", "Summer"))))
        waitFor("the album") { engine.board.value.albums["al-1"] == listOf("p1", "p2") }

        signIn()
        val sent = call("GET", "/api/config").second
        assertFalse("the key is hidden", "im-key" in sent)
        assertEquals(200 to """[{"id":"al-1","name":"Summer","count":3}]""", call("POST", "/api/immich/albums", sent))
        fun problem(key: String) = runCatching { runBlocking { Immich.albums(ImmichConfig(home.base, key)) } }.exceptionOrNull()?.message.orEmpty()
        assertTrue("did not accept" in problem("wrong"))
        assertTrue("album.read" in problem("small-key"))
    }

    @Test fun `an nvr lists its cameras`() {
        fun names() = runBlocking { engine.cameras.list(reolink) }.cameras.map { Triple(it.channel, it.name, it.online) }
        assertEquals(listOf(Triple(1, "Driveway", true), Triple(3, "Shed", false), Triple(4, "Back door", true)), names())
        home.nvr = false
        assertEquals("a single camera", listOf(Triple(1, "Home NVR", true)), names())

        // Once one camera is saved, the others can use its password without the page ever seeing it.
        signIn()
        engine.update(engine.config.copy(cameras = listOf(reolink)))
        assertEquals(200, call("POST", "/api/reolink/cameras", """{"host":"${home.host}","username":"admin","password":""}""").first)
        val sent = AppJson.encodeToString(engine.config.copy(cameras = listOf(reolink, reolink.copy(id = "cam2", channel = 4))).masked())
        call("PUT", "/api/config", sent)
        assertEquals(listOf("cam-pass", "cam-pass"), engine.config.cameras.map { it.password })
        call("PUT", "/api/config", AppJson.encodeToString(engine.config.copy(cameras = listOf(reolink.copy(id = "x", host = "10.0.0.9"))).masked()))
        assertEquals("another address never gets the password", "", engine.config.cameras.single().password)
    }

    @Test fun `reolink devices are found by their answer`() {
        assertEquals(listOf("192.168.1.1", "192.168.1.2"), Discovery.hosts(byteArrayOf(192.toByte(), 168.toByte(), 1, 77), 24).take(2))
        assertEquals(253, Discovery.hosts(byteArrayOf(10, 0, 5, 77), 8).size)
        assertEquals(1021, Discovery.hosts(byteArrayOf(10, 0, 5, 77), 22).size)
        java.net.ServerSocket(0).use { device ->
            Thread {
                runCatching {
                    while (true) device.accept().use { it.getInputStream().read(ByteArray(20)); it.getOutputStream().write(byteArrayOf(0xF0.toByte(), 0xDE.toByte(), 0xBC.toByte(), 0x0A, 1, 0, 0, 0)) }
                }
            }.start()
            assertEquals(listOf("127.0.0.1"), runBlocking { Discovery.scan(listOf("127.0.0.1"), device.localPort) })
        }
        assertEquals("a web server is not a camera", emptyList<String>(), runBlocking { Discovery.scan(listOf("127.0.0.1"), web.listeningPort) })
    }

    @Test fun `the remote goes through the layouts`() {
        engine.turnLayout(1)
        assertEquals("with one layout nothing changes", FIRST_LAYOUT, engine.layout.value)
        engine.update(engine.config.copy(screen = engine.config.screen.copy(more = listOf(Layout("cams", "Cameras"), Layout("pics", "Photos")))))
        val seen = List(3) { engine.turnLayout(1); engine.layout.value }
        assertEquals(listOf("cams", "pics", FIRST_LAYOUT), seen)
        engine.turnLayout(-1)
        assertEquals("pics", engine.layout.value)
        engine.update(engine.config.copy(screen = engine.config.screen.copy(more = emptyList())))
        engine.turnLayout(1)
        assertEquals("a removed layout does no harm", FIRST_LAYOUT, engine.layout.value)
    }

    @Test fun `webhooks open cameras and show messages`() {
        engine.update(engine.config.copy(cameras = listOf(reolink)))
        val hook = "/hook/${engine.config.hookToken}"
        assertEquals(404, call("GET", "/hook/wrong/camera/cam1").first)
        assertNull(engine.alert.value)
        assertEquals(200 to """{"shown":true}""", call("POST", "$hook/camera/cam1", """{"alarm":{"type":"VEHICLE"}}"""))
        assertEquals(Sighting.VEHICLE, engine.alert.value?.sighting)
        assertEquals("a repeat is merged", """{"shown":false}""", call("POST", "$hook/camera/front-door", "{}").second)
        assertEquals(200, call("POST", "$hook/message", """{"text":"Dinner is ready","seconds":5}""").first)
        assertEquals("Dinner is ready" to 5, engine.notice.value?.let { it.text to it.seconds })
        call("GET", "$hook/screen?state=off")
        assertEquals(false, engine.screenOn.value)
        call("GET", "$hook/dismiss")
        assertNull(engine.alert.value)
    }

    @Test fun `an uploaded calendar file is read`() {
        signIn()
        val (_, answer) = call("POST", "/api/calendars?name=..%2FMy%20plans.ics", "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:1\r\nSUMMARY:From a file\r\nDTSTART:20991231T100000Z\r\nEND:VEVENT\r\nEND:VCALENDAR")
        assertEquals("""{"url":"file:My plans.ics"}""", answer)
        assertTrue("From a file" in store.calendarText("file:My plans.ics"))
    }
}
