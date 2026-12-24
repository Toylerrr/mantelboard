package org.mantelboard.server

import android.util.Base64
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.Response.IStatus
import fi.iki.elonen.NanoHTTPD.Response.Status
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.mantelboard.BuildConfig
import org.mantelboard.data.Cameras
import org.mantelboard.data.Discovery
import org.mantelboard.data.Immich
import org.mantelboard.data.Devices
import org.mantelboard.data.HomeAssistant
import org.mantelboard.data.Link
import org.mantelboard.data.Metrics
import org.mantelboard.data.News
import org.mantelboard.data.OpenMeteo
import org.mantelboard.data.Trouble
import org.mantelboard.data.explain
import org.mantelboard.engine.Engine
import org.mantelboard.model.AppJson
import org.mantelboard.model.CameraType
import org.mantelboard.model.sameLogin
import org.mantelboard.model.CameraConfig
import org.mantelboard.model.Config
import org.mantelboard.model.Sighting
import org.mantelboard.model.masked
import org.mantelboard.model.text
import org.mantelboard.model.unmasked
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URI
import java.time.Instant

private class Refusal(val status: IStatus, message: String) : Exception(message)

private enum class More(private val code: Int, private val text: String) : IStatus {
    TOO_LARGE(413, "Payload Too Large"), MISDIRECTED(421, "Misdirected Request"), TOO_MANY(429, "Too Many Requests");

    override fun getRequestStatus() = code
    override fun getDescription() = "$code $text"
}

/** Serves the settings page to a computer on the same network, and takes webhooks. */
class WebServer(
    private val engine: Engine,
    val access: Access,
    port: Int,
    private val asset: (String) -> InputStream?,
    private val openMeteo: OpenMeteo = OpenMeteo(),
    /** A picture of what the board shows right now, as a JPEG. */
    private val screenshot: () -> ByteArray?,
) : NanoHTTPD(port) {
    private val store = engine.store

    override fun serve(session: IHTTPSession): Response {
        val reply = try {
            guard(session)
            route(session)
        } catch (e: Refusal) {
            json(buildJsonObject { put("error", e.message) }, e.status)
        } catch (e: Trouble) {
            json(buildJsonObject { put("error", e.message) }, Status.BAD_REQUEST)
        } catch (e: Exception) {
            json(buildJsonObject { put("error", explain(e)) }, Status.INTERNAL_ERROR)
        }
        // A refused upload may not have been read. Its bytes must not be taken for the next request.
        if (reply.status.requestStatus >= 400 && session.headers["content-length"] != null) reply.closeConnection(true)
        reply.addHeader("X-Content-Type-Options", "nosniff")
        reply.addHeader("Referrer-Policy", "no-referrer")
        return reply
    }

    /** Keeps web pages from elsewhere from reaching the board through someone's browser. */
    private fun guard(s: IHTTPSession) {
        val host = s.headers["host"].orEmpty()
        if (!isHomeName(host)) throw Refusal(More.MISDIRECTED, "Open the board by its IP address")
        val origin = s.headers["origin"]
        if (origin != null && s.method != Method.GET && runCatching { URI(origin).authority }.getOrNull() != host) {
            throw Refusal(Status.FORBIDDEN, "Cross-site request refused")
        }
    }

    private fun signedIn(s: IHTTPSession) = access.accepts(s.cookies.read(COOKIE))

    private fun route(s: IHTTPSession): Response {
        val path = s.uri.trim('/')
        val parts = path.split('/')
        val call = "${s.method} /$path"
        when {
            parts[0] == "hook" -> return hook(s, parts.drop(1))
            call == "GET /api/session" -> return json(buildJsonObject { put("signedIn", signedIn(s)) })
            call == "POST /api/session" -> return signIn(s)
            parts[0] != "api" -> return page(s, path)
            !signedIn(s) -> throw Refusal(Status.UNAUTHORIZED, "Enter the code shown on the board")
        }
        return when (call) {
            "GET /api/config" -> json(AppJson.encodeToJsonElement(engine.config.masked()))
            "PUT /api/config" -> {
                engine.update(decode<Config>(readJson(s)).unmasked(engine.config))
                json(AppJson.encodeToJsonElement(engine.config.masked()))
            }
            "GET /api/status" -> status()
            "GET /api/entities" -> json(buildJsonArray {
                engine.ha.states.values.sortedBy { it.entity_id }.forEach {
                    addJsonObject { put("id", it.entity_id); put("name", it.name); put("state", it.state); put("unit", it.unit) }
                }
            })
            "GET /api/places" -> json(AppJson.encodeToJsonElement(runBlocking { openMeteo.find(s.query("q").orEmpty().take(100)) }))
            "GET /api/screen.jpg" -> picture(screenshot() ?: throw Refusal(Status.NOT_FOUND, "The board is not on screen right now"), "image/jpeg")
            "POST /api/test" -> test(s)
            "POST /api/reolink/find" -> {
                readJson(s) // Unread bytes would be taken for the start of the next request.
                json(buildJsonArray { runBlocking { Discovery.find() }.forEach { add(it) } })
            }
            "POST /api/reolink/cameras" -> {
                val asked = readJson(s).let {
                    CameraConfig("", host = it.text("host").trim().trimEnd('/').substringAfter("://"), username = it.text("username").trim(), password = it.text("password"))
                }
                // For an NVR that is already set up, the password need not be typed again.
                val login = if (asked.password.isEmpty()) asked.copy(password = engine.config.cameras.find { it.sameLogin(asked) }?.password.orEmpty()) else asked
                val device = try {
                    runBlocking { engine.cameras.list(login) }
                } catch (e: Exception) {
                    throw Trouble(explain(e))
                }
                json(buildJsonObject {
                    put("host", asked.host)
                    put("name", device.name)
                    putJsonArray("cameras") { device.cameras.forEach { addJsonObject { put("channel", it.channel); put("name", it.name); put("online", it.online) } } }
                })
            }
            "POST /api/immich/albums" -> {
                val c = store.clean(decode<Config>(readJson(s)).unmasked(engine.config)).immich
                val albums = try {
                    runBlocking { Immich.albums(c) }
                } catch (e: Exception) {
                    throw Trouble(explain(e))
                }
                json(buildJsonArray { albums.forEach { addJsonObject { put("id", it.id); put("name", it.name); put("count", it.count) } } })
            }
            "POST /api/test-alert" -> {
                val cam = engine.findCamera(readJson(s).text("camera")) ?: throw Refusal(Status.NOT_FOUND, "Save the camera first")
                engine.raise(cam, Sighting.PERSON, always = true)
                ok()
            }
            "GET /api/backup" -> json(AppJson.encodeToJsonElement(engine.config)).apply {
                addHeader("Content-Disposition", "attachment; filename=\"mantelboard-${Instant.now().toString().take(10)}.json\"")
            }
            "POST /api/restore" -> {
                val backup = readJson(s)
                if ("screen" !in backup || "hookToken" !in backup) throw Refusal(Status.BAD_REQUEST, "That is not a Mantelboard backup")
                // Each board keeps its own webhook token, so that a copy is not opened by the first one's cameras.
                engine.update(decode<Config>(backup).copy(hookToken = engine.config.hookToken))
                ok()
            }
            "POST /api/sign-out-all" -> { access.forgetAll(); ok() }
            "POST /api/photos" -> { store.addPhoto(readBytes(s, 25 * MB)); engine.picturesChanged(); photos() }
            "GET /api/photos" -> photos()
            "POST /api/logo" -> { store.setLogo(readBytes(s, 5 * MB)); engine.picturesChanged(); ok() }
            "DELETE /api/logo" -> { store.setLogo(null); engine.picturesChanged(); ok() }
            "GET /api/logo" -> picture(store.logo()?.readBytes() ?: throw Refusal(Status.NOT_FOUND, "No logo"), "image/png")
            "POST /api/calendars" -> {
                val url = store.addCalendar(s.query("name").orEmpty(), readBytes(s, 12 * MB))
                json(buildJsonObject { put("url", url) })
            }
            else -> {
                if (parts.size == 3 && parts[1] == "photos") {
                    val file = store.photos().find { it.name == parts[2] } ?: throw Refusal(Status.NOT_FOUND, "Not found")
                    if (s.method == Method.DELETE) { store.removePhoto(file.name); engine.picturesChanged(); return photos() }
                    if (s.method == Method.GET) return picture(file.readBytes(), "image/${file.extension.replace("jpg", "jpeg")}")
                }
                throw Refusal(Status.NOT_FOUND, "Not found")
            }
        }
    }

    private fun signIn(s: IHTTPSession): Response = when (access.tryCode(readJson(s).text("code"))) {
        Access.Result.WAIT -> throw Refusal(More.TOO_MANY, "Too many tries. Wait a minute, then use the new code on the board")
        Access.Result.WRONG -> throw Refusal(Status.UNAUTHORIZED, "That is not the code on the board")
        Access.Result.OK -> ok().apply {
            addHeader("Set-Cookie", "$COOKIE=${access.ticket()}; HttpOnly; SameSite=Strict; Path=/; Max-Age=${Access.DAYS * 24 * 3600}")
        }
    }

    private fun page(s: IHTTPSession, path: String): Response {
        if (s.method != Method.GET && s.method != Method.HEAD) throw Refusal(Status.METHOD_NOT_ALLOWED, "Not allowed")
        val name = path.ifEmpty { "index.html" }
        val stream = if (".." in name) null else asset(name)
        val bytes = stream?.use { it.readBytes() } ?: throw Refusal(Status.NOT_FOUND, "Not found")
        val type = TYPES[name.substringAfterLast('.')] ?: "application/octet-stream"
        return newFixedLengthResponse(Status.OK, type, ByteArrayInputStream(bytes), bytes.size.toLong()).apply {
            addHeader("Cache-Control", if (name.endsWith(".woff2")) "max-age=31536000" else "no-cache")
            if (name.endsWith(".html")) addHeader("Content-Security-Policy", CSP)
        }
    }

    private fun status() = json(buildJsonObject {
        put("version", BuildConfig.VERSION_NAME)
        put("canStartAtBoot", engine.canStartAtBoot)
        putJsonObject("homeassistant") {
            put("link", engine.ha.status.value.link.name.lowercase())
            put("message", engine.ha.status.value.message)
            put("entities", engine.ha.states.size)
        }
        putJsonObject("problems") { engine.board.value.problems.forEach { (k, v) -> put(k, v) } }
        putJsonArray("controllable") { HomeAssistant.CONTROLLABLE.forEach { add(it) } }
    })

    /** Tries one item with the values on the page, before they are saved. */
    private fun test(s: IHTTPSession): Response {
        val body = readJson(s)
        val kind = body.text("kind")
        val c = store.clean(decode<Config>(body["config"] ?: throw Trouble("Nothing to test")).unmasked(engine.config))
        val id = body.text("id")
        fun <T> found(item: T?) = item ?: throw Trouble("Nothing to test")
        return try {
            var image: ByteArray? = null
            val message = runBlocking {
                when (kind) {
                    "calendars" -> engine.loadCalendar(found(c.calendars.find { it.id == id }), c).let { events ->
                        val next = events.find { it.end > Instant.now() }
                        "Read ${count(events.size, "event")}${next?.let { ". Next: ${it.title}" }.orEmpty()}"
                    }
                    "feeds" -> "Read ${count(News.load(found(c.feeds.find { it.id == id }).url).size, "headline")}"
                    "devices" -> Devices.check(found(c.devices.find { it.id == id })).let { if (it.up) "Up, ${it.millis} ms" else throw Trouble("Down, or not reachable from the board") }
                    "metrics" -> Metrics.load(found(c.metrics.find { it.id == id }), engine.ha).let { r ->
                        if (r.replaces) "Read ${count(r.points.size, "point")}. Latest: ${r.points.last().value}" else "Value: ${r.points.last().value}"
                    }
                    "cameras" -> found(c.cameras.find { it.id == id }).let { cam ->
                        if (cam.type == CameraType.RTSP) {
                            Cameras.rtspUrls(cam).firstOrNull() ?: throw Trouble("Enter the stream address")
                            engine.cameras.videoProblem(cam)?.let { throw Trouble(it.replaceFirstChar(Char::uppercase)) }
                            "The camera answers. Save, then use “Show on board now” under Alerts to check the video"
                        } else {
                            image = engine.cameras.picture(cam)
                            val video = if (cam.type == CameraType.REOLINK) engine.cameras.videoProblem(cam) else null
                            val how = if (cam.type == CameraType.REOLINK && engine.cameras.usesOwnProtocol(cam)) " over Reolink's own protocol" else ""
                            if (video == null) "Picture received$how" else "Picture received$how, but $video"
                        }
                    }
                    else -> throw Trouble("Nothing to test")
                }
            }
            json(buildJsonObject {
                put("ok", true)
                put("message", message)
                image?.let { put("image", "data:image/${Cameras.pictureType(it)?.replace("jpg", "jpeg")};base64,${Base64.encodeToString(it, Base64.NO_WRAP)}") }
            })
        } catch (e: Exception) {
            json(buildJsonObject { put("ok", false); put("message", explain(e)) })
        }
    }

    private fun count(n: Int, word: String) = "$n $word${if (n == 1) "" else "s"}"

    /** Called by cameras, NVRs and Home Assistant. The token in the address is the key. */
    private fun hook(s: IHTTPSession, parts: List<String>): Response {
        if (parts.firstOrNull() != engine.config.hookToken) throw Refusal(Status.NOT_FOUND, "Not found")
        val payload = if (s.method == Method.POST) {
            runCatching { AppJson.parseToJsonElement(readBytes(s, 2 * MB).toString(Charsets.UTF_8)) as? JsonObject }.getOrNull()
        } else null
        fun value(name: String) = s.query(name) ?: (payload?.get(name) as? JsonPrimitive)?.contentOrNull
        val seconds = value("seconds")?.toDoubleOrNull()?.toInt()?.coerceIn(3, 3600)
        when (parts.getOrNull(1)) {
            "camera" -> {
                val cam = engine.findCamera(parts.getOrNull(2).orEmpty()) ?: throw Refusal(Status.NOT_FOUND, "No camera has that name")
                val shown = engine.raise(cam, Cameras.sightingFrom(s.query("type"), payload), seconds ?: cam.alert.seconds)
                return json(buildJsonObject { put("shown", shown) })
            }
            "message" -> engine.say(value("text")?.take(500)?.ifBlank { null } ?: throw Trouble("Add some text"), seconds ?: 20)
            "screen" -> engine.screenOn.value = when (value("state")) {
                "on" -> true
                "off" -> false
                "auto" -> null
                else -> throw Trouble("state is on, off or auto")
            }
            "dismiss" -> { engine.alert.value = null; engine.notice.value = null }
            else -> throw Refusal(Status.NOT_FOUND, "Not found")
        }
        return ok()
    }

    private fun photos() = json(buildJsonArray { store.photos().forEach { add(it.name) } })
    private fun ok() = json(buildJsonObject { put("ok", true) })

    private fun picture(bytes: ByteArray, type: String) = newFixedLengthResponse(Status.OK, type, ByteArrayInputStream(bytes), bytes.size.toLong())
        .apply { addHeader("Cache-Control", "no-store") }

    private fun json(value: JsonElement, status: IStatus = Status.OK): Response =
        newFixedLengthResponse(status, "application/json; charset=utf-8", AppJson.encodeToString(value)).apply { addHeader("Cache-Control", "no-store") }

    private fun IHTTPSession.query(name: String): String? = parameters[name]?.firstOrNull()

    private inline fun <reified T> decode(value: JsonElement): T = try {
        AppJson.decodeFromJsonElement<T>(value)
    } catch (_: SerializationException) {
        throw Refusal(Status.BAD_REQUEST, "Some of the settings are not in the expected format")
    }

    private fun readBytes(s: IHTTPSession, max: Int): ByteArray {
        val size = s.headers["content-length"]?.toLongOrNull() ?: 0
        if (size > max) throw Refusal(More.TOO_LARGE, "That file is too large")
        val bytes = ByteArray(size.toInt())
        var at = 0
        while (at < bytes.size) {
            val n = s.inputStream.read(bytes, at, bytes.size - at)
            if (n < 0) throw Refusal(Status.BAD_REQUEST, "The upload was cut short")
            at += n
        }
        return bytes
    }

    private fun readJson(s: IHTTPSession): JsonObject {
        // Another site cannot send this content type without the board's permission.
        if (s.headers["content-type"]?.startsWith("application/json") != true) throw Refusal(Status.UNSUPPORTED_MEDIA_TYPE, "Send JSON")
        return runCatching { AppJson.parseToJsonElement(readBytes(s, 4 * MB).toString(Charsets.UTF_8)) as JsonObject }
            .getOrElse { if (it is Refusal) throw it else throw Refusal(Status.BAD_REQUEST, "That is not valid JSON") }
    }

    companion object {
        const val PORT = 8088
        private const val MB = 1024 * 1024
        private const val COOKIE = "mantelboard"
        private const val CSP = "default-src 'self'; img-src 'self' data: blob:; style-src 'self' 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"
        private val TYPES = mapOf(
            "html" to "text/html; charset=utf-8", "js" to "text/javascript; charset=utf-8", "css" to "text/css; charset=utf-8",
            "json" to "application/json; charset=utf-8", "woff2" to "font/woff2", "txt" to "text/plain; charset=utf-8", "svg" to "image/svg+xml",
        )

        /**
         * Only IP addresses and names used on home networks are answered. That stops
         * a public site from pointing its own domain at the board.
         */
        fun isHomeName(host: String): Boolean {
            val name = if (host.startsWith("[")) return host.contains("]") else host.substringBefore(':').lowercase()
            if (Regex("\\d{1,3}(\\.\\d{1,3}){3}").matches(name)) return true
            return name.isNotEmpty() && ('.' !in name || listOf(".local", ".lan", ".home", ".internal", ".home.arpa").any(name::endsWith))
        }
    }
}
