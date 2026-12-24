package org.mantelboard.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromJsonElement
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.mantelboard.model.AppJson
import org.mantelboard.model.Config
import org.mantelboard.model.Units
import java.time.LocalDate

enum class Sky { CLEAR, PARTLY, CLOUD, FOG, DRIZZLE, RAIN, SNOW, SLEET, STORM, WIND }

data class WeatherNow(
    val temp: Double?, val feels: Double?, val humidity: Double?, val wind: Double?, val windUnit: String,
    val night: Boolean, val sky: Sky, val text: String,
)

data class WeatherDay(val date: LocalDate, val high: Double?, val low: Double?, val rain: Int?, val sky: Sky)

data class Weather(val now: WeatherNow, val days: List<WeatherDay>, val credit: String)

@Serializable
data class FoundPlace(val name: String, val detail: String, val lat: Double, val lon: Double, val timezone: String)

/** https://open-meteo.com/en/docs: no account or key. Free for non-commercial use, data under CC BY 4.0. */
class OpenMeteo(private val forecast: String = "https://api.open-meteo.com", private val places: String = "https://geocoding-api.open-meteo.com") {

    @Serializable
    private class Current(
        val temperature_2m: Double? = null, val apparent_temperature: Double? = null, val relative_humidity_2m: Double? = null,
        val weather_code: Int? = null, val is_day: Int = 1, val wind_speed_10m: Double? = null,
    )

    @Serializable
    private class Daily(
        val time: List<String>, val weather_code: List<Int?>, val temperature_2m_max: List<Double?>, val temperature_2m_min: List<Double?>,
        val precipitation_probability_max: List<Int?> = emptyList(),
    )

    @Serializable
    private class Forecast(val current: Current, val daily: Daily)

    @Serializable
    private class Hit(val name: String, val admin1: String = "", val country: String = "", val latitude: Double, val longitude: Double, val timezone: String = "")

    @Serializable
    private class Hits(val results: List<Hit> = emptyList())

    suspend fun load(config: Config): Weather {
        val lat = config.location.lat
        val lon = config.location.lon
        if (lat == null || lon == null) throw Trouble("Choose a location")
        val imperial = config.units == Units.IMPERIAL
        val url = "$forecast/v1/forecast".toHttpUrl().newBuilder()
            .addQueryParameter("latitude", "$lat").addQueryParameter("longitude", "$lon")
            .addQueryParameter("timezone", config.zone.id).addQueryParameter("forecast_days", "7")
            .addQueryParameter("current", "temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,is_day,wind_speed_10m")
            .addQueryParameter("daily", "weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max")
            .addQueryParameter("temperature_unit", if (imperial) "fahrenheit" else "celsius")
            .addQueryParameter("wind_speed_unit", if (imperial) "mph" else "kmh")
            .build()
        val f = AppJson.decodeFromJsonElement<Forecast>(Http.fetch(url.toString()).json)
        val (sky, text) = describe(f.current.weather_code)
        return Weather(
            WeatherNow(
                f.current.temperature_2m, f.current.apparent_temperature, f.current.relative_humidity_2m, f.current.wind_speed_10m,
                if (imperial) "mph" else "km/h", f.current.is_day == 0, sky, text,
            ),
            f.daily.time.mapIndexed { i, day ->
                WeatherDay(
                    LocalDate.parse(day), f.daily.temperature_2m_max.getOrNull(i), f.daily.temperature_2m_min.getOrNull(i),
                    f.daily.precipitation_probability_max.getOrNull(i), describe(f.daily.weather_code.getOrNull(i)).first,
                )
            },
            "Open-Meteo.com",
        )
    }

    suspend fun find(name: String): List<FoundPlace> {
        val url = "$places/v1/search".toHttpUrl().newBuilder().addQueryParameter("name", name).addQueryParameter("count", "6").build()
        return AppJson.decodeFromJsonElement<Hits>(Http.fetch(url.toString()).json).results
            .map { FoundPlace(it.name, listOf(it.admin1, it.country).filter(String::isNotEmpty).joinToString(", "), it.latitude, it.longitude, it.timezone) }
    }

    /** WMO weather codes, as listed in the Open-Meteo documentation. */
    private fun describe(code: Int?): Pair<Sky, String> = when (code) {
        0 -> Sky.CLEAR to "Clear"
        1 -> Sky.CLEAR to "Mostly clear"
        2 -> Sky.PARTLY to "Partly cloudy"
        3 -> Sky.CLOUD to "Overcast"
        45, 48 -> Sky.FOG to "Fog"
        51, 53, 55 -> Sky.DRIZZLE to "Drizzle"
        56, 57 -> Sky.SLEET to "Freezing drizzle"
        61 -> Sky.RAIN to "Light rain"
        63 -> Sky.RAIN to "Rain"
        65 -> Sky.RAIN to "Heavy rain"
        66, 67 -> Sky.SLEET to "Freezing rain"
        71 -> Sky.SNOW to "Light snow"
        73 -> Sky.SNOW to "Snow"
        75 -> Sky.SNOW to "Heavy snow"
        77 -> Sky.SNOW to "Snow grains"
        80, 81 -> Sky.RAIN to "Showers"
        82 -> Sky.RAIN to "Heavy showers"
        85, 86 -> Sky.SNOW to "Snow showers"
        95 -> Sky.STORM to "Thunderstorm"
        96, 99 -> Sky.STORM to "Thunderstorm, hail"
        else -> Sky.CLOUD to ""
    }
}
