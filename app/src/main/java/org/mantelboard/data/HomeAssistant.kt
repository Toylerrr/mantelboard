package org.mantelboard.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.mantelboard.model.AppJson
import org.mantelboard.model.HaConfig
import org.mantelboard.model.text
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

@Serializable
data class HaState(val entity_id: String, val state: String, val attributes: JsonObject = JsonObject(emptyMap())) {
    val name: String get() = attributes.text("friendly_name").ifEmpty { entity_id }
    val unit: String get() = attributes.text("unit_of_measurement")
}

enum class Link { OFF, CONNECTING, CONNECTED, ERROR }

data class LinkStatus(val link: Link, val message: String = "")

class StateChange(val entity: String, val before: HaState?, val now: HaState?)

/**
 * A live connection to Home Assistant over the local network: its WebSocket API
 * for states and actions, and its REST API for calendars, history and pictures.
 * https://developers.home-assistant.io/docs/api/websocket
 */
class HomeAssistant(private val scope: CoroutineScope) {
    val status = MutableStateFlow(LinkStatus(Link.OFF))
    val changes = MutableSharedFlow<StateChange>(extraBufferCapacity = 512)
    val states = ConcurrentHashMap<String, HaState>()

    @Volatile private var config = HaConfig()
    @Volatile private var socket: WebSocket? = null
    private var job: Job? = null
    private val ids = AtomicInteger(1)
    private val waiting = ConcurrentHashMap<Int, CompletableDeferred<JsonElement?>>()

    fun configure(next: HaConfig) {
        if (next == config && job != null) return
        config = next
        job?.cancel()
        socket?.cancel()
        states.clear()
        status.value = LinkStatus(Link.OFF)
        job = scope.launch { if (next.url.isNotEmpty() && next.token.isNotEmpty()) keepConnected(next) }
    }

    private suspend fun keepConnected(c: HaConfig) {
        // OkHttp opens a WebSocket from an http address, and needs it to be valid.
        val url = "${c.url}/api/websocket".toHttpUrlOrNull()
        if (url == null) {
            status.value = LinkStatus(Link.ERROR, "That address is not valid. It should look like http://homeassistant.local:8123")
            return
        }
        var failures = 0
        while (scope.isActive) {
            status.value = LinkStatus(Link.CONNECTING)
            val ended = CompletableDeferred<String>()
            val signedIn = CompletableDeferred<Boolean>()
            val http = Http.client(c.insecure).newBuilder().pingInterval(30, TimeUnit.SECONDS).callTimeout(0, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS).build()
            val ws = http.newWebSocket(Request.Builder().url(url).build(), Listener(c.token, signedIn, ended))
            socket = ws
            try {
                if (withTimeoutOrNull(15_000) { signedIn.await() } == true) {
                    // Subscribe first, so that no change is lost between the two calls.
                    ask { put("type", "subscribe_events"); put("event_type", "state_changed") }
                    val all = AppJson.decodeFromJsonElement<List<HaState>>(ask { put("type", "get_states") } ?: JsonArray(emptyList()))
                    states.clear()
                    all.associateByTo(states) { it.entity_id }
                    failures = 0
                    status.value = LinkStatus(Link.CONNECTED)
                    ended.await()
                } else if (signedIn.isCompleted) {
                    status.value = LinkStatus(Link.ERROR, "Home Assistant did not accept the access token")
                    return
                }
            } catch (e: Trouble) {
                ended.complete(e.message!!)
            } finally {
                ws.cancel()
                waiting.values.forEach { it.completeExceptionally(Trouble(OFFLINE)) }
                waiting.clear()
            }
            val reason = if (ended.isCompleted) ended.await() else "Home Assistant did not answer"
            status.value = LinkStatus(Link.ERROR, reason)
            delay(min(60_000L, 2000L shl min(failures++, 5)))
        }
    }

    private inner class Listener(val token: String, val signedIn: CompletableDeferred<Boolean>, val ended: CompletableDeferred<String>) : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            val msg = runCatching { AppJson.parseToJsonElement(text) as JsonObject }.getOrNull() ?: return
            when (msg.text("type")) {
                "auth_required" -> webSocket.send(buildJsonObject { put("type", "auth"); put("access_token", token) }.toString())
                "auth_ok" -> signedIn.complete(true)
                "auth_invalid" -> signedIn.complete(false)
                "event" -> onEvent(msg["event"] as? JsonObject ?: return)
                "result" -> {
                    val call = waiting.remove((msg["id"] as? JsonPrimitive)?.doubleOrNull?.toInt()) ?: return
                    if ((msg["success"] as? JsonPrimitive)?.booleanOrNull == true) call.complete(msg["result"])
                    else call.completeExceptionally(Trouble((msg["error"] as? JsonObject)?.text("message") ?: "Home Assistant refused the request"))
                }
            }
        }

        private fun onEvent(event: JsonObject) {
            if (event.text("event_type") != "state_changed") return
            val data = event["data"] as? JsonObject ?: return
            val id = data.text("entity_id")
            val now = (data["new_state"] as? JsonObject)?.let { runCatching { AppJson.decodeFromJsonElement<HaState>(it) }.getOrNull() }
            val before = if (now != null) states.put(id, now) else states.remove(id)
            changes.tryEmit(StateChange(id, before, now))
        }

        private fun end(reason: String) {
            ended.complete(reason)
            signedIn.completeExceptionally(Trouble(reason))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            end("The connection was closed. Trying again")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            end(if (response != null) "That address answered, but not as Home Assistant (HTTP ${response.code})" else explain(t))
        }
    }

    private suspend fun ask(message: JsonObjectBuilder.() -> Unit): JsonElement? {
        val id = ids.getAndIncrement()
        val answer = CompletableDeferred<JsonElement?>()
        waiting[id] = answer
        try {
            val sent = socket?.send(buildJsonObject { put("id", id); message() }.toString()) == true
            if (!sent) throw Trouble(OFFLINE)
            // The answer itself may be null, so wrap it to tell it from a timeout.
            return (withTimeoutOrNull(15_000) { Result.success(answer.await()) } ?: throw Trouble("Home Assistant did not answer in time")).getOrThrow()
        } finally {
            waiting.remove(id)
        }
    }

    suspend fun awaitConnected() {
        status.first { it.link == Link.CONNECTED }
    }

    fun require(entity: String): HaState {
        if (status.value.link != Link.CONNECTED) throw Trouble(OFFLINE)
        return states[entity] ?: throw Trouble(if (entity.isEmpty()) "Choose an entity" else "Home Assistant has no $entity")
    }

    private suspend fun rest(path: String): Reply {
        val c = config
        if (c.url.isEmpty() || c.token.isEmpty()) throw Trouble("Connect Home Assistant first")
        return Http.fetch(c.url + path, headers = mapOf("Authorization" to "Bearer ${c.token}"), insecure = c.insecure)
    }

    @Serializable
    private class When(val date: String? = null, val dateTime: String? = null)

    @Serializable
    private class HaEvent(val summary: String? = null, val start: When, val end: When? = null)

    suspend fun calendar(entity: String, from: LocalDate, to: LocalDate, zone: ZoneId): List<Event> {
        val start = from.atStartOfDay(zone).toInstant()
        val end = to.plusDays(1).atStartOfDay(zone).toInstant()
        return AppJson.decodeFromJsonElement<List<HaEvent>>(rest("/api/calendars/$entity?start=$start&end=$end").json).mapNotNull { e ->
            val title = e.summary?.ifBlank { null } ?: "Busy"
            if (e.start.date != null) {
                val first = LocalDate.parse(e.start.date)
                val last = e.end?.date?.let(LocalDate::parse)?.minusDays(1) ?: first
                Ics.allDay(title, first, maxOf(first, last), zone)
            } else {
                val begins = e.start.dateTime?.let(::instant) ?: return@mapNotNull null
                Ics.timed(title, begins, maxOf(begins, e.end?.dateTime?.let(::instant) ?: begins), zone)
            }
        }
    }

    private fun instant(iso: String): Instant = OffsetDateTime.parse(iso).toInstant()

    suspend fun weather(entity: String, zone: ZoneId): Weather {
        val s = require(entity)
        val a = s.attributes
        // Some providers have no daily forecast. The current weather is still useful.
        val forecast = try {
            val answer = ask {
                put("type", "call_service"); put("domain", "weather"); put("service", "get_forecasts")
                putJsonObject("service_data") { put("type", "daily") }
                putJsonObject("target") { put("entity_id", entity) }
                put("return_response", true)
            }
            ((((answer as? JsonObject)?.get("response") as? JsonObject)?.get(entity) as? JsonObject)?.get("forecast") as? JsonArray).orEmpty()
        } catch (_: Trouble) {
            emptyList()
        }
        val (sky, text) = describe(s.state)
        return Weather(
            WeatherNow(
                a.decimal("temperature"), a.decimal("apparent_temperature"), a.decimal("humidity"), a.decimal("wind_speed"), a.text("wind_speed_unit"),
                s.state == "clear-night" || states["sun.sun"]?.state == "below_horizon", sky, text,
            ),
            forecast.filterIsInstance<JsonObject>().map { f ->
                WeatherDay(
                    instant(f.text("datetime")).atZone(zone).toLocalDate(), f.decimal("temperature"), f.decimal("templow"),
                    f.decimal("precipitation_probability")?.toInt(), describe(f.text("condition")).first,
                )
            },
            a.text("attribution"),
        )
    }

    private fun JsonObject.decimal(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()

    /** https://www.home-assistant.io/integrations/weather/ */
    private fun describe(condition: String): Pair<Sky, String> = when (condition) {
        "clear-night" -> Sky.CLEAR to "Clear"
        "sunny" -> Sky.CLEAR to "Sunny"
        "partlycloudy" -> Sky.PARTLY to "Partly cloudy"
        "cloudy" -> Sky.CLOUD to "Cloudy"
        "fog" -> Sky.FOG to "Fog"
        "hail" -> Sky.SLEET to "Hail"
        "lightning" -> Sky.STORM to "Lightning"
        "lightning-rainy" -> Sky.STORM to "Thunderstorm"
        "pouring" -> Sky.RAIN to "Heavy rain"
        "rainy" -> Sky.RAIN to "Rain"
        "snowy" -> Sky.SNOW to "Snow"
        "snowy-rainy" -> Sky.SLEET to "Sleet"
        "windy", "windy-variant" -> Sky.WIND to "Windy"
        else -> Sky.CLOUD to condition.replaceFirstChar(Char::uppercase)
    }

    /** The last day of a numeric sensor, so that a new graph does not start empty. */
    suspend fun history(entity: String): List<Point> {
        val since = Instant.now().minusSeconds(24 * 3600)
        val rows = rest("/api/history/period/$since?filter_entity_id=$entity&minimal_response&no_attributes").json
        return ((rows as? JsonArray)?.firstOrNull() as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { row ->
            val value = row.text("state").toDoubleOrNull() ?: return@mapNotNull null
            Point(runCatching { instant(row.text("last_changed")).toEpochMilli() }.getOrNull() ?: return@mapNotNull null, value)
        }
    }

    suspend fun picture(entity: String): ByteArray = rest("/api/camera_proxy/$entity").bytes

    /** The address of a live HLS stream, for cameras that Home Assistant can stream. */
    suspend fun stream(entity: String): String {
        val answer = ask { put("type", "camera/stream"); put("entity_id", entity); put("format", "hls") }
        return config.url + ((answer as? JsonObject)?.text("url")?.ifEmpty { null } ?: throw Trouble("This camera has no live stream"))
    }

    /** A tap on the board. Locks, covers and alarms are left out on purpose. */
    suspend fun tap(entity: String) {
        val domain = entity.substringBefore('.')
        if (domain !in CONTROLLABLE) throw Trouble("$domain cannot be controlled from the board")
        require(entity)
        ask {
            put("type", "call_service"); put("domain", domain)
            put("service", if (domain == "scene" || domain == "script") "turn_on" else "toggle")
            putJsonObject("target") { put("entity_id", entity) }
        }
    }

    companion object {
        private const val OFFLINE = "Home Assistant is not connected"
        val CONTROLLABLE = setOf("light", "switch", "fan", "input_boolean", "scene", "script")
    }
}
