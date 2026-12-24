package org.mantelboard.engine

import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.mantelboard.data.Cameras
import org.mantelboard.data.Trouble
import org.mantelboard.model.AppJson
import org.mantelboard.model.Config
import org.mantelboard.model.Orientation
import org.mantelboard.model.Tile
import org.mantelboard.model.cleaned
import java.io.File
import java.security.MessageDigest

/** Everything the board remembers, kept in the app's private folder. */
class Store(private val dir: File, private val presets: String) {
    private val configFile = File(dir, "config.json")
    val photosDir = File(dir, "photos").apply { mkdirs() }
    val calendarsDir = File(dir, "calendars").apply { mkdirs() }

    fun loadConfig(): Config {
        val stored = if (configFile.exists()) {
            runCatching { AppJson.decodeFromString<Config>(configFile.readText()) }.getOrElse {
                // Keep the damaged file so that nothing is lost, and start fresh.
                val aside = File(dir, "config.damaged-${System.currentTimeMillis()}.json")
                configFile.renameTo(aside)
                Log.e("Store", "The settings could not be read. They were moved to ${aside.name}", it)
                Config()
            }
        } else Config()
        return clean(stored).also(::saveConfig)
    }

    fun clean(config: Config) = config.cleaned(::defaultTiles)

    fun saveConfig(config: Config) = write("config.json", AppJson.encodeToString(config))

    private fun defaultTiles(orientation: Orientation): List<Tile> = preset("everything", orientation)

    fun preset(name: String, orientation: Orientation): List<Tile> =
        AppJson.parseToJsonElement(presets).jsonObject.getValue(name).jsonObject.getValue(orientation.name.lowercase()).jsonArray
            .map { AppJson.decodeFromJsonElement<Tile>(it) }

    /** Written beside the old file and then swapped, so a power cut cannot leave half a file. */
    @Synchronized
    fun write(name: String, text: String) {
        val next = File(dir, "$name.new")
        next.writeText(text)
        if (!next.renameTo(File(dir, name))) throw Trouble("The settings could not be saved. Is the storage full?")
    }

    fun read(name: String): String? = File(dir, name).takeIf { it.exists() }?.readText()

    fun photos(): List<File> = photosDir.listFiles { f -> f.extension in setOf("jpg", "png", "webp") }.orEmpty().sortedBy { it.name }

    fun addPhoto(bytes: ByteArray) {
        val type = Cameras.pictureType(bytes) ?: throw Trouble("Use a JPEG, PNG or WebP picture")
        val name = MessageDigest.getInstance("SHA-1").digest(bytes).take(8).joinToString("") { "%02x".format(it) }
        File(photosDir, "$name.$type").writeBytes(bytes)
    }

    fun removePhoto(name: String) {
        photos().find { it.name == name }?.delete()
    }

    fun logo(): File? = File(dir, "logo").takeIf { it.exists() }

    fun setLogo(bytes: ByteArray?) {
        if (bytes == null) File(dir, "logo").delete()
        else if (Cameras.isPicture(bytes)) File(dir, "logo").writeBytes(bytes)
        else throw Trouble("Use a JPEG, PNG or WebP picture")
    }

    /** Saves an uploaded .ics file and returns the address that calendars use for it. */
    fun addCalendar(name: String, bytes: ByteArray): String {
        val safe = name.substringBeforeLast('.').filter { it.isLetterOrDigit() || it in " -_" }.trim().take(60).ifEmpty { "calendar" } + ".ics"
        File(calendarsDir, safe).writeBytes(bytes)
        return "file:$safe"
    }

    fun calendarText(address: String): String {
        val name = address.removePrefix("file:")
        return calendarsDir.listFiles().orEmpty().find { it.name == name }?.readText() ?: throw Trouble("The file $name is not on this device. Upload it again")
    }
}

@Serializable
data class SavedPoint(val at: Long, val value: Double)
