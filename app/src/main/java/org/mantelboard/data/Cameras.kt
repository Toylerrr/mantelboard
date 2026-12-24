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
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class Cameras(private val ha: HomeAssistant) {
    private class Session(val token: String, val expires: Long)

    private val sessions = ConcurrentHashMap<String, Session>()
    private val signIn = Mutex()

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
        val answer = (Http.fetch("$base?cmd=$name&token=$token", body = body, insecure = true).json as? JsonArray)?.firstOrNull() as? JsonObject
        if (answer == null || answer.int("code", -1) != 0) {
            throw Trouble((answer?.get("error") as? JsonObject)?.text("detail")?.ifEmpty { null }?.let { "The camera answered: $it" } ?: "The camera refused the request")
        }
        return answer["value"] as? JsonObject ?: JsonObject(emptyMap())
    }

    private suspend fun <T> reolink(c: CameraConfig, use: suspend (String, String) -> T): T {
        if (c.host.isEmpty()) throw Trouble("Enter the camera's address")
        val base = "${if (c.https) "https" else "http"}://${c.host}/cgi-bin/api.cgi"
        val key = "$base|${c.username}|${c.password}"
        // Cameras allow only a few sign-ins at once, so all requests share one.
        val session = signIn.withLock {
            sessions[key]?.takeIf { it.expires > System.currentTimeMillis() } ?: run {
                val token = call(base, "Login", "null") { putJsonObject("User") { put("userName", c.username); put("password", c.password) } }["Token"] as? JsonObject
                    ?: throw Trouble("The camera refused the sign-in")
                Session(token.text("name"), System.currentTimeMillis() + maxOf(60, token.int("leaseTime", 3600) - 120) * 1000L).also { sessions[key] = it }
            }
        }
        try {
            return use(base, session.token)
        } catch (e: Trouble) {
            sessions.remove(key, session)
            throw e
        }
    }

    companion object {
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
