package org.mantelboard.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.mantelboard.model.CameraConfig
import org.mantelboard.model.CameraType
import org.mantelboard.model.Sighting
import org.mantelboard.model.int
import org.mantelboard.model.text
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/** The camera itself said no, as opposed to something else going wrong. */
private class Refused(message: String) : Trouble(message)

class Cameras(private val ha: HomeAssistant) {
    private class Session(val base: String, val token: String, val expires: Long)

    private val sessions = ConcurrentHashMap<String, Session>()
    private val signIn = ConcurrentHashMap<String, Mutex>()

    /** Whether each camera last answered on http or https. */
    private val schemes = ConcurrentHashMap<String, String>()

    /** A still picture as JPEG, PNG or WebP bytes. */
    suspend fun picture(c: CameraConfig): ByteArray {
        val bytes = when (c.type) {
            CameraType.REOLINK -> reolink(c) { base, token ->
                Http.fetch("$base?cmd=Snap&channel=${c.channel - 1}&snapType=sub&rs=${System.currentTimeMillis()}&token=$token", insecure = true).bytes
                    .also { if (!isPicture(it)) throw Trouble("The camera did not send a picture") }
            }
            CameraType.HOME_ASSISTANT -> ha.picture(c.entity)
            CameraType.SNAPSHOT -> Http.fetch(c.url, Login(c.username, c.password), insecure = c.insecure).bytes
            CameraType.RTSP -> throw Trouble("This camera sends live video only")
        }
        if (!isPicture(bytes)) throw Trouble("That address did not send a picture")
        return bytes
    }

    /** The address to play for live video, or null if there are only still pictures. */
    suspend fun live(c: CameraConfig): String? = when (c.type) {
        CameraType.HOME_ASSISTANT -> ha.stream(c.entity)
        else -> rtspUrl(c)
    }

    /** One camera, or each camera of an NVR or hub. */
    class Found(val channel: Int, val name: String, val online: Boolean)
    class Device(val name: String, val cameras: List<Found>)

    /** Lists the cameras at an address. A single camera gives a list of one. */
    suspend fun list(c: CameraConfig): Device = reolink(c) { base, token ->
        val info = call(base, "GetDevInfo", token) {}["DevInfo"] as? JsonObject ?: JsonObject(emptyMap())
        val name = info.text("name").ifBlank { info.text("model") }.ifBlank { "Reolink" }
        val channels = info.int("channelNum", 1)
        // Single cameras do not know this command.
        val status = try {
            (call(base, "GetChannelstatus", token) {}["status"] as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
        } catch (_: Trouble) {
            emptyList()
        }
        // An NVR lists its empty sockets too: offline and without a name.
        val used = status.filter { it.int("online", 0) == 1 || it.text("name").isNotBlank() }
        Device(name, when {
            used.isNotEmpty() -> used.map { s -> s.int("channel", 0).let { Found(it + 1, s.text("name").ifBlank { "Camera ${it + 1}" }, s.int("online", 0) == 1) } }
            status.isNotEmpty() -> emptyList()
            channels > 1 -> (1..channels).map { Found(it, "$name $it", true) }
            else -> listOf(Found(1, name, true))
        })
    }

    /** Says what is wrong when nothing answers at the camera's video port, and null when something does. */
    suspend fun videoProblem(c: CameraConfig): String? {
        val address = rtspUrl(c)?.let { runCatching { URI(it) }.getOrNull() } ?: return null
        val host = address.host ?: return null
        val port = if (address.port > 0) address.port else RTSP_PORT
        if (Devices.look(host, listOf(port))[port] == Devices.Port.OPEN) return null
        return "live video does not answer at $host port $port. Turn on RTSP in the camera's settings"
    }

    /**
     * What a Reolink camera is seeing right now. GetAiState answers with plain
     * numbers on old firmware and with `alarm_state` objects on newer firmware.
     */
    suspend fun sightings(c: CameraConfig): Set<Sighting> {
        val channel = c.channel - 1
        val ai = runCatching { command(c, "GetAiState", channel) }.getOrNull().orEmpty()
        val seen = ai.mapNotNullTo(mutableSetOf()) { (key, value) ->
            val on = (value as? JsonPrimitive)?.intOrNull == 1 || (value as? JsonObject)?.int("alarm_state", 0) == 1
            if (on) AI_NAMES[key] else null
        }
        if (command(c, "GetMdState", channel).int("state", 0) == 1) seen += Sighting.MOTION
        return seen
    }

    private suspend fun command(c: CameraConfig, name: String, channel: Int): JsonObject =
        reolink(c) { base, token -> call(base, name, token) { put("channel", channel) } }

    private suspend fun call(base: String, name: String, token: String, param: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject {
        val body = buildJsonArray { addJsonObject { put("cmd", name); put("action", 0); putJsonObject("param", param) } }.toString()
        val answer = (Http.fetch("$base?cmd=$name&token=$token", body = body, insecure = true, redirects = false).json as? JsonArray)?.firstOrNull() as? JsonObject
        if (answer == null || answer.int("code", -1) != 0) {
            throw Refused((answer?.get("error") as? JsonObject)?.text("detail")?.ifEmpty { null }?.let { "The camera answered: $it" } ?: "The camera refused the request")
        }
        return answer["value"] as? JsonObject ?: JsonObject(emptyMap())
    }

    private suspend fun <T> reolink(c: CameraConfig, use: suspend (String, String) -> T): T {
        if (c.host.isEmpty()) throw Trouble("Enter the camera's address")
        val key = "${c.host}|${c.https}|${c.username}|${c.password}"
        // Cameras allow only a few sign-ins at once, so all requests to one share a session.
        val session = signIn.getOrPut(key) { Mutex() }.withLock {
            sessions[key]?.takeIf { it.expires > System.currentTimeMillis() } ?: signIn(c).also { sessions[key] = it }
        }
        try {
            return use(session.base, session.token)
        } catch (e: Trouble) {
            sessions.remove(key, session)
            throw e
        } catch (e: IOException) {
            sessions.remove(key, session)
            throw e
        }
    }

    /** Many cameras have only http or only https turned on, so the other one is tried too. */
    private suspend fun signIn(c: CameraConfig): Session {
        val chosen = if (c.https) "https" else "http"
        val first = schemes[c.host] ?: chosen
        var answered: Trouble? = null
        for (scheme in listOf(first, if (first == "http") "https" else "http")) {
            val base = "$scheme://${c.host}/cgi-bin/api.cgi"
            try {
                val token = call(base, "Login", "null") { putJsonObject("User") { put("userName", c.username); put("password", c.password) } }["Token"] as? JsonObject
                    ?: throw Refused("The camera refused the sign-in")
                schemes[c.host] = scheme
                return Session(base, token.text("name"), System.currentTimeMillis() + maxOf(60, token.int("leaseTime", 3600) - 120) * 1000L)
            } catch (e: Refused) {
                throw e // It is the camera, and a second wrong password could lock the account.
            } catch (e: Trouble) {
                answered = e // Something else, such as a page that sends browsers on to https.
            } catch (_: IOException) {
            }
        }
        schemes.remove(c.host)
        throw Trouble(whyNot(c.host, answered))
    }

    /** Looks at the ports a Reolink camera uses, to say what to change. */
    private suspend fun whyNot(address: String, answered: Trouble?): String {
        if (answered != null) return "Something answered at $address, but not like a Reolink camera (${answered.message}). Check the address"
        val host = address.replace(Regex(":\\d+$"), "")
        val ports = Devices.look(host, listOf(80, 443, RTSP_PORT, REOLINK_PORT))
        fun open(port: Int) = ports[port] == Devices.Port.OPEN
        return when {
            host != address && (open(80) || open(443)) -> "Nothing works on that port, but the camera's web access is at $host. Remove the port number"
            open(80) || open(443) -> "$host accepts connections, but its web access does not answer. Restart the camera and try again"
            open(RTSP_PORT) || open(REOLINK_PORT) ->
                "The camera is there, but its web access is off. In the Reolink app, open the camera's Server Settings (under Advanced Network Settings) and turn on HTTP or HTTPS, and RTSP"
            ports.values.any { it == Devices.Port.CLOSED } ->
                "Something is at $host, but it does not answer like a Reolink camera. Check the address. If it is right, turn on HTTP or HTTPS in the camera's Server Settings. Battery cameras need a Home Hub or NVR"
            else -> "Nothing answered at $host. Check the address, that the camera is on, and that this device is on the same network"
        }
    }

    companion object {
        private const val RTSP_PORT = 554
        /** The port that Reolink's own apps use. It is always on. */
        private const val REOLINK_PORT = 9000

        private val AI_NAMES = mapOf(
            "people" to Sighting.PERSON, "vehicle" to Sighting.VEHICLE, "dog_cat" to Sighting.ANIMAL,
            "package" to Sighting.PACKAGE, "visitor" to Sighting.DOORBELL,
        )

        fun rtspUrl(c: CameraConfig): String? {
            val raw = when {
                c.rtsp.isNotEmpty() -> c.rtsp
                c.type == CameraType.REOLINK && c.host.isNotEmpty() -> "rtsp://${c.host.replace(Regex(":\\d+$"), "")}:554/h264Preview_%02d_sub".format(c.channel)
                else -> return null
            }
            if (!raw.startsWith("rtsp://", true)) throw Trouble("A stream address starts with rtsp://")
            if (c.username.isEmpty() || raw.substring(7).substringBefore('/').contains('@')) return raw
            fun safe(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
            return "rtsp://${safe(c.username)}:${safe(c.password)}@${raw.substring(7)}"
        }

        /** Judged by content, since cameras often mislabel their pictures. */
        fun isPicture(b: ByteArray) = pictureType(b) != null

        fun pictureType(b: ByteArray): String? = when {
            b.size < 12 -> null
            b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() -> "jpg"
            b[0] == 0x89.toByte() && b.decodeToString(1, 4) == "PNG" -> "png"
            b.decodeToString(0, 4) == "RIFF" && b.decodeToString(8, 12) == "WEBP" -> "webp"
            else -> null
        }

        private val WORDS = listOf(
            Sighting.DOORBELL to "visitor|doorbell|ring", Sighting.PERSON to "people|person|human|face", Sighting.VEHICLE to "vehicle|\\bcar\\b",
            Sighting.ANIMAL to "\\bdog|\\bcat\\b|dog_cat|\\bpet\\b|animal", Sighting.PACKAGE to "package|parcel",
        ).map { (type, words) -> type to Regex(words, RegexOption.IGNORE_CASE) }

        fun sightingIn(text: String): Sighting? = WORDS.firstOrNull { (_, re) -> re.containsMatchIn(text) }?.first

        /** Finds what was seen in whatever a camera or NVR posts to the webhook. */
        fun sightingFrom(asked: String?, payload: JsonElement?): Sighting {
            asked?.let(::sightingIn)?.let { return it }
            val body = payload as? JsonObject ?: return Sighting.MOTION
            val alarm = body["alarm"] as? JsonObject ?: body
            return sightingIn(listOf("type", "title", "message").joinToString(" ") { alarm.text(it) }) ?: Sighting.MOTION
        }
    }
}
