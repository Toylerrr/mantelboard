package org.mantelboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mantelboard.data.Cameras
import org.mantelboard.data.HaState
import org.mantelboard.data.Metrics
import org.mantelboard.data.News
import org.mantelboard.data.Point
import org.mantelboard.data.Trouble
import org.mantelboard.model.AppJson
import org.mantelboard.model.CameraConfig
import org.mantelboard.model.CameraType
import org.mantelboard.model.Config
import org.mantelboard.model.Countdown
import org.mantelboard.model.HaConfig
import org.mantelboard.model.MASK
import org.mantelboard.model.Night
import org.mantelboard.model.Sighting
import org.mantelboard.model.Tile
import org.mantelboard.model.TileType
import org.mantelboard.model.cleaned
import org.mantelboard.model.masked
import org.mantelboard.model.unmasked
import org.mantelboard.server.WebServer
import org.mantelboard.ui.daysUntil
import org.mantelboard.ui.isNight
import org.mantelboard.ui.stateWords
import org.mantelboard.ui.ticks
import java.time.LocalDate
import java.time.LocalTime

class ParsingTest {
    private fun json(s: String) = AppJson.parseToJsonElement(s)

    @Test fun `headlines are read from rss and atom`() {
        assertEquals(listOf("Tom & Jerry’s “day”", "Plain"), News.parse("<rss><channel><title>Site</title><item><title><![CDATA[Tom &amp; Jerry’s “day”]]></title></item><item><title>Plain</title></item></channel></rss>"))
        assertEquals(listOf("5 < 6 it's"), News.parse("<feed xmlns='x'><entry><title type=\"html\">&lt;b&gt;5 &amp;lt; 6&lt;/b&gt; it&#39;s</title></entry></feed>"))
        assertThrows(Trouble::class.java) { News.parse("<html></html>") }
    }

    @Test fun `a path finds a value in json`() {
        val root = json("""{"data":{"items":[{"total":"1,204"},{"total":7}]}}""")
        assertEquals("7", Metrics.dig(root, "data.items[1].total").toString())
        assertNull(Metrics.dig(root, "data.items[9].total"))
    }

    @Test fun `influx answers are read in both formats`() {
        assertEquals(listOf(Point(1000, 2.5), Point(3000, 4.0)), Metrics.influxJson(json("""{"results":[{"series":[{"columns":["time","mean"],"values":[[1000,2.5],[2000,null],[3000,4]]}]}]}""")))
        val csv = "#datatype,string,long\r\n,result,table,_time,_value\r\n,,0,2026-12-24T10:00:00Z,3.5\r\n,,0,2026-12-24T09:00:00Z,1\r\n\r\n"
        assertEquals(listOf(1.0, 3.5), Metrics.fluxCsv(csv).map { it.value })
    }

    @Test fun `webhook payloads name what was seen`() {
        assertEquals(Sighting.VEHICLE, Cameras.sightingFrom("vehicle", null))
        assertEquals(Sighting.PERSON, Cameras.sightingFrom(null, json("""{"alarm":{"type":"PEOPLE","device":"Cam","message":"Person detected"}}""")))
        assertEquals(Sighting.ANIMAL, Cameras.sightingFrom(null, json("""{"alarm":{"type":"DOG_CAT"}}""")))
        assertEquals(Sighting.MOTION, Cameras.sightingFrom(null, json("""{"alarm":{"type":"MD"}}""")))
        assertEquals(Sighting.MOTION, Cameras.sightingFrom(null, null))
    }

    @Test fun `stream addresses carry an escaped password`() {
        val cam = CameraConfig("a", type = CameraType.REOLINK, host = "192.168.1.4:80", channel = 2, username = "admin", password = "p@ss/w rd")
        assertEquals("rtsp://admin:p%40ss%2Fw%20rd@192.168.1.4:554/h264Preview_02_sub", Cameras.rtspUrls(cam).first())
        assertThrows(Trouble::class.java) { Cameras.rtspUrls(cam.copy(rtsp = "file:///etc/hosts")) }
    }

    @Test fun `secrets never leave and always come back`() {
        val stored = Config(homeassistant = HaConfig("http://ha", "tok"), cameras = listOf(CameraConfig("a", password = "pw"), CameraConfig("b")))
        val sent = stored.masked()
        assertFalse(AppJson.encodeToString(Config.serializer(), sent).let { "\"tok\"" in it || "\"pw\"" in it })
        assertEquals(MASK, sent.cameras[0].password)
        assertEquals("", sent.cameras[1].password)
        assertEquals(stored, sent.unmasked(stored))
        assertEquals("new", sent.copy(homeassistant = HaConfig("http://ha", "new")).unmasked(stored).homeassistant.token)
    }

    @Test fun `settings out of range are repaired`() {
        val c = AppJson.decodeFromString(Config.serializer(), """{"units":"kelvin","future":1,"weekStart":12,"location":{"name":"X","lat":200,"lon":1},"screen":{"margin":50,"tiles":[{"type":"clock","x":30,"y":-4,"w":99,"h":0}]}}""").cleaned { emptyList() }
        val t = c.screen.tiles!!.single()
        assertEquals(listOf(0, 0, 24, 1), listOf(t.x, t.y, t.w, t.h))
        assertEquals(7, c.weekStart)
        assertNull(c.location.lat)
        assertEquals(32, c.hookToken.length)
        assertNotEquals(c.hookToken, Config().cleaned { listOf(Tile(type = TileType.CLOCK, x = 0, y = 0, w = 1, h = 1)) }.hookToken)
    }

    @Test fun `only home addresses are answered`() {
        listOf("192.168.1.5:8088", "localhost:8088", "tv.local", "[fe80::1]:8088", "shield").forEach { assertTrue(it, WebServer.isHomeName(it)) }
        listOf("evil.example.com:8088", "192.168.1.5.nip.io", "", "local.evil.com").forEach { assertFalse(it, WebServer.isHomeName(it)) }
    }

    @Test fun `night can pass midnight`() {
        val n = Night(true, "22:30", "06:30")
        assertTrue(isNight(n, LocalTime.of(23, 0)) && isNight(n, LocalTime.of(3, 0)))
        assertFalse(isNight(n, LocalTime.of(6, 30)) || isNight(n, LocalTime.NOON))
    }

    @Test fun `countdowns repeat yearly and end when past`() {
        val today = LocalDate.parse("2026-12-24")
        assertEquals(0L, daysUntil(Countdown("a", date = "2026-12-24"), today))
        assertNull(daysUntil(Countdown("a", date = "2026-12-01"), today))
        assertEquals(12L, daysUntil(Countdown("a", date = "1990-01-05", yearly = true), today))
        assertEquals(0L, daysUntil(Countdown("a", date = "1990-12-24", yearly = true), today))
    }

    @Test fun `axis steps are round and cover the data`() {
        assertEquals(listOf(0.0, 50.0, 100.0, 150.0), ticks(12.0, 141.0))
        listOf(5.0 to 5.0, 0.0 to 0.0, -3.0 to 8.0, 0.001 to 0.004).forEach { (a, b) -> ticks(a, b).let { assertTrue("$a..$b $it", it.first() <= a && it.last() >= b && it.size in 2..6) } }
    }

    @Test fun `home assistant states read like words`() {
        fun words(id: String, state: String, more: String = "") = stateWords(AppJson.decodeFromString(HaState.serializer(), """{"entity_id":"$id","state":"$state","attributes":{$more}}"""))
        assertEquals("Open", words("binary_sensor.door", "on", "\"device_class\":\"garage_door\""))
        assertEquals("21.4°C", words("sensor.t", "21.4", "\"unit_of_measurement\":\"°C\""))
        assertEquals("1,250 W", words("sensor.p", "1250", "\"unit_of_measurement\":\"W\""))
        assertEquals("Not home", words("person.sam", "not_home"))
    }
}
