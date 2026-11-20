package app.raum.ui.calendar

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.raum.calendar.CalEvent
import app.raum.calendar.CalPerson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class LaneLayoutTest {
    private val zone = ZoneId.of("Europe/Zurich")
    private val day = LocalDate.of(2026, 11, 20)
    private fun at(h: Int, m: Int = 0, d: LocalDate = day): Instant = ZonedDateTime.of(d.atTime(h, m), zone).toInstant()
    private fun ev(key: String, s: Instant, e: Instant, cal: String = "c") = CalEvent(key, cal, key, s, e, false, null, null, null, null)

    /** 06–24 Uhr auf 1000 dp, Wunschbreite fest */
    private fun place(width: Dp) = { e: CalEvent ->
        val h = e.start.atZone(zone).let { it.hour + it.minute / 60f }
        ((h - 6f) / 18f * 1000f).dp to width
    }

    @Test
    fun `second event gets its own row instead of disappearing`() {
        // wie auf dem Tablet: 16:30 mit langem Titel, 18:00 direkt danach
        val a = ev("Friseur", at(16, 30), at(17))
        val b = ev("Geburtstag", at(18), at(19))
        val rows = layoutLanes(listOf(null), listOf(a, b), maxRows = 4, right = 1000.dp, personOf = { null }, place = place(280.dp))
        assertEquals(2, rows.size)
        assertTrue(rows[0].first)
        assertFalse(rows[1].first)
        assertEquals(listOf("Friseur", "Geburtstag"), rows.flatMap { r -> r.items.map { it.first.key } })
    }

    @Test
    fun `events reuse a row when there is room and shrink when rows run out`() {
        val anna = CalPerson("a", "Anna", 0)
        val evs = listOf(ev("1", at(8), at(9)), ev("2", at(12), at(13)), ev("3", at(12, 30), at(13)), ev("4", at(13), at(14)))
        val rows = layoutLanes(listOf(anna), evs, maxRows = 2, right = 1000.dp, personOf = { "a" }, place = place(150.dp))
        assertEquals(2, rows.size)
        // 1 und 2 passen nebeneinander, 3 bekommt Zeile 2, 4 wird in die freiere Zeile geschoben
        assertEquals(listOf("1", "2", "4"), rows[0].items.map { it.first.key })
        assertEquals(listOf("3"), rows[1].items.map { it.first.key })
        assertTrue(rows.all { r -> r.items.zipWithNext().all { (x, y) -> x.second + x.third <= y.second } })
    }

    @Test
    fun `multi day timed events count as all day after their first day`() {
        val trip = ev("Polen", at(6, d = day.plusDays(4)), at(20, d = day.plusDays(6)))
        assertFalse(trip.spansInto(day.plusDays(4), zone))
        assertTrue(trip.spansInto(day.plusDays(5), zone))
        assertTrue(trip.spansInto(day.plusDays(6), zone))
    }
}
