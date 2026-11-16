package app.raum.platform.network

import app.raum.matter.chip.ChipMatterController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkSignalsTest {

    @Test
    fun `clock behind the last seen time is not trusted until NTP`() {
        val lastGood = 1_794_827_000_000L // 16.11.2026
        val bootClock = lastGood - 19L * 24 * 3600 * 1000 // Panel ohne Uhrenbatterie startet in der Vergangenheit
        assertFalse(ClockCheck.trusted(bootClock, lastGood, networkTimeKnown = false))
        assertTrue(ClockCheck.trusted(bootClock, lastGood, networkTimeKnown = true))
        assertTrue("kurz vor der gespeicherten Zeit ist ok", ClockCheck.trusted(lastGood - 60_000, lastGood, false))
        assertTrue("erster Start: nichts gespeichert", ClockCheck.trusted(bootClock, 0, false))
    }

    @Test
    fun `cloud retry delays back off from 15 s to the poll interval`() {
        val poll = 10 * 60_000L
        assertEquals(poll, retryDelayMs(0, false, poll))
        assertEquals(15_000L, retryDelayMs(1, false, poll))
        assertEquals(30_000L, retryDelayMs(2, false, poll))
        assertEquals(poll, retryDelayMs(50, false, poll))
        assertEquals(20_000L, retryDelayMs(3, false, 20_000L))
        assertEquals(30 * 60_000L, retryDelayMs(1, true, poll))
    }

    @Test
    fun `matter reconnects quickly first, then every minute`() {
        assertEquals(listOf(10_000L, 20_000L, 40_000L, 60_000L, 60_000L), (0..4).map { ChipMatterController.retryConnectMs(it) })
    }
}
