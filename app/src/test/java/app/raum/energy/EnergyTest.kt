package app.raum.energy

import app.raum.diagnostics.EventLog
import app.raum.i18n.Strings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class EnergyTest {
    private val today = LocalDate.of(2026, 12, 9)

    @Test fun `wallbox reply parses the documented example`() {
        val json = """{"ok":true,"action":"status","time":"10:41","wallbox":{"online":true,"problem":false,"status":"Finishing","pluggedIn":true,"charging":false,
            "powerKw":0,"sessionKwh":0.2,"totalPlugKwh":0.2,"sessionDurationMin":2},"tesla":{"online":false,"liveSoc":null,"startSoc":50,"estimatedSoc":50,
            "socSource":"Manuell","socUpdatedAt":"10:28","chargeLimit":100},"automation":{"inCheapWindow":true,"cheapWindow":"09:00–17:00","manualOverride":false,
            "pausedByTariff":false},"serviceCalled":null,"message":"x"}"""
        val r = EnergyJson.decodeFromString(WallboxReply.serializer(), json)
        assertTrue(r.wallbox.pluggedIn)
        assertEquals(50.0, r.tesla.soc!!, 0.0)
        assertTrue(r.tesla.socEstimated)
        assertEquals(9 until 17, r.automation.cheapHours)
    }

    @Test fun `display value from the workflow wins over the old fields`() {
        val json = """{"ok":true,"wallbox":{"charging":true,"powerKw":11.1,"totalPlugKwh":1.5,"energyEstimated":true},
            "tesla":{"liveSoc":71,"startSoc":50,"estimatedSoc":53,"socSource":"Tesla Fleet","soc":73,"socEstimated":true,"socReportedAt":"12:50","socReportedBy":"Tesla Fleet"}}"""
        val r = EnergyJson.decodeFromString(WallboxReply.serializer(), json)
        assertEquals(73.0, r.tesla.soc!!, 0.0)
        assertTrue(r.tesla.socEstimated)
        assertTrue(r.tesla.fromCar)
        assertTrue(r.wallbox.energyEstimated)
        // ältere Antwort ohne die neuen Felder
        val old = EnergyJson.decodeFromString(WallboxReply.serializer(), """{"tesla":{"liveSoc":null,"estimatedSoc":50,"socSource":"Manuell"}}""")
        assertEquals(50.0, old.tesla.soc!!, 0.0)
        assertTrue(old.tesla.socEstimated)
        assertFalse(old.tesla.fromCar)
    }

    @Test fun `charge target follows the automation, manual charging goes to the car's limit`() {
        fun reply(auto: String, limit: Int = 100) = EnergyJson.decodeFromString(
            WallboxReply.serializer(), """{"ok":true,"tesla":{"chargeLimit":$limit},"automation":$auto}""",
        )
        val daily = reply("""{"targetSoc":80,"targetReason":"Alltag","manualOverride":false}""")
        assertEquals(80, daily.chargeTarget)
        assertEquals("Alltag", daily.chargeTargetReason)
        val sunny = reply("""{"targetSoc":100,"targetReason":"Optimale Sonne (~85 kWh)"}""")
        assertEquals(100, sunny.chargeTarget)
        assertEquals("Optimale Sonne", sunny.chargeTargetReason)
        // Sofortladen pausiert das Tagesziel bis das Auto voll ist
        val manual = reply("""{"targetSoc":80,"targetReason":"Alltag","manualOverride":true}""", limit = 90)
        assertEquals(90, manual.chargeTarget)
        assertNull(manual.chargeTargetReason)
        // Nie über das Ladelimit im Auto; ältere Antworten ohne Ziel: das Ladelimit
        assertEquals(70, reply("""{"targetSoc":100}""", limit = 70).chargeTarget)
        assertEquals(100, reply("""{}""").chargeTarget)
    }

    @Test fun `cheap window falls back to 9 to 17`() {
        assertEquals(9 until 17, ChargeAutomation(cheapWindow = "").cheapHours)
        assertEquals(22 until 24, ChargeAutomation.parseWindow("22:00-24:00"))
        assertNull(ChargeAutomation.parseWindow("17:00–09:00"))
    }

    @Test fun `local endpoint parsing`() {
        assertEquals(LocalEndpoint("192.168.1.196", 5678, "/webhook/wallbox-steuerung"), LocalEndpoint.parse("http://192.168.1.196:5678/webhook/wallbox-steuerung"))
        assertEquals(LocalEndpoint("192.168.1.196", 8787, "/api/dashboard"), LocalEndpoint.parse("192.168.1.196:8787/api/dashboard"))
        assertNull(LocalEndpoint.parse("https://example.com/x"))
    }

    @Test fun `today splits cheap and normal rate and compares with yesterday`() {
        val hourly = (0 until 24).map { h -> MeterHour("2026-12-08T%02d:00:00+01:00".format(h), 0.5) } +
            (0 until 10).map { h -> MeterHour("2026-12-09T%02d:00:00+01:00".format(h), 0.1) }
        val r = MeterReply(MeterSummary(lastMeasurementLocal = "2026-12-09T09:45:00+01:00"),
            daily = listOf(MeterDay("2026-12-08", 12.0), MeterDay("2026-12-09", 1.0)), hourly = hourly)
        val s = MeterMath.series(EnergyRange.TODAY, r, today, 9 until 17)
        assertEquals(24, s.bars.size)
        assertEquals(1.0, s.total, 1e-9)
        assertEquals(0.1, s.cheapKwh!!, 1e-9)
        assertEquals(0.9, s.normalKwh!!, 1e-9)
        assertEquals(12.0, s.previousTotal!!, 1e-9)
        assertNull(s.bars[12].value)
        assertEquals(0.5, s.bars[12].ghost!!, 1e-9)
        assertTrue(s.bars[9].cheap)
        assertEquals(9, s.lastMeasurement!!.hour)
    }

    @Test fun `week leaves today out of average and extremes`() {
        val days = (0..6).map { MeterDay(today.minusDays(6L - it).toString(), listOf(5.0, 7.0, 14.0, 10.0, 8.0, 9.0, 1.0)[it]) }
        val s = MeterMath.series(EnergyRange.WEEK, MeterReply(daily = days), today, 9 until 17)
        assertEquals(54.0, s.total, 1e-9)
        assertEquals(53.0 / 6, s.averagePerDay!!, 1e-9)
        assertEquals(14.0, s.maxDay!!.second, 1e-9)
        assertEquals(5.0, s.minDay!!.second, 1e-9)
        assertTrue(s.bars.last().partial)
    }

    @Test fun `year sums months and the previous year`() {
        val days = listOf(MeterDay("2025-03-01", 100.0), MeterDay("2025-12-31", 20.0), MeterDay("2026-03-01", 200.0), MeterDay("2026-03-02", 50.0), MeterDay("2026-12-09", 5.0))
        val s = MeterMath.series(EnergyRange.YEAR, MeterReply(daily = days), today, 9 until 17)
        assertEquals(12, s.bars.size)
        assertEquals(250.0, s.bars[2].value!!, 1e-9)
        assertEquals(100.0, s.bars[2].ghost!!, 1e-9)
        assertEquals(255.0, s.total, 1e-9)
        assertEquals(120.0, s.previousTotal!!, 1e-9)
        assertEquals(3, s.maxMonth!!.first)
        assertEquals(LocalDate.of(2025, 1, 1) to today, MeterMath.query(EnergyRange.YEAR, today))
    }

    @Test fun `navigation home and solar live values parse`() {
        val json = """{"ok":true,"tesla":{"soc":64,"navigation":{"headingHome":true,"etaTime":"18:42","etaIso":"x","etaMinutes":12,"distanceKm":9.4}},
            "automation":{"solarForecastDate":"2026-12-19","solarForecastPvKwh":8,"solarForecastCloudPct":100,
            "gutLive":{"station":"GUT","fresh":true,"radiationWm2":612,"estPvKw":2.8,"measuredAt":"2026-12-18 12:50","todayPeakWm2":327,"overrideActive":null}}}"""
        val r = EnergyJson.decodeFromString(WallboxReply.serializer(), json)
        assertTrue(r.tesla.navigation.active)
        assertEquals(12.0, r.tesla.navigation.etaMinutes!!, 0.0)
        assertEquals(2.8, r.automation.solarLive.estPvKw!!, 0.0)
        assertEquals(8.0, r.automation.solarForecastPvKwh!!, 0.0)
        // Ohne Ziel „Zuhause“ kein Heimweg
        val away = EnergyJson.decodeFromString(WallboxReply.serializer(), """{"tesla":{"navigation":{"headingHome":false,"etaTime":null}}}""")
        assertFalse(away.tesla.navigation.active)
    }

    @Test fun `solar today splits used and grid per quarter hour`() {
        val q = listOf(
            SolarQuarter("2026-12-09T09:00:00+01:00", 1.0, 0.8), SolarQuarter("2026-12-09T09:15:00+01:00", 2.0, 2.5),
            SolarQuarter("2026-12-09T12:45:00+01:00", 3.5, 3.0), SolarQuarter("2026-12-08T15:30:00+01:00", 0.5, 0.5),
        )
        val r = SolarReply(SolarSummary("2026-12-09T13:00:00+01:00"), listOf(SolarDay("2026-12-09", 10.0, 8.0, 3.5)), quarterHourly = q)
        val s = SolarMath.series(SolarRange.TODAY, r, today)
        assertEquals(8, s.firstHour)
        assertEquals((17 - 8) * 4, s.bars.size)
        val nine = s.bars[4]
        assertEquals(0.8, nine.used!!, 1e-9); assertEquals(0.2, nine.surplus!!, 1e-9)
        // Mehr verbraucht als erzeugt: alles im Haus, nichts ins Netz
        assertEquals(2.0, s.bars[5].used!!, 1e-9); assertEquals(0.0, s.bars[5].surplus!!, 1e-9)
        assertNull(s.bars[0].used)
        assertEquals(10.0, s.generationKwh, 1e-9)
        assertEquals(80.0, s.selfPct!!, 1e-9)
        assertEquals(3.5, s.peak!!.second, 1e-9)
        assertEquals(12, s.peak!!.first.hour)
    }

    @Test fun `solar month and year`() {
        val days = listOf(SolarDay("2025-12-02", 30.0, 25.0), SolarDay("2026-12-01", 22.0, 21.0), SolarDay("2026-12-02", 23.5, 23.0), SolarDay("2026-11-30", 5.0, 5.0))
        val r = SolarReply(daily = days)
        val m = SolarMath.series(SolarRange.MONTH, r, today)
        assertEquals(31, m.bars.size)
        assertEquals(45.5, m.generationKwh, 1e-9)
        assertEquals(LocalDate.of(2026, 12, 2), m.bestDay!!.first)
        assertNull(m.bars[8].used)
        val y = SolarMath.series(SolarRange.YEAR, r, today)
        assertEquals(50.5, y.generationKwh, 1e-9)
        assertEquals(45.5, y.bars[11].used!! + y.bars[11].surplus!!, 1e-9)
        assertEquals(30.0, y.bars[11].ghost!!, 1e-9)
        assertEquals(30.0, y.previousTotal!!, 1e-9)
        assertEquals(LocalDate.of(2026, 12, 1) to today, SolarMath.query(SolarRange.MONTH, today))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `wallbox history and solar come from the same collector`() = runTest {
        val seen = mutableListOf<String>()
        val transport = object : EnergyTransport {
            override suspend fun get(endpoint: LocalEndpoint, query: String, timeoutMs: Int, maxBytes: Int): String {
                seen += endpoint.path + query
                return if (endpoint.path.endsWith("/solar")) """{"daily":[]}""" else """{"daily":[]}"""
            }
            override suspend fun post(endpoint: LocalEndpoint, path: String, headers: Map<String, String>): Int = 202
        }
        val service = EnergyService(FakeSettings(w = "", m = "http://192.168.1.196:8787/api/dashboard"), transport, EventLog(), strings)
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        service.start(scope)
        scope.testScheduler.runCurrent()
        service.ensureCarMeter(EnergyRange.MONTH)
        service.ensureSolar(SolarRange.TODAY)
        scope.testScheduler.runCurrent()
        assertTrue(seen.any { it.startsWith("/api/wallbox?start=") })
        assertTrue(seen.any { it.startsWith("/api/solar?start=") })
        assertTrue(service.state.value.carMeter.containsKey(EnergyRange.MONTH))
        assertTrue(service.state.value.solar.containsKey(SolarRange.TODAY))
        // Frisch geladen: keine zweite Abfrage
        val n = seen.size
        service.ensureSolar(SolarRange.TODAY); scope.testScheduler.runCurrent()
        assertEquals(n, seen.size)
        scope.cancelChildrenForTest()
    }

    @Test fun `charging statistics merge hours into sessions and split by tariff`() {
        fun h(ts: String, kwh: Double) = MeterHour("$ts:00:00+01:00", kwh)
        val wallbox = MeterReply(
            summary = MeterSummary(lastMeasurementLocal = "2026-12-09T16:15:00+01:00"),
            daily = listOf(MeterDay("2025-12-05", 40.0), MeterDay("2025-11-02", 10.0)),
            hourly = listOf(
                // Ladung 1: 08–11 Uhr, eine Stunde vor dem Spartarif
                h("2026-12-05T08", 5.0), h("2026-12-05T09", 11.0), h("2026-12-05T10", 6.0),
                // Rauschen, keine Ladung
                h("2026-12-05T16", 0.02),
                // Ladung 2: 23–01 Uhr über Mitternacht
                h("2026-12-07T23", 4.0), h("2026-12-08T00", 11.0),
                // zu klein für eine Ladung, zählt aber zur Energie
                h("2026-12-09T13", 0.4),
                // ausserhalb der 30 Tage
                h("2026-11-01T12", 9.0),
            ),
        )
        val solar = SolarReply(hourly = listOf(SolarHour("2026-12-05T09:00:00+01:00", 3.0), SolarHour("2026-12-05T10:00:00+01:00", 8.0)))
        val s = ChargeMath.stats(ChargeStatsRange.MONTH, wallbox, solar, today, 9 until 17)
        assertEquals(37.4, s.totalKwh, 1e-9)
        assertEquals(17.4, s.cheapKwh, 1e-9)
        assertEquals(2, s.sessions.size)
        assertEquals(22.0, s.sessions[0].kwh, 1e-9)
        assertEquals(17.0 / 22.0, s.sessions[0].cheapShare, 1e-9)
        assertEquals(LocalDate.of(2026, 12, 8), s.sessions[1].end.toLocalDate())
        // Sonne: höchstens 3 kWh um 9 und 6 kWh um 10 Uhr
        assertEquals(9.0, s.solarMaxKwh!!, 1e-9)
        assertEquals(30, s.bars.size)
        val dec5 = s.bars[(LocalDate.of(2026, 12, 5).toEpochDay() - s.start.toEpochDay()).toInt()]
        assertEquals(17.0, dec5.cheap!!, 1e-9); assertEquals(5.0, dec5.normal!!, 1e-9)
        assertTrue(s.bars.last().partial)
        assertEquals(9, s.busiestHours)
        assertEquals(17.4 * (ChargeMath.NORMAL_RP - ChargeMath.CHEAP_RP) / 100, s.savingsChf, 1e-9)

        val y = ChargeMath.stats(ChargeStatsRange.YEAR, wallbox, null, today, 9 until 17)
        assertEquals(46.4, y.totalKwh, 1e-9)
        assertEquals(40.0, y.bars[11].ghost!!, 1e-9)
        assertEquals(50.0, y.previousTotal!!, 1e-9)
        assertNull(y.solarMaxKwh)
        assertEquals(LocalDate.of(2025, 1, 1) to today, ChargeMath.query(ChargeStatsRange.YEAR, today))
    }

    private class FakeSettings(w: String = "http://192.168.1.196:5678/webhook/wallbox-steuerung", m: String = "") : EnergySettings {
        override val wallboxUrl = MutableStateFlow(w)
        override val meterUrl = MutableStateFlow(m)
        override val carName: StateFlow<String> = MutableStateFlow("Tessi")
        override fun setWallboxUrl(url: String) { wallboxUrl.value = url }
        override fun setMeterUrl(url: String) { meterUrl.value = url }
        override fun setCarName(name: String) = Unit
        override fun clearAll() { wallboxUrl.value = ""; meterUrl.value = "" }
    }

    private class FakeTransport : EnergyTransport {
        val queries = mutableListOf<String>()
        var charging = false
        var startTimesOut = false
        /** Wallbox schaltet erst nach so vielen Statusabfragen um (wie in echt ein paar Sekunden) */
        var switchAfterPolls = 0
        private var countdown = -1
        override suspend fun get(endpoint: LocalEndpoint, query: String, timeoutMs: Int, maxBytes: Int): String {
            queries += query
            if ("action=status" in query && countdown > 0 && --countdown == 0) charging = true
            if ("action=start" in query) {
                if (switchAfterPolls > 0) { countdown = switchAfterPolls; return reply() }
                charging = true; if (startTimesOut) throw java.net.SocketTimeoutException("Read timed out")
            }
            if ("action=stop" in query) charging = false
            return reply()
        }
        private fun reply(): String {
            return """{"ok":true,"wallbox":{"online":true,"pluggedIn":true,"charging":$charging,"powerKw":${if (charging) 11.0 else 0.0}},"tesla":{"estimatedSoc":60}}"""
        }
        override suspend fun post(endpoint: LocalEndpoint, path: String, headers: Map<String, String>): Int = 202
    }

    private val strings = object : Strings {
        override fun get(id: Int, vararg args: Any) = "s"
        override fun plural(id: Int, count: Int, vararg args: Any) = "p"
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `commands are sent silently and update the state`() = runTest {
        val transport = FakeTransport()
        val service = EnergyService(FakeSettings(), transport, EventLog(), strings)
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        service.start(scope)
        scope.testScheduler.runCurrent()
        assertTrue(transport.queries.first().contains("action=status&notify=false"))
        assertFalse(service.state.value.wallbox!!.wallbox.charging)

        service.command(ChargeAction.START)
        scope.testScheduler.advanceTimeBy(100)
        scope.testScheduler.runCurrent()
        assertTrue(transport.queries.any { it == "?action=start&notify=false" })
        assertTrue(service.state.value.wallbox!!.wallbox.charging)
        assertNull(service.state.value.busy)

        // Start ohne Antwort, Wallbox lädt aber: kein Fehler
        service.command(ChargeAction.STOP)
        scope.testScheduler.advanceTimeBy(5_000); scope.testScheduler.runCurrent()
        transport.startTimesOut = true
        service.command(ChargeAction.START)
        scope.testScheduler.advanceTimeBy(EnergyService.VERIFY_DELAY_MS + 100); scope.testScheduler.runCurrent()
        assertTrue(service.state.value.wallbox!!.wallbox.charging)
        assertNull(service.state.value.failed)
        assertNull(service.state.value.busy)
        scope.testScheduler.advanceTimeBy(5_000); scope.testScheduler.runCurrent()

        // Wallbox braucht zwei Nachfragen, bis sie lädt: so lange bleibt der Knopf gesperrt
        service.command(ChargeAction.STOP)
        scope.testScheduler.advanceTimeBy(5_000); scope.testScheduler.runCurrent()
        transport.startTimesOut = false
        transport.switchAfterPolls = 2
        service.command(ChargeAction.START)
        scope.testScheduler.advanceTimeBy(100); scope.testScheduler.runCurrent()
        assertEquals(ChargeAction.START, service.state.value.busy)
        assertFalse(service.state.value.wallbox!!.wallbox.charging)
        scope.testScheduler.advanceTimeBy(EnergyService.SWITCH_POLL_MS * 2 + 100); scope.testScheduler.runCurrent()
        assertTrue(service.state.value.wallbox!!.wallbox.charging)
        assertNull(service.state.value.busy)
        assertNull(service.state.value.failed)

        service.command(ChargeAction.SET_SOC, 140)
        scope.testScheduler.advanceTimeBy(100)
        scope.testScheduler.runCurrent()
        assertTrue(transport.queries.any { it == "?action=set_soc&notify=false&soc=100" })
        scope.cancelChildrenForTest()
    }
}

private fun TestScope.cancelChildrenForTest() = coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
