package app.raum.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class IcsTest {
    private val zurich = ZoneId.of("Europe/Zurich")
    private val from = LocalDate.of(2026, 11, 1).atStartOfDay(zurich).toInstant()
    private val to = LocalDate.of(2027, 1, 1).atStartOfDay(zurich).toInstant()

    private fun cal(vararg events: String, header: String = "") =
        "BEGIN:VCALENDAR\r\nVERSION:2.0\r\n$header" + events.joinToString("") { "BEGIN:VEVENT\r\n${it.trimIndent().replace("\n", "\r\n")}\r\nEND:VEVENT\r\n" } + "END:VCALENDAR\r\n"

    private fun parse(text: String) = Ics.parse(text, "c1", from, to, zurich)
    private fun local(e: CalEvent) = LocalDateTime.ofInstant(e.start, zurich)

    @Test
    fun `single event with tzid, folding and escapes`() {
        val r = parse(
            cal(
                """
                UID:a1
                SUMMARY:Zahnarzt\, Kontrolle
                DTSTART;TZID=Europe/Zurich:20261113T093000
                DTEND;TZID=Europe/Zurich:20261113T101500
                LOCATION:Praxis Dr. Muster\nHauptstr
                 asse 1
                BEGIN:VALARM
                TRIGGER:-PT15M
                SUMMARY:Alarm
                END:VALARM
                """,
                header = "X-WR-CALNAME:Familie\r\n",
            ),
        )
        assertEquals("Familie", r.name)
        val e = r.events.single()
        assertEquals("Zahnarzt, Kontrolle", e.title)
        assertEquals(LocalDateTime.of(2026, 11, 13, 9, 30), local(e))
        assertEquals(Duration.ofMinutes(45), Duration.between(e.start, e.end))
        assertEquals("Praxis Dr. Muster\nHauptstrasse 1", e.location)
    }

    @Test
    fun `utc, floating and all day`() {
        val r = parse(
            cal(
                "UID:u\nSUMMARY:UTC\nDTSTART:20261113T080000Z\nDURATION:PT1H30M",
                "UID:f\nSUMMARY:Floating\nDTSTART:20261114T100000",
                "UID:d\nSUMMARY:Skiferien\nDTSTART;VALUE=DATE:20261118\nDTEND;VALUE=DATE:20261123",
            ),
        )
        val byTitle = r.events.associateBy { it.title }
        assertEquals(LocalDateTime.of(2026, 11, 13, 9, 0), local(byTitle.getValue("UTC")))
        assertEquals(Duration.ofMinutes(90), Duration.between(byTitle.getValue("UTC").start, byTitle.getValue("UTC").end))
        assertEquals(LocalDateTime.of(2026, 11, 14, 10, 0), local(byTitle.getValue("Floating")))
        val ski = byTitle.getValue("Skiferien")
        assertTrue(ski.allDay)
        assertEquals(LocalDate.of(2026, 11, 18), ski.startDate)
        assertEquals(LocalDate.of(2026, 11, 23), ski.endDate)
    }

    @Test
    fun `weekly series with byday, exdate and moved instance`() {
        val r = parse(
            cal(
                """
                UID:fb
                SUMMARY:Fußball
                DTSTART;TZID=Europe/Zurich:20261002T150000
                DTEND;TZID=Europe/Zurich:20261002T163000
                RRULE:FREQ=WEEKLY;BYDAY=TU,FR;UNTIL=20261204T235959Z
                EXDATE;TZID=Europe/Zurich:20261110T150000
                """,
                """
                UID:fb
                RECURRENCE-ID;TZID=Europe/Zurich:20261113T150000
                SUMMARY:Fußball (Halle)
                DTSTART;TZID=Europe/Zurich:20261113T170000
                DTEND;TZID=Europe/Zurich:20261113T180000
                """,
            ),
        )
        val starts = r.events.map { local(it) }
        // November: Di 3, Fr 6, (Di 10 fällt aus), Fr 13 verschoben, Di 17, Fr 20, Di 24, Fr 27; Dezember: Di 1, Fr 4
        assertEquals(9, r.events.size)
        assertTrue(LocalDateTime.of(2026, 11, 10, 15, 0) !in starts)
        val moved = r.events.single { it.title == "Fußball (Halle)" }
        assertEquals(LocalDateTime.of(2026, 11, 13, 17, 0), local(moved))
        assertTrue(LocalDateTime.of(2026, 11, 13, 15, 0) !in starts)
        assertEquals(LocalDateTime.of(2026, 12, 4, 15, 0), starts.last())
        // Sommerzeit-Ende Ende Oktober: weiterhin 15:00 Ortszeit
        assertEquals(LocalDateTime.of(2026, 11, 3, 15, 0), starts.first())
    }

    @Test
    fun `monthly second monday, last friday and count`() {
        val r = parse(
            cal(
                "UID:m1\nSUMMARY:Elternrat\nDTSTART;TZID=Europe/Zurich:20260914T193000\nRRULE:FREQ=MONTHLY;BYDAY=2MO",
                "UID:m2\nSUMMARY:Monatsende\nDTSTART;TZID=Europe/Zurich:20261030T120000\nRRULE:FREQ=MONTHLY;BYDAY=-1FR;COUNT=2",
                "UID:m3\nSUMMARY:Letzter Werktag\nDTSTART;TZID=Europe/Zurich:20261030T080000\nRRULE:FREQ=MONTHLY;BYDAY=MO,TU,WE,TH,FR;BYSETPOS=-1",
            ),
        )
        val e = r.events.groupBy { it.title }
        assertEquals(listOf(LocalDate.of(2026, 11, 9), LocalDate.of(2026, 12, 14)), e.getValue("Elternrat").map { local(it).toLocalDate() })
        // COUNT=2: 30. Oktober (vor dem Fenster) und 27. November
        assertEquals(listOf(LocalDate.of(2026, 11, 27)), e.getValue("Monatsende").map { local(it).toLocalDate() })
        assertEquals(listOf(LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 31)), e.getValue("Letzter Werktag").map { local(it).toLocalDate() })
    }

    @Test
    fun `yearly birthday, daily interval and cancelled`() {
        val r = parse(
            cal(
                "UID:y\nSUMMARY:Geburtstag Mia\nDTSTART;VALUE=DATE:20151214\nDTEND;VALUE=DATE:20151215\nRRULE:FREQ=YEARLY",
                "UID:d\nSUMMARY:Gießen\nDTSTART;TZID=Europe/Zurich:20261125T070000\nRRULE:FREQ=DAILY;INTERVAL=3;COUNT=4",
                "UID:x\nSUMMARY:Abgesagt\nSTATUS:CANCELLED\nDTSTART:20261120T100000Z",
            ),
        )
        val e = r.events.groupBy { it.title }
        assertEquals(LocalDate.of(2026, 12, 14), e.getValue("Geburtstag Mia").single().startDate)
        assertEquals(listOf(25, 28), e.getValue("Gießen").map { local(it).dayOfMonth }.take(2))
        assertEquals(4, e.getValue("Gießen").size)
        assertNull(e["Abgesagt"])
    }

    @Test
    fun `windows and path time zones`() {
        assertEquals(ZoneId.of("Europe/Berlin"), Ics.zoneOf("W. Europe Standard Time"))
        assertEquals(ZoneId.of("Europe/Berlin"), Ics.zoneOf("/mozilla.org/20050126_1/Europe/Berlin"))
        assertNull(Ics.zoneOf("Nowhere Standard Time"))
        val r = parse(cal("UID:w\nSUMMARY:Outlook\nDTSTART;TZID=\"W. Europe Standard Time\":20261113T090000\nDTEND;TZID=\"W. Europe Standard Time\":20261113T100000"))
        assertEquals(LocalDateTime.of(2026, 11, 13, 9, 0), local(r.events.single()))
    }

    @Test
    fun `events outside the window are dropped`() {
        val r = parse(cal("UID:o\nSUMMARY:Alt\nDTSTART:20250101T100000Z\nDTEND:20250101T110000Z", "UID:p\nSUMMARY:Lang\nDTSTART;VALUE=DATE:20261028\nDTEND;VALUE=DATE:20261103"))
        assertEquals(listOf("Lang"), r.events.map { it.title })
    }
}
