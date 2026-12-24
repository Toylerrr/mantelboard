package org.mantelboard.data

import biweekly.Biweekly
import biweekly.ICalendar
import biweekly.component.VEvent
import biweekly.property.DateOrDateTimeProperty
import biweekly.util.ICalDate
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.TimeZone

data class Event(
    val title: String,
    val start: Instant,
    val end: Instant,
    val allDay: Boolean,
    val firstDay: LocalDate,
    val lastDay: LocalDate,
)

/** Reads ICS text. Read only: nothing is ever written back to a calendar. */
object Ics {
    private const val MAX_REPEATS = 50_000

    /** Every event that touches the days from..to, with repeats expanded. */
    fun parse(text: String, from: LocalDate, to: LocalDate, zone: ZoneId): List<Event> {
        // Real feeds sometimes start with a byte order mark or blank lines.
        val clean = text.trimStart('\uFEFF', '\r', '\n', ' ')
        if (!clean.startsWith("BEGIN:VCALENDAR", ignoreCase = true)) throw Trouble("That is not an ICS calendar")
        return Biweekly.parse(clean).all().flatMap { Reader(it, from, to, zone).read() }
    }

    private class Reader(val calendar: ICalendar, val from: LocalDate, val to: LocalDate, val zone: ZoneId) {
        val out = mutableListOf<Event>()
        val windowEnd: Instant = to.plusDays(1).atStartOfDay(zone).toInstant()

        fun read(): List<Event> {
            val (changed, masters) = calendar.events.filter { it.dateStart?.value != null }.partition { it.recurrenceId?.value != null }
            val changesByUid = changed.groupBy { it.uid?.value }
            for (event in masters) {
                val changes = event.uid?.value?.let { changesByUid[it] }.orEmpty()
                runCatching { expand(event, changes) } // One malformed event must not hide the rest.
            }
            changed.filterNot(::cancelled).forEach { event -> runCatching { add(event, event.dateStart.value) } }
            return out
        }

        fun cancelled(event: VEvent) = event.status?.isCancelled == true

        fun expand(event: VEvent, changes: List<VEvent>) {
            if (cancelled(event)) return
            val start = event.dateStart.value
            if (event.recurrenceRule == null && event.recurrenceDates.isEmpty()) return add(event, start)
            // A changed occurrence is listed as its own event, so skip its original slot.
            val moved = changes.map { key(it.recurrenceId.value) }.toSet()
            val repeats = event.getDateIterator(timeZoneOf(event.dateStart))
            var steps = 0
            while (repeats.hasNext() && steps++ < MAX_REPEATS) {
                val next = ICalDate(repeats.next(), start.hasTime())
                if (next.toInstant() >= windowEnd && next.time > start.time) break
                if (key(next) !in moved) add(event, next)
            }
        }

        /** All-day dates compare by day, and timed ones by instant. */
        fun key(date: ICalDate): Any = if (date.hasTime()) date.time else localDay(date)

        fun timeZoneOf(property: DateOrDateTimeProperty): TimeZone {
            val info = calendar.timezoneInfo
            // biweekly reads all-day and floating dates in the device's zone.
            if (!property.value.hasTime() || info.isFloating(property)) return TimeZone.getDefault()
            return info.getTimezone(property)?.timeZone ?: TimeZone.getTimeZone("UTC")
        }

        fun localDay(date: Date): LocalDate = date.toInstant().atZone(ZoneId.systemDefault()).toLocalDate()

        /** Moves floating times from the device's zone to the board's zone. */
        fun instantOf(date: ICalDate, property: DateOrDateTimeProperty): Instant {
            val instant = Instant.ofEpochMilli(date.time)
            return if (calendar.timezoneInfo.isFloating(property)) instant.atZone(ZoneId.systemDefault()).toLocalDateTime().atZone(zone).toInstant() else instant
        }

        fun add(event: VEvent, at: ICalDate) {
            val title = event.summary?.value?.trim()?.ifEmpty { null } ?: "Busy"
            val original = event.dateStart.value
            val originalEnd: Date? = event.dateEnd?.value ?: event.duration?.value?.add(original)
            val found = if (!original.hasTime()) {
                val first = localDay(at)
                val days = originalEnd?.let { ChronoUnit.DAYS.between(localDay(original), localDay(it)) } ?: 1
                allDay(title, first, first.plusDays(maxOf(0, days - 1)), zone)
            } else {
                val start = instantOf(at, event.dateStart)
                timed(title, start, start.plusMillis(maxOf(0, (originalEnd?.time ?: original.time) - original.time)), zone)
            }
            if (found.lastDay >= from && found.firstDay <= to) out += found
        }
    }

    fun allDay(title: String, first: LocalDate, last: LocalDate, zone: ZoneId) =
        Event(title, first.atStartOfDay(zone).toInstant(), last.plusDays(1).atStartOfDay(zone).toInstant(), true, first, last)

    fun timed(title: String, start: Instant, end: Instant, zone: ZoneId): Event {
        val lastMoment = if (end > start) end.minusMillis(1) else start
        return Event(title, start, end, false, start.atZone(zone).toLocalDate(), lastMoment.atZone(zone).toLocalDate())
    }
}
