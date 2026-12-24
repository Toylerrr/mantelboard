package org.mantelboard

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentLinkedQueue

/** Stands in for a house: a Reolink camera, Home Assistant, a weather service and some feeds. */
class FakeHome(private val today: LocalDate = LocalDate.now(), private val zone: ZoneId = ZoneId.systemDefault()) : AutoCloseable {
    val server = MockWebServer()
    val base: String get() = server.url("/").toString().trimEnd('/')
    val host: String get() = "${server.hostName}:${server.port}"

    @Volatile var person = false
    @Volatile private var ha: WebSocket? = null
    val haCalls = ConcurrentLinkedQueue<String>()

    val states = mutableMapOf(
        "sensor.living_room" to """{"entity_id":"sensor.living_room","state":"21.4","attributes":{"friendly_name":"Living room","unit_of_measurement":"°C"}}""",
        "binary_sensor.garage" to """{"entity_id":"binary_sensor.garage","state":"off","attributes":{"friendly_name":"Garage door","device_class":"garage_door"}}""",
        "binary_sensor.drive_person" to """{"entity_id":"binary_sensor.drive_person","state":"off","attributes":{"friendly_name":"Drive person"}}""",
        "light.porch" to """{"entity_id":"light.porch","state":"on","attributes":{"friendly_name":"Porch light"}}""",
        "lock.front" to """{"entity_id":"lock.front","state":"locked","attributes":{"friendly_name":"Front door lock"}}""",
        "sensor.power" to """{"entity_id":"sensor.power","state":"1240","attributes":{"friendly_name":"Power","unit_of_measurement":"W"}}""",
        "weather.home" to """{"entity_id":"weather.home","state":"snowy","attributes":{"temperature":-3.2,"humidity":80,"wind_speed":12,"wind_speed_unit":"km/h"}}""",
    )

    fun setState(id: String, state: String) {
        val old = states.getValue(id)
        val next = old.replace(Regex("\"state\":\"[^\"]*\""), "\"state\":\"$state\"")
        states[id] = next
        ha?.send("""{"type":"event","id":1,"event":{"event_type":"state_changed","data":{"entity_id":"$id","old_state":$old,"new_state":$next}}}""")
    }

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = answer(request)
        }
        server.start()
    }

    override fun close() = server.close()

    private fun text(body: String, code: Int = 200) = MockResponse.Builder().code(code).body(body).build()
    private fun picture(seed: Int) = MockResponse.Builder().addHeader("Content-Type", "image/jpeg").body(Buffer().write(scene(seed))).build()

    private fun answer(r: RecordedRequest): MockResponse {
        val path = r.url.encodedPath
        val auth = r.headers["Authorization"]
        return when {
            path.startsWith("/api/") && r.headers["x-api-key"] != null -> immich(r)
            path == "/family.ics" -> text(calendar())
            path == "/news.xml" -> text("<rss><channel>" + listOf("Ferry service returns to the harbour after a two-year refit", "Volunteers finish the rail trail bridge ahead of spring", "Library extends weekend hours", "Late snow forecast for the lakeshore").joinToString("") { "<item><title>$it</title></item>" } + "</channel></rss>")
            path == "/v1/forecast" -> text(forecast())
            path == "/v1/search" -> text("""{"results":[{"name":"Hamilton","admin1":"Ontario","country":"Canada","latitude":43.25,"longitude":-79.87,"timezone":"America/Toronto"}]}""")
            path == "/orders" -> if (auth == "Bearer secret") text("""{"data":{"today":148}}""") else text("no", 401)
            path == "/digest.jpg" -> when {
                auth == null -> MockResponse.Builder().code(401).addHeader("WWW-Authenticate", """Digest realm="cam", nonce="abc", qop="auth"""").build()
                auth.startsWith("Digest") && """username="viewer"""" in auth -> picture(3)
                else -> text("", 401)
            }
            path == "/cgi-bin/api.cgi" -> reolink(r)
            path == "/api/websocket" -> MockResponse.Builder().webSocketUpgrade(Socket()).build()
            !path.startsWith("/api/") -> text("not found", 404)
            auth != "Bearer long-lived" -> text("401", 401)
            path.startsWith("/api/calendars/") -> text("""[{"summary":"Bin day","start":{"date":"${today.plusDays(1)}"},"end":{"date":"${today.plusDays(2)}"}},{"summary":"Vet","start":{"dateTime":"${today}T15:00:00Z"},"end":{"dateTime":"${today}T15:30:00Z"}}]""")
            path.startsWith("/api/camera_proxy/") -> picture(2)
            path.startsWith("/api/history/") -> text("""[[{"state":"900","last_changed":"${today}T01:00:00+00:00"},{"state":"unavailable","last_changed":"${today}T02:00:00+00:00"},{"state":"1100","last_changed":"${today}T03:00:00+00:00"}]]""")
            else -> text("not found", 404)
        }
    }

    /** Immich before version 3 listed the photos in the album. Later versions need a search. */
    var newImmich = true

    private fun immich(r: RecordedRequest): MockResponse {
        val path = r.url.encodedPath.removePrefix("/api/")
        fun asset(id: String, type: String = "IMAGE") = """{"id":"$id","type":"$type"}"""
        return when {
            r.headers["x-api-key"] == "small-key" -> text("{}", 403)
            r.headers["x-api-key"] != "im-key" -> text("{}", 401)
            path == "albums" -> if (r.url.queryParameter("shared") == null) text("""[{"id":"al-1","albumName":"Summer","assetCount":3}]""")
                else if (newImmich) text("{}", 400) else text("""[{"id":"al-2","albumName":"From Mia","assetCount":1},{"id":"al-1","albumName":"Summer","assetCount":3}]""")
            path == "albums/al-1" -> text(if (newImmich) """{"id":"al-1","albumName":"Summer"}""" else """{"id":"al-1","assets":[${asset("p1")},${asset("v1", "VIDEO")},${asset("p2")}]}""")
            path == "search/metadata" -> {
                val body = r.body?.utf8().orEmpty()
                if ("al-1" !in body) text("{}", 400)
                else if ("\"cursor\":\"next\"" in body) text("""{"assets":{"items":[${asset("p2")}],"nextCursor":null,"nextPage":null}}""")
                else text("""{"assets":{"items":[${asset("p1")},${asset("v1", "VIDEO")}],"nextCursor":"next","nextPage":"2"}}""")
            }
            path.startsWith("assets/p") && r.url.queryParameter("size") == "preview" -> picture(2)
            else -> text("{}", 404)
        }
    }

    var nvr = true
    /** An NVR that cannot get pictures from its cameras. */
    var noPictures = false
    /** An NVR that has no room for another sign-in. */
    var full = false
    @Volatile var signIns = 0

    private fun reolink(r: RecordedRequest): MockResponse {
        val cmd = r.url.queryParameter("cmd")
        val body = r.body?.utf8().orEmpty()
        if (cmd == "Login") signIns++
        if (cmd == "Login" && full) return text("""[{"cmd":"Login","code":1,"error":{"detail":"max session","rspCode":-5}}]""")
        if (cmd == "Login") return text(if ("\"password\":\"cam-pass\"" in body) """[{"cmd":"Login","code":0,"value":{"Token":{"leaseTime":3600,"name":"tkn"}}}]""" else """[{"cmd":"Login","code":1,"error":{"detail":"login failed","rspCode":-7}}]""")
        if (r.url.queryParameter("token") != "tkn") return text("""[{"code":1,"error":{"detail":"please login first","rspCode":-6}}]""")
        return when (cmd) {
            "GetDevInfo" -> text("""[{"cmd":"GetDevInfo","code":0,"value":{"DevInfo":{"name":"Home NVR","model":"RLN8-410","channelNum":${if (nvr) 8 else 1}}}}]""")
            "GetChannelstatus" -> if (!nvr) text("""[{"cmd":"GetChannelstatus","code":1,"error":{"detail":"not support","rspCode":-9}}]""")
                else text("""[{"cmd":"GetChannelstatus","code":0,"value":{"count":8,"status":[{"channel":0,"name":"Driveway","online":1},{"channel":1,"name":"","online":0},{"channel":2,"name":"Shed","online":0},{"channel":3,"name":"Back door","online":1}]}}]""")
            "Snap" -> if (noPictures) text("""[{"cmd":"Snap","code":1,"error":{"detail":"get config failed","rspCode":-12}}]""") else picture(1 + (r.url.queryParameter("channel")?.toInt() ?: 0))
            "GetAiState" -> text("""[{"cmd":"GetAiState","code":0,"value":{"channel":0,"people":{"alarm_state":${if (person) 1 else 0},"support":1},"vehicle":{"alarm_state":0,"support":1}}}]""")
            "GetMdState" -> text("""[{"cmd":"GetMdState","code":0,"value":{"state":0}}]""")
            else -> text("""[{"code":1}]""")
        }
    }

    private inner class Socket : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send("""{"type":"auth_required","ha_version":"2026.12.0"}""")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            haCalls += text
            val id = Regex("\"id\":(\\d+)").find(text)?.groupValues?.get(1)
            fun result(value: String) = webSocket.send("""{"id":$id,"type":"result","success":true,"result":$value}""")
            when {
                "\"type\":\"auth\"" in text -> webSocket.send(if ("long-lived" in text) """{"type":"auth_ok"}""" else """{"type":"auth_invalid"}""").also { ha = webSocket }
                "get_states" in text -> result(states.values.joinToString(",", "[", "]"))
                "get_forecasts" in text -> result("""{"response":{"weather.home":{"forecast":[{"datetime":"${today}T17:00:00+00:00","condition":"snowy","temperature":-1,"templow":-6,"precipitation_probability":70}]}}}""")
                else -> result("null")
            }
        }
    }

    private fun calendar(): String {
        val out = StringBuilder("BEGIN:VCALENDAR\r\nVERSION:2.0\r\n")
        fun add(day: Long, time: String?, title: String, days: Long = 1, rule: String? = null) {
            val d = today.plusDays(day).toString().replace("-", "")
            out.append("BEGIN:VEVENT\r\nUID:${title.hashCode()}\r\nSUMMARY:$title\r\n")
            if (time == null) out.append("DTSTART;VALUE=DATE:$d\r\nDTEND;VALUE=DATE:${today.plusDays(day + days).toString().replace("-", "")}\r\n")
            else out.append("DTSTART;TZID=${zone.id}:${d}T${time}00\r\nDURATION:PT1H\r\n")
            rule?.let { out.append("RRULE:$it\r\n") }
            out.append("END:VEVENT\r\n")
        }
        add(0, "1600", "Pick up turkey"); add(0, "1830", "Dinner at Mia’s"); add(1, null, "Christmas Day"); add(1, "1400", "Call with grandparents")
        add(3, null, "Cottage", 4); add(-28, "1730", "Swimming", rule = "FREQ=WEEKLY"); add(-26, "0900", "Piano lesson", rule = "FREQ=WEEKLY"); add(5, "1015", "Dentist"); add(9, "1900", "Book club")
        add(12, "0830", "School starts"); add(16, "1200", "Lunch with Sam"); add(20, null, "Ana’s birthday")
        return out.append("END:VCALENDAR\r\n").toString()
    }

    private fun forecast(): String {
        val days = (0L..6L).map { "\"${today.plusDays(it)}\"" }
        return """{"current":{"temperature_2m":-1.6,"apparent_temperature":-6.2,"relative_humidity_2m":77,"weather_code":2,"is_day":1,"wind_speed_10m":17.7},
            "daily":{"time":$days,"weather_code":[2,71,3,73,0,61,3],"temperature_2m_max":[1.2,-0.9,5.2,3.6,3.9,-0.2,2],"temperature_2m_min":[-6,-2.3,-1.9,0.1,-0.2,-2.7,-4],"precipitation_probability_max":[20,60,4,24,13,5,0]}}"""
    }

    companion object {
        /** A plain drawn picture, 16:9, with marks at its edges that show whether anything is cut off. */
        fun scene(seed: Int, w: Int = 640, h: Int = 360): ByteArray {
            val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(b)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            val sky = listOf(0xFF9FB8C8.toInt(), 0xFFC9B8A6.toInt(), 0xFF8FA6B5.toInt())[seed % 3]
            p.shader = LinearGradient(0f, 0f, 0f, h * 0.6f, sky, 0xFFE8E6E0.toInt(), Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, w * 1f, h * 1f, p)
            p.shader = null
            p.color = 0xFF5D6F58.toInt(); c.drawRect(0f, h * 0.55f, w * 1f, h * 1f, p)
            p.color = 0xFF8C8A85.toInt(); c.drawPath(android.graphics.Path().apply { moveTo(w * .45f, h * .55f); lineTo(w * .55f, h * .55f); lineTo(w * .85f, h * 1f); lineTo(w * .15f, h * 1f); close() }, p)
            p.color = 0xFF7B4F3A.toInt(); c.drawRect(w * .62f, h * .3f, w * .9f, h * .6f, p)
            p.color = 0xFF3F2A20.toInt(); c.drawRect(w * .72f, h * .42f, w * .79f, h * .6f, p)
            p.color = 0xFFFF8F70.toInt(); p.style = Paint.Style.STROKE; p.strokeWidth = 6f; c.drawRect(3f, 3f, w - 3f, h - 3f, p)
            return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
        }
    }
}
