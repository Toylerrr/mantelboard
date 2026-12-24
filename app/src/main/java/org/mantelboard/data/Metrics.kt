package org.mantelboard.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.mantelboard.model.MetricConfig
import org.mantelboard.model.MetricSource
import java.time.Instant

/** One measurement. `at` is null when the source gave no time. */
data class Point(val at: Long?, val value: Double)

/** `replaces` is true when the source sent a whole series, not one new value. */
class Reading(val points: List<Point>, val replaces: Boolean)

object Metrics {
    suspend fun load(m: MetricConfig, ha: HomeAssistant): Reading = when (m.source) {
        MetricSource.MANUAL -> one(m.value ?: throw Trouble("Type a number"))
        MetricSource.HOME_ASSISTANT -> one(number(ha.require(m.entity).state))
        MetricSource.REST -> pick(Http.fetch(m.url, headers = bearer(m), insecure = m.insecure).json, m.path)
        MetricSource.GRAPHQL -> {
            val body = buildJsonObject { put("query", m.query) }.toString()
            val answer = Http.fetch(m.url, headers = bearer(m), body = body, insecure = m.insecure).json
            val error = ((answer as? JsonObject)?.get("errors") as? JsonArray)?.firstOrNull()
            if (error != null) throw Trouble((dig(error, "message") as? JsonPrimitive)?.contentOrNull ?: "The query failed")
            pick(answer, if (m.path == "data" || m.path.startsWith("data.")) m.path else "data.${m.path}")
        }
        MetricSource.INFLUX -> influx(m)
    }

    private fun one(value: Double) = Reading(listOf(Point(null, value)), replaces = false)

    private fun bearer(m: MetricConfig) = when {
        m.token.isEmpty() -> emptyMap()
        ' ' in m.token -> mapOf("Authorization" to m.token)
        else -> mapOf("Authorization" to "Bearer ${m.token}")
    }

    /** Follows a path such as `data.items[0].value`. */
    fun dig(root: JsonElement, path: String): JsonElement? =
        Regex("[^.\\[\\]]+").findAll(path).fold(root as JsonElement?) { at, step ->
            when (at) {
                is JsonObject -> at[step.value]
                is JsonArray -> step.value.toIntOrNull()?.let(at::getOrNull)
                else -> null
            }
        }

    private fun pick(root: JsonElement, path: String): Reading = when (val found = dig(root, path)) {
        is JsonArray -> {
            if (found.isEmpty()) throw Trouble("The list is empty")
            Reading(found.takeLast(500).map { Point(null, number((it as? JsonPrimitive)?.contentOrNull)) }, replaces = true)
        }
        else -> one(number((found as? JsonPrimitive)?.contentOrNull))
    }

    private fun number(text: String?): Double = when (text) {
        "on", "true" -> 1.0
        "off", "false" -> 0.0
        else -> text?.replace(Regex("[,\\s%$€£]"), "")?.toDoubleOrNull()?.takeIf(Double::isFinite)
            ?: throw Trouble("No number was found there. Check the path to the value")
    }

    private suspend fun influx(m: MetricConfig): Reading {
        val base = m.url.trimEnd('/')
        val auth = if (m.token.isEmpty()) emptyMap() else mapOf("Authorization" to "Token ${m.token}")
        val points = if (Regex("from\\s*\\(\\s*bucket").containsMatchIn(m.query)) {
            val url = "$base/api/v2/query".toHttpUrlOrNull()?.newBuilder()?.addQueryParameter("org", m.db)?.build() ?: throw Trouble("That address is not valid")
            fluxCsv(Http.fetch("$url", headers = auth + ("Accept" to "application/csv"), body = m.query, contentType = "application/vnd.flux", insecure = m.insecure).text)
        } else {
            val url = "$base/query".toHttpUrlOrNull()?.newBuilder()?.addQueryParameter("db", m.db)?.addQueryParameter("q", m.query)
                ?.addQueryParameter("epoch", "ms")?.build() ?: throw Trouble("That address is not valid")
            influxJson(Http.fetch("$url", headers = auth, insecure = m.insecure).json)
        }
        if (points.isEmpty()) throw Trouble("The query returned no numbers")
        return Reading(points.takeLast(500), replaces = true)
    }

    fun influxJson(answer: JsonElement): List<Point> {
        (dig(answer, "results[0].error") as? JsonPrimitive)?.contentOrNull?.let { throw Trouble(it) }
        return (dig(answer, "results[0].series[0].values") as? JsonArray).orEmpty().mapNotNull { row ->
            val value = (dig(row, "[1]") as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
            Point((dig(row, "[0]") as? JsonPrimitive)?.doubleOrNull?.toLong(), value)
        }
    }

    /** The annotated CSV that InfluxDB 2 returns for Flux. */
    fun fluxCsv(csv: String): List<Point> {
        var header: List<String>? = null
        val points = mutableListOf<Point>()
        for (line in csv.lineSequence()) {
            if (line.isBlank() || line.startsWith("#")) {
                header = null
                continue
            }
            val cells = line.split(',')
            val names = header ?: run { header = cells; null } ?: continue
            val value = cells.getOrNull(names.indexOf("_value"))?.toDoubleOrNull() ?: continue
            points += Point(cells.getOrNull(names.indexOf("_time"))?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }, value)
        }
        return points.sortedBy { it.at ?: 0 }
    }
}
