package org.mantelboard.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.mantelboard.model.ImmichConfig
import org.mantelboard.model.int
import org.mantelboard.model.text

/** Reads albums from an Immich photo server. It never changes anything there. */
object Immich {
    class Album(val id: String, val name: String, val count: Int)

    private const val PAGE = 500
    /** Plenty for a slideshow, and it keeps memory use small on a TV stick. */
    private const val MOST_PHOTOS = 10_000

    suspend fun albums(c: ImmichConfig): List<Album> {
        val all = ask(c, "albums").items()
        // Before version 3, albums that others share with you come only when asked for.
        val shared = try {
            ask(c, "albums?shared=true").items()
        } catch (_: Trouble) {
            emptyList()
        }
        return (all + shared).map { Album(it.text("id"), it.text("albumName").ifBlank { "Untitled" }, it.int("assetCount", 0)) }
            .filter { it.id.isNotEmpty() }.distinctBy { it.id }.sortedBy { it.name.lowercase() }
    }

    /** The ids of an album's photos. Videos are left out. */
    suspend fun photos(c: ImmichConfig, album: String): List<String> {
        val whole = ask(c, "albums/${safe(album)}") as? JsonObject ?: throw Trouble("The answer was not in the expected format")
        // Version 3 stopped listing the photos here, so they come from a search instead.
        whole["assets"]?.let { return photoIds(it.items()) }
        val found = mutableListOf<String>()
        var next: Pair<String, String>? = null
        do {
            val body = buildJsonObject {
                putJsonArray("albumIds") { add(album) }
                put("size", PAGE)
                next?.let { (kind, value) -> if (kind == "page") put(kind, value.toInt()) else put(kind, value) }
            }
            val page = (ask(c, "search/metadata", body.toString()) as? JsonObject)?.get("assets") as? JsonObject
                ?: throw Trouble("The answer was not in the expected format")
            found += photoIds(page["items"].items())
            val before = next
            next = page.text("nextCursor").ifEmpty { null }?.let { "cursor" to it }
                ?: page.text("nextPage").toIntOrNull()?.let { "page" to it.toString() }
        } while (next != null && next != before && found.size < MOST_PHOTOS)
        return found.distinct().take(MOST_PHOTOS)
    }

    /** A copy of the photo in screen size, which Immich keeps ready. */
    suspend fun picture(c: ImmichConfig, photo: String): ByteArray = fetch(c, "assets/${safe(photo)}/thumbnail?size=preview").bytes

    private suspend fun ask(c: ImmichConfig, path: String, body: String? = null): JsonElement = fetch(c, path, body).json

    private suspend fun fetch(c: ImmichConfig, path: String, body: String? = null): Reply {
        if (c.url.isEmpty()) throw Trouble("Enter Immich's address")
        if (c.key.isEmpty()) throw Trouble("Enter an API key")
        try {
            // Redirects are not followed, so that the key cannot end up at another server.
            return Http.fetch("${c.url}/api/$path", headers = mapOf("x-api-key" to c.key, "Accept" to "*/*"), body = body, insecure = c.insecure, redirects = false)
        } catch (e: Trouble) {
            throw when (e.status) {
                401 -> Trouble("Immich did not accept the API key", 401)
                403 -> Trouble("The API key is missing a permission. It needs album.read, asset.read and asset.view", 403)
                404 -> Trouble("Immich was not found at that address, or the album is gone", 404)
                in 300..399 -> Trouble("That address sends visitors to another one. Enter the final address, often the one with https", e.status)
                else -> e
            }
        }
    }

    private fun safe(id: String) = id.filter { it.isLetterOrDigit() || it == '-' }

    private fun JsonElement?.items(): List<JsonObject> = (this as? JsonArray)?.filterIsInstance<JsonObject>()
        ?: throw Trouble("The answer was not in the expected format")

    private fun photoIds(assets: List<JsonObject>) = assets.filter { it.text("type") == "IMAGE" }.map { it.text("id") }.filter { it.isNotEmpty() }
}
