package org.mantelboard.data

import java.nio.charset.Charset

object News {
    private val named = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ", "rsquo" to "’", "lsquo" to "‘",
        "rdquo" to "”", "ldquo" to "“", "ndash" to "–", "mdash" to "—", "hellip" to "…",
    )
    private val entity = Regex("&(#x[0-9a-f]+|#\\d+|\\w+);", RegexOption.IGNORE_CASE)
    private val item = Regex("<(item|entry)[\\s>].*?</\\1>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val title = Regex("<title(?:\\s[^>]*)?>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val cdata = Regex("^\\s*<!\\[CDATA\\[(.*?)]]>\\s*$", RegexOption.DOT_MATCHES_ALL)

    suspend fun load(url: String): List<String> {
        val bytes = Http.fetch(url, maxBytes = 5L * 1024 * 1024).bytes
        val declared = Regex("encoding=[\"']([\\w-]+)[\"']").find(bytes.decodeToString(0, minOf(200, bytes.size)))?.groupValues?.get(1)
        val charset = declared?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
        return parse(bytes.toString(charset))
    }

    /** Headlines from RSS or Atom. */
    fun parse(xml: String): List<String> {
        if (!Regex("<(rss|feed|rdf:RDF)[\\s>]", RegexOption.IGNORE_CASE).containsMatchIn(xml)) throw Trouble("That address is not an RSS or Atom feed")
        return item.findAll(xml).take(20).mapNotNull { title.find(it.value)?.groupValues?.get(1)?.let(::plain) }.filter(String::isNotEmpty).toList()
    }

    private fun plain(raw: String): String {
        // A title can hold escaped markup: decode it, drop the tags, then decode what they held.
        val text = cdata.find(raw)?.groupValues?.get(1) ?: decode(raw)
        return decode(text.replace(Regex("<[^>]+>"), "")).replace(Regex("\\s+"), " ").trim()
    }

    private fun decode(s: String) = entity.replace(s) { m ->
        val e = m.groupValues[1]
        val code = when {
            e.startsWith("#x", true) -> e.drop(2).toIntOrNull(16)
            e.startsWith("#") -> e.drop(1).toIntOrNull()
            else -> return@replace named[e] ?: m.value
        }
        if (code != null && Character.isValidCodePoint(code)) String(Character.toChars(code)) else ""
    }
}
