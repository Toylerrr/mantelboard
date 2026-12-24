package org.mantelboard

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mantelboard.data.Ics
import org.mantelboard.data.Trouble
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone

class IcsTest {
    private val toronto = ZoneId.of("America/Toronto")
    private val device = TimeZone.getDefault()

    @After fun restore() = TimeZone.setDefault(device)

    private fun read(events: String, zones: String = "", from: String = "2026-12-01", to: String = "2027-01-31", zone: ZoneId = toronto) =
        Ics.parse("BEGIN:VCALENDAR\r\nVERSION:2.0\r\n$zones${events.trimIndent().replace("\n", "\r\n")}\r\nEND:VCALENDAR\r\n", LocalDate.parse(from), LocalDate.parse(to), zone)
            .sortedBy { it.start }

    /** Every case must give the same answer wherever the device thinks it is. */
    private fun everywhere(check: () -> Unit) = listOf("UTC", "America/Toronto", "Asia/Tokyo", "Pacific/Auckland").forEach {
        TimeZone.setDefault(TimeZone.getTimeZone(it))
        check()
    }

    @Test fun `utc times land on the local day`() = everywhere {
        val e = read("""
            BEGIN:VEVENT
            UID:1
            SUMMARY:Late call
            DTSTART:20261225T033000Z
            DTEND:20261225T043000Z
            END:VEVENT""").single()
        assertEquals("2026-12-24T22:30-05:00[America/Toronto]", e.start.atZone(toronto).toString())
        assertEquals(LocalDate.parse("2026-12-24"), e.firstDay)
    }

    @Test fun `an all day event ends the day before its end date`() = everywhere {
        val (one, three) = read("""
            BEGIN:VEVENT
            UID:1
            SUMMARY:Holiday
            DTSTART;VALUE=DATE:20261225
            END:VEVENT
            BEGIN:VEVENT
            UID:2
            SUMMARY:Trip
            DTSTART;VALUE=DATE:20261227
            DTEND;VALUE=DATE:20261230
            END:VEVENT""")
        assertEquals(LocalDate.parse("2026-12-25") to LocalDate.parse("2026-12-25"), one.firstDay to one.lastDay)
        assertEquals(LocalDate.parse("2026-12-27") to LocalDate.parse("2026-12-29"), three.firstDay to three.lastDay)
    }

    @Test fun `floating times are local to the board`() = everywhere {
        val e = read("""
            BEGIN:VEVENT
            UID:1
            SUMMARY:Gym
            DTSTART:20261224T070000
            DTEND:20261224T080000
            END:VEVENT""").single()
        assertEquals("07:00", e.start.atZone(toronto).toLocalTime().toString())
    }

    @Test fun `a weekly event keeps its wall time when the clocks change`() = everywhere {
        val all = read("""
            BEGIN:VEVENT
            UID:1
            SUMMARY:Choir
            DTSTART;TZID=America/Toronto:20261001T190000
            DTEND;TZID=America/Toronto:20261001T200000
            RRULE:FREQ=WEEKLY;BYDAY=TH
            END:VEVENT""", from = "2026-10-20", to = "2026-11-10")
        assertEquals(listOf("2026-10-22", "2026-10-29", "2026-11-05"), all.map { "${it.firstDay}" })
        assertEquals(setOf("19:00"), all.map { it.start.atZone(toronto).toLocalTime().toString() }.toSet())
    }

    @Test fun `skipped moved and cancelled repeats are respected`() = everywhere {
        val all = read("""
            BEGIN:VEVENT
            UID:1
            SUMMARY:Standup
            DTSTART;TZID=America/Toronto:20261201T090000
            DTEND;TZID=America/Toronto:20261201T091500
            RRULE:FREQ=DAILY;COUNT=5
            EXDATE;TZID=America/Toronto:20261202T090000
            END:VEVENT
            BEGIN:VEVENT
            UID:1
            RECURRENCE-ID;TZID=America/Toronto:20261203T090000
            SUMMARY:Standup (moved)
            DTSTART;TZID=America/Toronto:20261203T140000
            DTEND;TZID=America/Toronto:20261203T141500
            END:VEVENT
            BEGIN:VEVENT
            UID:1
            RECURRENCE-ID;TZID=America/Toronto:20261204T090000
            STATUS:CANCELLED
            SUMMARY:Standup
            DTSTART;TZID=America/Toronto:20261204T090000
            END:VEVENT""")
        assertEquals(listOf("01 09:00 Standup", "03 14:00 Standup (moved)", "05 09:00 Standup"),
            all.map { "%02d %s %s".format(it.firstDay.dayOfMonth, it.start.atZone(toronto).toLocalTime(), it.title) })
    }

    @Test fun `outlook zone names use the rules in the file`() = everywhere {
        val zone = """
            BEGIN:VTIMEZONE
            TZID:Eastern Standard Time
            BEGIN:STANDARD
            DTSTART:16010101T020000
            TZOFFSETFROM:-0400
            TZOFFSETTO:-0500
            RRULE:FREQ=YEARLY;INTERVAL=1;BYDAY=1SU;BYMONTH=11
            END:STANDARD
            BEGIN:DAYLIGHT
            DTSTART:16010101T020000
            TZOFFSETFROM:-0500
            TZOFFSETTO:-0400
            RRULE:FREQ=YEARLY;INTERVAL=1;BYDAY=2SU;BYMONTH=3
            END:DAYLIGHT
            END:VTIMEZONE
            """.trimIndent().replace("\n", "\r\n") + "\r\n"
        val all = read("""
            BEGIN:VEVENT
            UID:1
            SUMMARY:Review
            DTSTART;TZID=Eastern Standard Time:20261020T100000
            DTEND;TZID=Eastern Standard Time:20261020T110000
            RRULE:FREQ=WEEKLY;COUNT=4
            END:VEVENT""", zone, from = "2026-10-01")
        assertEquals(4, all.size)
        assertEquals(setOf("10:00"), all.map { it.start.atZone(toronto).toLocalTime().toString() }.toSet())
    }

    @Test fun `a yearly birthday from long ago still shows`() = everywhere {
        val e = read("""
            BEGIN:VEVENT
            UID:1
            SUMMARY:Birthday
            DTSTART;VALUE=DATE:19800103
            DTEND;VALUE=DATE:19800104
            RRULE:FREQ=YEARLY
            END:VEVENT""").single()
        assertEquals(LocalDate.parse("2027-01-03") to LocalDate.parse("2027-01-03"), e.firstDay to e.lastDay)
    }

    @Test fun `a web page is not a calendar`() {
        assertThrows(Trouble::class.java) { Ics.parse("<html>Sign in</html>", LocalDate.MIN, LocalDate.MAX, toronto) }
    }
}
