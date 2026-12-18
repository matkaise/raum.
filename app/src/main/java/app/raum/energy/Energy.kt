package app.raum.energy

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime

/*
 * Energie: Wallbox mit Auto (n8n-Webhook im Heimnetz) und Stromverbrauch der Wohnung (NeoVac-Sammler im Heimnetz).
 * Beide Dienste liefern JSON über einfaches HTTP ohne Anmeldung – raum. spricht sie nur im lokalen Netz an.
 */

internal val EnergyJson = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true; explicitNulls = false }

// --- Wallbox ---------------------------------------------------------------------------------

@Serializable
data class WallboxReply(
    val ok: Boolean = false,
    val action: String? = null,
    val time: String? = null,
    val wallbox: WallboxInfo = WallboxInfo(),
    val tesla: CarInfo = CarInfo(),
    val automation: ChargeAutomation = ChargeAutomation(),
    val serviceCalled: String? = null,
    val message: String? = null,
) {
    /** Bis wohin geladen wird: beim Sofortladen bis zum Ladelimit im Auto, sonst bis zum Tagesziel der Automatik. */
    val chargeTarget: Int get() {
        val limit = tesla.chargeLimit.coerceIn(1, 100)
        if (automation.manualOverride) return limit
        return (automation.targetSoc ?: limit).coerceIn(1, limit)
    }

    /** Kurzer Grund für das Ziel („Alltag“, „Optimale Sonne“) ohne Klammerzusatz – beim Sofortladen keiner. */
    val chargeTargetReason: String? get() =
        if (automation.manualOverride) null
        else automation.targetReason?.substringBefore(" (")?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_TARGET_REASON }
}

private const val MAX_TARGET_REASON = 28

@Serializable
data class WallboxInfo(
    val online: Boolean = false,
    val problem: Boolean = false,
    /** OCPP-Zustand: Available, Preparing, Charging, SuspendedEV, SuspendedEVSE, Finishing, Faulted, Unavailable, Unknown */
    val status: String = "Unknown",
    val pluggedIn: Boolean = false,
    val charging: Boolean = false,
    val powerKw: Double = 0.0,
    val sessionKwh: Double = 0.0,
    val totalPlugKwh: Double = 0.0,
    val sessionDurationMin: Int = 0,
    /** true: kWh beim Laden aus Leistung × Zeit hochgerechnet (die Wallbox meldet sie erst am Ende) */
    val energyEstimated: Boolean = false,
    /** Nur der laufende bzw. letzte Ladevorgang (ohne frühere Läufe derselben Steck-Sitzung) */
    val runKwh: Double? = null,
    val runDurationMin: Int? = null,
    val runStartedAt: String? = null,
)

@Serializable
data class CarInfo(
    /** false in der Tiefgarage (kein Mobilfunk) */
    val online: Boolean = false,
    val liveSoc: Double? = null,
    val startSoc: Double? = null,
    val estimatedSoc: Double? = null,
    val socSource: String? = null,
    val socUpdatedAt: String? = null,
    val chargeLimit: Int = 100,
    /** Anzeigewert vom Ablauf: letzte Meldung des Autos + seither geladene Energie */
    @SerialName("soc") val displaySoc: Double? = null,
    @SerialName("socEstimated") val displayEstimated: Boolean? = null,
    /** Uhrzeit (HH:MM) und Quelle des Bezugswerts („Tesla Fleet“, „Manuell“, „Geschätzt nach Ladung“) */
    val socReportedAt: String? = null,
    val socReportedBy: String? = null,
    /** Navi im Auto: nur gesetzt, wenn das Ziel „Zuhause“ ist und das Auto unterwegs */
    val navigation: CarNavigation = CarNavigation(),
) {
    /** Akkustand für die Anzeige – bevorzugt der Wert des Ablaufs, ältere Antworten ohne ihn wie bisher. */
    val soc: Double? get() = displaySoc ?: liveSoc ?: estimatedSoc
    val socEstimated: Boolean get() = displayEstimated ?: (liveSoc == null && estimatedSoc != null)
    /** Bezugswert kam vom Auto selbst */
    val fromCar: Boolean get() = (socReportedBy ?: socSource) == "Tesla Fleet"
}

@Serializable
data class CarNavigation(
    val headingHome: Boolean = false,
    /** Ankunft „HH:MM“ */
    val etaTime: String? = null,
    val etaMinutes: Double? = null,
    val distanceKm: Double? = null,
) {
    val active: Boolean get() = headingHome && etaTime != null
}

/** Wetterstation Güttingen (MeteoSchweiz), alle 10 Min., auf das Dach umgerechnet */
@Serializable
data class SolarLive(
    val fresh: Boolean = false,
    val radiationWm2: Double? = null,
    val estPvKw: Double? = null,
    /** „YYYY-MM-DD HH:MM“ */
    val measuredAt: String? = null,
    val todayPeakWm2: Double? = null,
)

@Serializable
data class ChargeAutomation(
    val inCheapWindow: Boolean = false,
    val cheapWindow: String = "",
    val manualOverride: Boolean = false,
    val pausedByTariff: Boolean = false,
    /** Tagesziel der Automatik in %: 80 im Alltag, 100 bei viel Sonne oder zur monatlichen Kalibrierung */
    val targetSoc: Int? = null,
    /** z. B. „Alltag“, „Optimale Sonne (~85 kWh)“, „Monats-Kalibrierung“ */
    val targetReason: String? = null,
    /** Prognose fürs Dach: heute (vor 17 Uhr) oder morgen, „YYYY-MM-DD“ */
    val solarForecastDate: String? = null,
    val solarForecastPvKwh: Double? = null,
    val solarForecastCloudPct: Double? = null,
    @SerialName("gutLive") val solarLive: SolarLive = SolarLive(),
) {
    /** Spartarif als Stundenbereich [start, end) – aus „09:00–17:00“, sonst 9–17 Uhr. */
    val cheapHours: IntRange get() = parseWindow(cheapWindow) ?: 9 until 17

    companion object {
        fun parseWindow(text: String): IntRange? {
            val m = Regex("""(\d{1,2}):\d{2}\s*[–-]\s*(\d{1,2}):\d{2}""").find(text) ?: return null
            val a = m.groupValues[1].toInt(); val b = m.groupValues[2].toInt()
            return if (a in 0..23 && b in 1..24 && a < b) a until b else null
        }
    }
}

enum class ChargeAction(val query: String) { STATUS("status"), START("start"), STOP("stop"), AUTO("auto"), SET_SOC("set_soc") }

// --- Stromzähler ------------------------------------------------------------------------------

@Serializable
data class MeterReply(
    val summary: MeterSummary = MeterSummary(),
    val daily: List<MeterDay> = emptyList(),
    val hourly: List<MeterHour> = emptyList(),
)

@Serializable
data class MeterSummary(
    @SerialName("total_kwh") val totalKwh: Double = 0.0,
    @SerialName("average_daily_kwh") val averageDailyKwh: Double = 0.0,
    @SerialName("last_measurement_local") val lastMeasurementLocal: String? = null,
    @SerialName("collector_status") val collectorStatus: String? = null,
)

@Serializable
data class MeterDay(val date: String, @SerialName("consumption_kwh") val kwh: Double = 0.0)

@Serializable
data class MeterHour(val timestamp: String, @SerialName("consumption_kwh") val kwh: Double = 0.0)

enum class EnergyRange { TODAY, WEEK, MONTH, YEAR }

/** Ein Balken: Wert, Vergleichswert dahinter (gestern bzw. Vorjahr), Spartarif, angefangener Zeitraum. */
data class MeterBar(val value: Double?, val ghost: Double?, val cheap: Boolean, val partial: Boolean)

/** Aufbereiteter Verlauf für einen Zeitraum. */
data class MeterSeries(
    val range: EnergyRange,
    /** erster Tag (TODAY: heute, YEAR: 1. Januar) */
    val start: LocalDate,
    val bars: List<MeterBar>,
    val total: Double,
    /** gestern (TODAY) bzw. Vorjahr gesamt (YEAR) */
    val previousTotal: Double?,
    val cheapKwh: Double?,
    val normalKwh: Double?,
    val averagePerDay: Double?,
    val maxDay: Pair<LocalDate, Double>?,
    val minDay: Pair<LocalDate, Double>?,
    /** stärkster Monat (YEAR) */
    val maxMonth: Pair<Int, Double>?,
    val lastMeasurement: LocalDateTime?,
)

/** Rechnet die Antworten des Zählers in Balken um – rein, damit testbar. */
object MeterMath {
    /** Abfragezeitraum je Ansicht. */
    fun query(range: EnergyRange, today: LocalDate): Pair<LocalDate, LocalDate> = when (range) {
        EnergyRange.TODAY -> today.minusDays(1) to today
        EnergyRange.WEEK -> today.minusDays(6) to today
        EnergyRange.MONTH -> today.minusDays(29) to today
        EnergyRange.YEAR -> LocalDate.of(today.year - 1, 1, 1) to today
    }

    private fun hourOf(ts: String): LocalDateTime? = runCatching { OffsetDateTime.parse(ts).toLocalDateTime() }.getOrNull()
        ?: runCatching { LocalDateTime.parse(ts) }.getOrNull()

    fun lastMeasurement(r: MeterReply): LocalDateTime? = r.summary.lastMeasurementLocal?.let(::hourOf)

    fun series(range: EnergyRange, r: MeterReply, today: LocalDate, cheap: IntRange): MeterSeries {
        val days = r.daily.mapNotNull { d -> runCatching { LocalDate.parse(d.date) }.getOrNull()?.let { it to d.kwh } }.toMap()
        val last = lastMeasurement(r)
        return when (range) {
            EnergyRange.TODAY -> {
                val hours = r.hourly.mapNotNull { h -> hourOf(h.timestamp)?.let { it to h.kwh } }
                val todayH = hours.filter { it.first.toLocalDate() == today }.associate { it.first.hour to it.second }
                val ydayH = hours.filter { it.first.toLocalDate() == today.minusDays(1) }.associate { it.first.hour to it.second }
                val bars = (0 until 24).map { h -> MeterBar(todayH[h], ydayH[h], h in cheap, false) }
                val cheapKwh = todayH.filterKeys { it in cheap }.values.sum()
                val total = todayH.values.sum()
                MeterSeries(range, today, bars, total, days[today.minusDays(1)] ?: ydayH.values.sum().takeIf { ydayH.isNotEmpty() },
                    cheapKwh, total - cheapKwh, null, null, null, null, last)
            }
            EnergyRange.WEEK, EnergyRange.MONTH -> {
                val n = if (range == EnergyRange.WEEK) 7 else 30
                val start = today.minusDays(n - 1L)
                val dates = (0 until n).map { start.plusDays(it.toLong()) }
                val bars = dates.map { d -> MeterBar(days[d], null, false, d == today) }
                val full = dates.filter { it != today }.mapNotNull { d -> days[d]?.let { d to it } }
                MeterSeries(range, start, bars, dates.sumOf { days[it] ?: 0.0 }, null, null, null,
                    full.map { it.second }.average().takeIf { full.isNotEmpty() },
                    full.maxByOrNull { it.second }, full.minByOrNull { it.second }, null, last)
            }
            EnergyRange.YEAR -> {
                val year = today.year
                fun month(y: Int, m: Int) = days.filterKeys { it.year == y && it.monthValue == m }.values.takeIf { it.isNotEmpty() }?.sum()
                val bars = (1..12).map { m -> MeterBar(month(year, m), month(year - 1, m), false, m == today.monthValue) }
                val thisYear = days.filterKeys { it.year == year }
                val full = (1 until today.monthValue).mapNotNull { m -> month(year, m)?.let { m to it } }
                val prev = days.filterKeys { it.year == year - 1 }.values.takeIf { it.isNotEmpty() }?.sum()
                MeterSeries(range, LocalDate.of(year, 1, 1), bars, thisYear.values.sum(), prev, null, null,
                    thisYear.values.average().takeIf { thisYear.isNotEmpty() }, null, null, full.maxByOrNull { it.second }, last)
            }
        }
    }
}

// --- Solaranlage (gleicher Sammler, /api/solar) ------------------------------------------------

@Serializable
data class SolarReply(
    val summary: SolarSummary = SolarSummary(),
    val daily: List<SolarDay> = emptyList(),
    val hourly: List<SolarHour> = emptyList(),
    @SerialName("quarter_hourly") val quarterHourly: List<SolarQuarter> = emptyList(),
)

@Serializable
data class SolarHour(val timestamp: String, @SerialName("generation_kwh") val generationKwh: Double = 0.0)

@Serializable
data class SolarSummary(
    @SerialName("last_generation_local") val lastGenerationLocal: String? = null,
)

@Serializable
data class SolarDay(
    val date: String,
    @SerialName("generation_kwh") val generationKwh: Double = 0.0,
    /** davon im Haus (ZEV) verbraucht */
    @SerialName("zev_consumption_kwh") val usedKwh: Double = 0.0,
    @SerialName("peak_power_kw") val peakKw: Double = 0.0,
)

@Serializable
data class SolarQuarter(
    val timestamp: String,
    @SerialName("generation_kw") val generationKw: Double = 0.0,
    @SerialName("zev_consumption_kw") val usedKw: Double? = null,
)

enum class SolarRange { TODAY, MONTH, YEAR }

/** Ein Balken: im Haus verbraucht, ins Netz, Vorjahr dahinter, angefangener Zeitraum. */
data class SolarBar(val used: Double?, val surplus: Double?, val ghost: Double?, val partial: Boolean)

data class SolarSeries(
    val range: SolarRange,
    /** TODAY: heute, MONTH: der 1., YEAR: 1. Januar */
    val start: LocalDate,
    val bars: List<SolarBar>,
    /** TODAY: Stunde des ersten Balkens (je Stunde vier Viertelstunden-Balken) */
    val firstHour: Int,
    val generationKwh: Double,
    val usedKwh: Double,
    /** Anteil im Haus verbraucht, 0–100 */
    val selfPct: Double?,
    /** TODAY: höchste Leistung (kW) und wann */
    val peak: Pair<LocalDateTime, Double>?,
    /** MONTH: bester Tag */
    val bestDay: Pair<LocalDate, Double>?,
    /** YEAR: Vorjahr gesamt */
    val previousTotal: Double?,
    val lastMeasurement: LocalDateTime?,
)

/** Rechnet die Antworten der Solaranlage in Balken um – rein, damit testbar. */
object SolarMath {
    fun query(range: SolarRange, today: LocalDate): Pair<LocalDate, LocalDate> = when (range) {
        SolarRange.TODAY -> today.minusDays(1) to today
        SolarRange.MONTH -> today.withDayOfMonth(1) to today
        SolarRange.YEAR -> LocalDate.of(today.year - 1, 1, 1) to today
    }

    private fun time(ts: String): LocalDateTime? = runCatching { OffsetDateTime.parse(ts).toLocalDateTime() }.getOrNull()
        ?: runCatching { LocalDateTime.parse(ts) }.getOrNull()

    private fun split(gen: Double, used: Double?): Pair<Double, Double> {
        val u = (used ?: gen).coerceIn(0.0, gen.coerceAtLeast(0.0))
        return u to (gen - u).coerceAtLeast(0.0)
    }

    fun series(range: SolarRange, r: SolarReply, today: LocalDate): SolarSeries {
        val days = r.daily.mapNotNull { d -> runCatching { LocalDate.parse(d.date) }.getOrNull()?.let { it to d } }.toMap()
        val last = r.summary.lastGenerationLocal?.let(::time)
        return when (range) {
            SolarRange.TODAY -> {
                val q = r.quarterHourly.mapNotNull { x -> time(x.timestamp)?.let { it to x } }
                val todayQ = q.filter { it.first.toLocalDate() == today }.associate { (it.first.hour * 4 + it.first.minute / 15) to it.second }
                // Fenster aus den Sonnenstunden von gestern und heute, mindestens 8–17 Uhr
                val sunny = q.filter { it.second.generationKw > 0.02 && it.first.toLocalDate() >= today.minusDays(1) }.map { it.first.hour }
                val first = minOf(sunny.minOrNull() ?: 8, 8)
                val end = maxOf((sunny.maxOrNull() ?: 16) + 1, 17)
                val bars = (first * 4 until end * 4).map { i ->
                    todayQ[i]?.let { x -> val (u, s) = split(x.generationKw, x.usedKw); SolarBar(u, s, null, false) } ?: SolarBar(null, null, null, false)
                }
                val day = days[today]
                val gen = day?.generationKwh ?: todayQ.values.sumOf { it.generationKw } / 4
                val used = day?.usedKwh ?: todayQ.values.sumOf { split(it.generationKw, it.usedKw).first } / 4
                val peak = q.filter { it.first.toLocalDate() == today }.maxByOrNull { it.second.generationKw }
                    ?.takeIf { it.second.generationKw > 0.05 }?.let { it.first to it.second.generationKw }
                SolarSeries(range, today, bars, first, gen, used, if (gen > 0.05) used / gen * 100 else null, peak, null, null, last)
            }
            SolarRange.MONTH -> {
                val start = today.withDayOfMonth(1)
                val dates = (0 until today.lengthOfMonth()).map { start.plusDays(it.toLong()) }
                val bars = dates.map { d ->
                    days[d]?.let { x -> val (u, s) = split(x.generationKwh, x.usedKwh); SolarBar(u, s, null, d == today) } ?: SolarBar(null, null, null, false)
                }
                val inMonth = dates.mapNotNull { days[it] }
                val gen = inMonth.sumOf { it.generationKwh }; val used = inMonth.sumOf { split(it.generationKwh, it.usedKwh).first }
                val best = dates.mapNotNull { d -> days[d]?.let { d to it.generationKwh } }.maxByOrNull { it.second }
                SolarSeries(range, start, bars, 0, gen, used, if (gen > 0.05) used / gen * 100 else null, null, best, null, last)
            }
            SolarRange.YEAR -> {
                val year = today.year
                fun month(y: Int, m: Int) = days.filter { it.key.year == y && it.key.monthValue == m }.values
                val bars = (1..12).map { m ->
                    val now = month(year, m); val prev = month(year - 1, m)
                    val gen = now.sumOf { it.generationKwh }; val used = now.sumOf { split(it.generationKwh, it.usedKwh).first }
                    SolarBar(
                        if (now.isEmpty()) null else used, if (now.isEmpty()) null else (gen - used).coerceAtLeast(0.0),
                        if (prev.isEmpty()) null else prev.sumOf { it.generationKwh }, m == today.monthValue,
                    )
                }
                val thisYear = days.filterKeys { it.year == year }.values
                val gen = thisYear.sumOf { it.generationKwh }; val used = thisYear.sumOf { split(it.generationKwh, it.usedKwh).first }
                val prev = days.filterKeys { it.year == year - 1 }.values.takeIf { it.isNotEmpty() }?.sumOf { it.generationKwh }
                SolarSeries(range, LocalDate.of(year, 1, 1), bars, 0, gen, used, if (gen > 0.05) used / gen * 100 else null, null, null, prev, last)
            }
        }
    }
}

// --- Ladestatistik (Wallbox-Zähler und Dach, stündlich) ----------------------------------------

enum class ChargeStatsRange { MONTH, YEAR }

/** Eine Ladung: aufeinanderfolgende Stunden, in denen die Wallbox Strom abgegeben hat. */
data class ChargeSession(val start: LocalDateTime, val end: LocalDateTime, val kwh: Double, val cheapKwh: Double) {
    val cheapShare: Double get() = if (kwh > 0) cheapKwh / kwh else 0.0
}

/** Balken: geladen im Spartarif und im Normaltarif, Vorjahr dahinter, angefangener Zeitraum. */
data class ChargeBar(val cheap: Double?, val normal: Double?, val ghost: Double?, val partial: Boolean)

data class ChargeStats(
    val range: ChargeStatsRange,
    /** MONTH: erster der 30 Tage, YEAR: 1. Januar */
    val start: LocalDate,
    val bars: List<ChargeBar>,
    val totalKwh: Double,
    val cheapKwh: Double,
    /** Obergrenze Sonnenstrom: je Stunde höchstens, was das Dach erzeugt hat (null: Dachdaten fehlen) */
    val solarMaxKwh: Double?,
    /** Ladungen ab 1 kWh, älteste zuerst */
    val sessions: List<ChargeSession>,
    /** geladene kWh je Uhrzeit 0–23 */
    val byHour: List<Double>,
    /** YEAR: Vorjahr gesamt */
    val previousTotal: Double?,
    val lastMeasurement: LocalDateTime?,
) {
    val cheapPct: Double? get() = if (totalKwh > 0.05) cheapKwh / totalKwh * 100 else null
    val solarPct: Double? get() = solarMaxKwh?.let { if (totalKwh > 0.05) it / totalKwh * 100 else null }
    /** Ersparnis gegenüber „alles im Normaltarif“ in CHF */
    val savingsChf: Double get() = cheapKwh * (ChargeMath.NORMAL_RP - ChargeMath.CHEAP_RP) / 100
    val averageSessionKwh: Double? get() = sessions.takeIf { it.isNotEmpty() }?.let { l -> l.sumOf { it.kwh } / l.size }
    /** Die zwei aufeinanderfolgenden Stunden mit den meisten kWh – „meist 13–15 Uhr“ */
    val busiestHours: Int? get() = (0 until 23).maxByOrNull { byHour[it] + byHour[it + 1] }?.takeIf { byHour[it] + byHour[it + 1] > 0.05 }
}

/** Rechnet Wallbox- und Dachdaten in die Ladestatistik um – rein, damit testbar. */
object ChargeMath {
    /** EWR Romanshorn (Tarif ab 2027): Spartarif 09–17 Uhr, sonst Normaltarif, Rp./kWh */
    const val CHEAP_RP = 16.49
    const val NORMAL_RP = 25.15
    /** Weniger in einer Stunde gilt nicht als Laden (Messrauschen) */
    private const val CHARGING_HOUR_KWH = 0.05
    /** Kürzere „Ladungen“ sind Reste und Messfehler */
    private const val MIN_SESSION_KWH = 1.0

    /** Wallbox: YEAR mit Vorjahr (für den Vergleich), Dach nur für den Auswertungszeitraum. */
    fun query(range: ChargeStatsRange, today: LocalDate): Pair<LocalDate, LocalDate> = when (range) {
        ChargeStatsRange.MONTH -> today.minusDays(29) to today
        ChargeStatsRange.YEAR -> LocalDate.of(today.year - 1, 1, 1) to today
    }

    fun solarQuery(range: ChargeStatsRange, today: LocalDate): Pair<LocalDate, LocalDate> = when (range) {
        ChargeStatsRange.MONTH -> today.minusDays(29) to today
        ChargeStatsRange.YEAR -> LocalDate.of(today.year, 1, 1) to today
    }

    private fun hourOf(ts: String): LocalDateTime? = runCatching { OffsetDateTime.parse(ts).toLocalDateTime() }.getOrNull()
        ?: runCatching { LocalDateTime.parse(ts) }.getOrNull()

    fun stats(range: ChargeStatsRange, wallbox: MeterReply, solar: SolarReply?, today: LocalDate, cheap: IntRange): ChargeStats {
        val from = solarQuery(range, today).first
        val hours = wallbox.hourly.mapNotNull { h -> hourOf(h.timestamp)?.let { it.withMinute(0) to h.kwh } }
            .filter { it.second > CHARGING_HOUR_KWH && !it.first.toLocalDate().isBefore(from) && !it.first.toLocalDate().isAfter(today) }
            .sortedBy { it.first }
        val sun = solar?.hourly?.mapNotNull { h -> hourOf(h.timestamp)?.let { it.withMinute(0) to h.generationKwh } }?.toMap()
        fun isCheap(t: LocalDateTime) = t.hour in cheap

        // Ladungen: lückenlos aufeinanderfolgende Stunden
        val sessions = mutableListOf<ChargeSession>()
        for ((t, kwh) in hours) {
            val last = sessions.lastOrNull()
            val c = if (isCheap(t)) kwh else 0.0
            if (last != null && last.end == t) sessions[sessions.lastIndex] = last.copy(end = t.plusHours(1), kwh = last.kwh + kwh, cheapKwh = last.cheapKwh + c)
            else sessions += ChargeSession(t, t.plusHours(1), kwh, c)
        }

        val total = hours.sumOf { it.second }
        val cheapKwh = hours.filter { isCheap(it.first) }.sumOf { it.second }
        val solarMax = sun?.let { m -> hours.sumOf { (t, kwh) -> minOf(kwh, m[t] ?: 0.0) } }
        val byHour = (0 until 24).map { h -> hours.filter { it.first.hour == h }.sumOf { it.second } }
        val days = wallbox.daily.mapNotNull { d -> runCatching { LocalDate.parse(d.date) }.getOrNull()?.let { it to d.kwh } }.toMap()

        val bars: List<ChargeBar>
        var previous: Double? = null
        when (range) {
            ChargeStatsRange.MONTH -> {
                bars = (0 until 30).map { i ->
                    val d = from.plusDays(i.toLong())
                    val inDay = hours.filter { it.first.toLocalDate() == d }
                    if (inDay.isEmpty() && d.isAfter(today)) ChargeBar(null, null, null, false)
                    else ChargeBar(inDay.filter { isCheap(it.first) }.sumOf { it.second }, inDay.filterNot { isCheap(it.first) }.sumOf { it.second }, null, d == today)
                }
            }
            ChargeStatsRange.YEAR -> {
                val year = today.year
                bars = (1..12).map { m ->
                    val inMonth = hours.filter { it.first.monthValue == m }
                    val prev = days.filterKeys { it.year == year - 1 && it.monthValue == m }.values.takeIf { it.isNotEmpty() }?.sum()
                    if (m > today.monthValue) ChargeBar(null, null, prev, false)
                    else ChargeBar(inMonth.filter { isCheap(it.first) }.sumOf { it.second }, inMonth.filterNot { isCheap(it.first) }.sumOf { it.second }, prev, m == today.monthValue)
                }
                previous = days.filterKeys { it.year == year - 1 }.values.takeIf { it.isNotEmpty() }?.sum()
            }
        }
        return ChargeStats(
            range, from, bars, total, cheapKwh, solarMax, sessions.filter { it.kwh >= MIN_SESSION_KWH }, byHour, previous,
            wallbox.summary.lastMeasurementLocal?.let(::hourOf),
        )
    }
}
