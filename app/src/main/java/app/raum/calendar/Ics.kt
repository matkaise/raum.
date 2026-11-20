package app.raum.calendar

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/** Ein Termin (bei Serien: eine Wiederholung) im Zeitfenster. */
data class CalEvent(
    /** eindeutig je Wiederholung: UID + ursprünglicher Beginn */
    val key: String,
    val calendarId: String,
    val title: String,
    val start: Instant,
    /** exklusiv */
    val end: Instant,
    val allDay: Boolean,
    /** nur ganztags: erster Tag und Tag nach dem letzten */
    val startDate: LocalDate? = null,
    val endDate: LocalDate? = null,
    val location: String? = null,
    val notes: String? = null,
)

/** Inhalt einer .ics-Datei: Kalendername (falls angegeben) und die Termine im Fenster. */
data class IcsCalendar(val name: String?, val color: String?, val events: List<CalEvent>)

/**
 * Kleiner iCalendar-Leser (RFC 5545) für das, was iCloud, Google und Vereinskalender wirklich liefern: VEVENT mit
 * DTSTART/DTEND/DURATION, ganztags, TZID, RRULE (DAILY/WEEKLY/MONTHLY/YEARLY mit INTERVAL, COUNT, UNTIL, BYDAY,
 * BYMONTHDAY, BYMONTH, BYSETPOS), EXDATE, RDATE und geänderte Einzeltermine (RECURRENCE-ID). Abgesagte Termine fallen weg.
 * Alarme, Aufgaben und Teilnehmer werden übersprungen.
 */
object Ics {
    /** Höchstzahl Wiederholungen je Serie – schützt vor kaputten Regeln */
    private const val MAX_INSTANCES = 2_000
    private const val MAX_PERIODS = 20_000

    fun parse(text: String, calendarId: String, from: Instant, to: Instant, defaultZone: ZoneId = ZoneId.systemDefault()): IcsCalendar {
        val lines = unfold(text)
        var calName: String? = null
        var calColor: String? = null
        val raw = mutableListOf<RawEvent>()
        var cur: MutableList<Prop>? = null
        var depth = 0 // Verschachtelung innerhalb eines VEVENT (VALARM …)
        for (line in lines) {
            val p = parseLine(line) ?: continue
            when {
                p.name == "BEGIN" && p.value.equals("VEVENT", true) && cur == null -> { cur = mutableListOf(); depth = 0 }
                p.name == "BEGIN" && cur != null -> depth++
                p.name == "END" && cur != null && depth > 0 -> depth--
                p.name == "END" && p.value.equals("VEVENT", true) && cur != null -> { raw += RawEvent(cur); cur = null }
                cur != null && depth == 0 -> cur += p
                cur == null && p.name == "X-WR-CALNAME" -> calName = unescape(p.value).trim().ifBlank { null }
                cur == null && (p.name == "X-APPLE-CALENDAR-COLOR" || p.name == "X-WR-CALCOLOR") -> calColor = p.value.trim()
            }
        }
        val events = expand(raw, calendarId, from, to, defaultZone)
        return IcsCalendar(calName, calColor, events)
    }

    // ---------- Zeilen ----------

    internal data class Prop(val name: String, val params: Map<String, String>, val value: String)

    private class RawEvent(val props: List<Prop>) {
        fun first(name: String) = props.firstOrNull { it.name == name }
        fun all(name: String) = props.filter { it.name == name }
    }

    internal fun unfold(text: String): List<String> {
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        for (l in text.replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
            if ((l.startsWith(" ") || l.startsWith("\t")) && sb.isNotEmpty()) sb.append(l, 1, l.length)
            else {
                if (sb.isNotEmpty()) out += sb.toString()
                sb.setLength(0); sb.append(l)
            }
        }
        if (sb.isNotEmpty()) out += sb.toString()
        return out
    }

    /** NAME;P1=a;P2="b:c":WERT – der erste Doppelpunkt außerhalb von Anführungszeichen trennt. */
    internal fun parseLine(line: String): Prop? {
        var inQuote = false
        var colon = -1
        for (i in line.indices) {
            val c = line[i]
            if (c == '"') inQuote = !inQuote
            else if (c == ':' && !inQuote) { colon = i; break }
        }
        if (colon <= 0) return null
        val head = line.substring(0, colon)
        val value = line.substring(colon + 1)
        val parts = splitOutsideQuotes(head, ';')
        val name = parts.first().trim().uppercase()
        val params = parts.drop(1).mapNotNull { p ->
            val eq = p.indexOf('=')
            if (eq <= 0) null else p.substring(0, eq).trim().uppercase() to p.substring(eq + 1).trim().removeSurrounding("\"")
        }.toMap()
        return Prop(name, params, value)
    }

    private fun splitOutsideQuotes(s: String, sep: Char): List<String> {
        val out = mutableListOf<String>()
        var inQuote = false
        val sb = StringBuilder()
        for (c in s) {
            when {
                c == '"' -> { inQuote = !inQuote; sb.append(c) }
                c == sep && !inQuote -> { out += sb.toString(); sb.setLength(0) }
                else -> sb.append(c)
            }
        }
        out += sb.toString()
        return out
    }

    internal fun unescape(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    'n', 'N' -> sb.append('\n')
                    else -> sb.append(s[i + 1])
                }
                i += 2
            } else { sb.append(c); i++ }
        }
        return sb.toString()
    }

    // ---------- Zeitangaben ----------

    /** Zeitpunkt in der Zeitzone des Termins; [date] = ganztags. */
    internal data class When(val local: LocalDateTime, val zone: ZoneId, val date: Boolean) {
        val instant: Instant get() = local.atZone(zone).toInstant()
    }

    internal fun parseWhen(p: Prop, defaultZone: ZoneId): When? = parseWhenValue(p.value.trim(), p.params, defaultZone)

    private val DATE = DateTimeFormatter.ofPattern("yyyyMMdd")
    private val DATETIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")

    private fun parseWhenValue(v: String, params: Map<String, String>, defaultZone: ZoneId): When? = runCatching {
        if (params["VALUE"].equals("DATE", true) || (v.length == 8 && v.all(Char::isDigit))) {
            When(LocalDate.parse(v.take(8), DATE).atStartOfDay(), defaultZone, date = true)
        } else if (v.endsWith("Z") || v.endsWith("z")) {
            When(LocalDateTime.parse(v.dropLast(1).take(15), DATETIME), ZoneOffset.UTC, date = false)
        } else {
            val zone = params["TZID"]?.let(::zoneOf) ?: defaultZone
            When(LocalDateTime.parse(v.take(15), DATETIME), zone, date = false)
        }
    }.getOrNull()

    /** IANA-Namen direkt; Outlook/Exchange liefert Windows-Namen, manche Programme Pfade wie /mozilla.org/…/Europe/Berlin. */
    internal fun zoneOf(tzid: String): ZoneId? {
        val t = tzid.trim().removeSurrounding("\"")
        runCatching { return ZoneId.of(t) }
        WINDOWS_ZONES[t]?.let { return ZoneId.of(it) }
        val parts = t.split('/')
        for (n in parts.size - 1 downTo 1) {
            runCatching { return ZoneId.of(parts.subList(n - 1, parts.size).joinToString("/")) }
        }
        return null
    }

    private val WINDOWS_ZONES = mapOf(
        "W. Europe Standard Time" to "Europe/Berlin", "Central Europe Standard Time" to "Europe/Budapest",
        "Central European Standard Time" to "Europe/Warsaw", "Romance Standard Time" to "Europe/Paris",
        "GMT Standard Time" to "Europe/London", "Greenwich Standard Time" to "Atlantic/Reykjavik",
        "E. Europe Standard Time" to "Europe/Chisinau", "FLE Standard Time" to "Europe/Kiev", "GTB Standard Time" to "Europe/Bucharest",
        "Russian Standard Time" to "Europe/Moscow", "Turkey Standard Time" to "Europe/Istanbul",
        "Eastern Standard Time" to "America/New_York", "Central Standard Time" to "America/Chicago",
        "Mountain Standard Time" to "America/Denver", "Pacific Standard Time" to "America/Los_Angeles",
        "UTC" to "UTC", "Coordinated Universal Time" to "UTC",
        "Tokyo Standard Time" to "Asia/Tokyo", "China Standard Time" to "Asia/Shanghai", "India Standard Time" to "Asia/Kolkata",
        "AUS Eastern Standard Time" to "Australia/Sydney",
    )

    /** P1D, PT1H30M, P1W, -PT15M (Vorzeichen wird ignoriert – Termine dauern nicht negativ). */
    internal fun parseDuration(v: String): Duration? {
        val s = v.trim().removePrefix("+").removePrefix("-")
        if (!s.startsWith("P")) return null
        return runCatching {
            val weeks = Regex("^P(\\d+)W$").find(s)?.groupValues?.get(1)?.toLong()
            if (weeks != null) Duration.ofDays(weeks * 7) else Duration.parse(s)
        }.getOrNull()
    }

    // ---------- Wiederholungen ----------

    internal data class Rule(
        val freq: String,
        val interval: Int = 1,
        val count: Int? = null,
        val until: When? = null,
        /** (Ordnungszahl oder 0, Wochentag) */
        val byDay: List<Pair<Int, DayOfWeek>> = emptyList(),
        val byMonthDay: List<Int> = emptyList(),
        val byMonth: List<Int> = emptyList(),
        val bySetPos: List<Int> = emptyList(),
        val wkst: DayOfWeek = DayOfWeek.MONDAY,
    )

    private val DAYS = mapOf(
        "MO" to DayOfWeek.MONDAY, "TU" to DayOfWeek.TUESDAY, "WE" to DayOfWeek.WEDNESDAY, "TH" to DayOfWeek.THURSDAY,
        "FR" to DayOfWeek.FRIDAY, "SA" to DayOfWeek.SATURDAY, "SU" to DayOfWeek.SUNDAY,
    )

    internal fun parseRule(v: String, defaultZone: ZoneId): Rule? {
        val m = v.split(';').mapNotNull { kv -> kv.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0].trim().uppercase() to it[1].trim() } }.toMap()
        val freq = m["FREQ"]?.uppercase()?.takeIf { it in setOf("DAILY", "WEEKLY", "MONTHLY", "YEARLY") } ?: return null
        fun ints(k: String) = m[k]?.split(',')?.mapNotNull { it.trim().toIntOrNull() }.orEmpty()
        return Rule(
            freq = freq,
            interval = m["INTERVAL"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1,
            count = m["COUNT"]?.toIntOrNull()?.coerceAtLeast(1),
            until = m["UNTIL"]?.let { parseWhenValue(it, emptyMap(), defaultZone) },
            byDay = m["BYDAY"]?.split(',')?.mapNotNull { d ->
                val t = d.trim().uppercase()
                val day = DAYS[t.takeLast(2)] ?: return@mapNotNull null
                (t.dropLast(2).ifEmpty { "0" }.toIntOrNull() ?: 0) to day
            }.orEmpty(),
            byMonthDay = ints("BYMONTHDAY"),
            byMonth = ints("BYMONTH").filter { it in 1..12 },
            bySetPos = ints("BYSETPOS"),
            wkst = DAYS[m["WKST"]?.uppercase()] ?: DayOfWeek.MONDAY,
        )
    }

    /** Beginn aller Wiederholungen (Ortszeit des Termins) bis [limit] – in Reihenfolge, inklusive DTSTART. */
    internal fun occurrences(start: LocalDateTime, rule: Rule, limit: LocalDateTime, untilLocal: LocalDateTime?): List<LocalDateTime> {
        val out = mutableListOf<LocalDateTime>()
        val time = start.toLocalTime()
        val startDate = start.toLocalDate()
        var emitted = 0
        var period = 0
        fun accept(d: LocalDate): Boolean {
            val dt = d.atTime(time)
            if (dt.isBefore(start)) return true
            if (untilLocal != null && dt.isAfter(untilLocal)) return false
            if (rule.count != null && emitted >= rule.count) return false
            if (dt.isAfter(limit)) return false
            emitted++
            out += dt
            return out.size < MAX_INSTANCES
        }
        while (period < MAX_PERIODS) {
            val dates: List<LocalDate> = when (rule.freq) {
                "DAILY" -> listOf(startDate.plusDays(period.toLong() * rule.interval)).filter { d ->
                    (rule.byMonth.isEmpty() || d.monthValue in rule.byMonth) &&
                        (rule.byDay.isEmpty() || rule.byDay.any { it.second == d.dayOfWeek }) &&
                        (rule.byMonthDay.isEmpty() || monthDayMatches(d, rule.byMonthDay))
                }
                "WEEKLY" -> {
                    val weekStart = startDate.with(TemporalAdjusters.previousOrSame(rule.wkst)).plusWeeks(period.toLong() * rule.interval)
                    val days = rule.byDay.map { it.second }.ifEmpty { listOf(startDate.dayOfWeek) }
                    (0..6).map { weekStart.plusDays(it.toLong()) }.filter { it.dayOfWeek in days && (rule.byMonth.isEmpty() || it.monthValue in rule.byMonth) }
                }
                "MONTHLY" -> {
                    val month = startDate.withDayOfMonth(1).plusMonths(period.toLong() * rule.interval)
                    if (rule.byMonth.isNotEmpty() && month.monthValue !in rule.byMonth) emptyList()
                    else setPos(monthCandidates(month, rule, startDate), rule.bySetPos)
                }
                else -> { // YEARLY
                    val year = startDate.year + period * rule.interval
                    val months = rule.byMonth.ifEmpty { listOf(startDate.monthValue) }
                    val all = months.sorted().flatMap { mo ->
                        val month = LocalDate.of(year, mo, 1)
                        if (rule.byDay.isEmpty() && rule.byMonthDay.isEmpty()) {
                            listOfNotNull(runCatching { LocalDate.of(year, mo, startDate.dayOfMonth) }.getOrNull())
                        } else monthCandidates(month, rule, startDate)
                    }
                    setPos(all, rule.bySetPos)
                }
            }
            for (d in dates.sorted()) if (!accept(d)) return out
            // Perioden, die sicher hinter dem Ende liegen
            val periodStart = when (rule.freq) {
                "DAILY" -> startDate.plusDays(period.toLong() * rule.interval)
                "WEEKLY" -> startDate.plusWeeks(period.toLong() * rule.interval).minusDays(7)
                "MONTHLY" -> startDate.withDayOfMonth(1).plusMonths(period.toLong() * rule.interval)
                else -> LocalDate.of(startDate.year + period * rule.interval, 1, 1)
            }
            if (periodStart.atStartOfDay().isAfter(limit)) return out
            if (untilLocal != null && periodStart.atStartOfDay().isAfter(untilLocal)) return out
            period++
        }
        return out
    }

    private fun monthDayMatches(d: LocalDate, days: List<Int>): Boolean {
        val len = d.lengthOfMonth()
        return days.any { md -> if (md > 0) d.dayOfMonth == md else d.dayOfMonth == len + md + 1 }
    }

    private fun monthCandidates(month: LocalDate, rule: Rule, startDate: LocalDate): List<LocalDate> {
        val len = month.lengthOfMonth()
        val byMonthDay = rule.byMonthDay.mapNotNull { md ->
            val day = if (md > 0) md else len + md + 1
            if (day in 1..len) month.withDayOfMonth(day) else null
        }
        val byDay = rule.byDay.flatMap { (ord, dow) ->
            val all = (1..len).map { month.withDayOfMonth(it) }.filter { it.dayOfWeek == dow }
            when {
                ord == 0 -> all
                ord > 0 -> listOfNotNull(all.getOrNull(ord - 1))
                else -> listOfNotNull(all.getOrNull(all.size + ord))
            }
        }
        return when {
            rule.byMonthDay.isNotEmpty() && rule.byDay.isNotEmpty() -> byMonthDay.filter { d -> rule.byDay.any { it.second == d.dayOfWeek } }
            rule.byMonthDay.isNotEmpty() -> byMonthDay
            rule.byDay.isNotEmpty() -> byDay
            // ohne Angabe: gleicher Tag im Monat; Monate ohne diesen Tag (31.) entfallen
            startDate.dayOfMonth <= len -> listOf(month.withDayOfMonth(startDate.dayOfMonth))
            else -> emptyList()
        }.distinct().sorted()
    }

    private fun setPos(dates: List<LocalDate>, pos: List<Int>): List<LocalDate> {
        if (pos.isEmpty()) return dates
        val s = dates.sorted()
        return pos.mapNotNull { p -> if (p > 0) s.getOrNull(p - 1) else s.getOrNull(s.size + p) }.distinct().sorted()
    }

    // ---------- Termine im Fenster ----------

    private fun expand(raw: List<RawEvent>, calendarId: String, from: Instant, to: Instant, defaultZone: ZoneId): List<CalEvent> {
        data class Base(val uid: String, val start: When, val length: Duration, val days: Long, val e: RawEvent)

        fun base(e: RawEvent): Base? {
            val start = e.first("DTSTART")?.let { parseWhen(it, defaultZone) } ?: return null
            val end = e.first("DTEND")?.let { parseWhen(it, defaultZone) }
            val uid = e.first("UID")?.value?.trim().orEmpty().ifEmpty { "${start.local}-${e.first("SUMMARY")?.value}" }
            return if (start.date) {
                val days = when {
                    end != null -> ChronoUnit.DAYS.between(start.local.toLocalDate(), end.local.toLocalDate()).coerceAtLeast(1)
                    else -> e.first("DURATION")?.value?.let(::parseDuration)?.toDays()?.coerceAtLeast(1) ?: 1
                }
                Base(uid, start, Duration.ofDays(days), days, e)
            } else {
                val length = when {
                    end != null -> Duration.between(start.instant, end.instant).takeIf { !it.isNegative } ?: Duration.ZERO
                    else -> e.first("DURATION")?.value?.let(::parseDuration) ?: Duration.ZERO
                }
                Base(uid, start, length, 0, e)
            }
        }

        fun cancelled(e: RawEvent) = e.first("STATUS")?.value?.trim().equals("CANCELLED", true)

        fun event(b: Base, startLocal: LocalDateTime, originalKey: LocalDateTime): CalEvent {
            val e = b.e
            val title = e.first("SUMMARY")?.value?.let(::unescape)?.trim().orEmpty()
            val location = e.first("LOCATION")?.value?.let(::unescape)?.trim()?.ifBlank { null }
            val notes = e.first("DESCRIPTION")?.value?.let(::unescape)?.trim()?.ifBlank { null }?.take(2_000)
            return if (b.start.date) {
                val d = startLocal.toLocalDate()
                val endD = d.plusDays(b.days)
                CalEvent(
                    key = "${b.uid}@$originalKey", calendarId = calendarId, title = title,
                    start = d.atStartOfDay(defaultZone).toInstant(), end = endD.atStartOfDay(defaultZone).toInstant(),
                    allDay = true, startDate = d, endDate = endD, location = location, notes = notes,
                )
            } else {
                val s = startLocal.atZone(b.start.zone).toInstant()
                CalEvent("${b.uid}@$originalKey", calendarId, title, s, s.plus(b.length), false, null, null, location, notes)
            }
        }

        val bases = raw.mapNotNull { e -> base(e)?.let { it to (e.first("RECURRENCE-ID") != null) } }
        // Geänderte Einzeltermine je Serie: ursprünglicher Beginn (Ortszeit) → Ersatz
        val overrides = bases.filter { it.second }.map { it.first }.groupBy { it.uid }.mapValues { (_, list) ->
            list.mapNotNull { b -> b.e.first("RECURRENCE-ID")?.let { parseWhen(it, defaultZone) }?.let { rid -> rid to b } }
        }
        val out = mutableListOf<CalEvent>()
        fun inWindow(ev: CalEvent) = ev.end.isAfter(from) && ev.start.isBefore(to) || (ev.start == ev.end && !ev.start.isBefore(from) && ev.start.isBefore(to))

        for ((b, isOverride) in bases) {
            if (isOverride) continue
            val own = overrides[b.uid].orEmpty()
            val rrule = b.e.first("RRULE")?.value?.let { parseRule(it, defaultZone) }
            val starts: List<LocalDateTime> = if (rrule == null) {
                listOf(b.start.local)
            } else {
                // Fenster in Ortszeit des Termins, großzügig um die Dauer erweitert
                val limit = LocalDateTime.ofInstant(to, b.start.zone)
                val untilLocal = rrule.until?.let { u -> if (u.date) u.local.toLocalDate().atTime(LocalTime.MAX) else LocalDateTime.ofInstant(u.instant, b.start.zone) }
                val list = occurrences(b.start.local, rrule, limit, untilLocal)
                val rdates = b.e.all("RDATE").flatMap { p -> p.value.split(',').mapNotNull { v -> parseWhenValue(v.trim(), p.params, defaultZone) } }
                    .map { LocalDateTime.ofInstant(it.instant, b.start.zone).takeUnless { _ -> b.start.date } ?: it.local }
                (list + rdates).distinct().sorted()
            }
            val exdates = b.e.all("EXDATE").flatMap { p ->
                p.value.split(',').mapNotNull { v -> parseWhenValue(v.trim(), p.params, defaultZone) }
            }
            fun excluded(s: LocalDateTime): Boolean = exdates.any { x ->
                if (x.date || b.start.date) x.local.toLocalDate() == s.toLocalDate()
                else x.instant == s.atZone(b.start.zone).toInstant()
            }
            for (s in starts) {
                if (excluded(s)) continue
                val ov = own.firstOrNull { (rid, _) ->
                    if (rid.date || b.start.date) rid.local.toLocalDate() == s.toLocalDate() else rid.instant == s.atZone(b.start.zone).toInstant()
                }
                if (ov != null) {
                    if (cancelled(ov.second.e)) continue
                    val ev = event(ov.second, ov.second.start.local, s)
                    if (inWindow(ev)) out += ev
                    continue
                }
                if (cancelled(b.e)) continue
                val ev = event(b, s, s)
                if (inWindow(ev)) out += ev
            }
        }
        // Einzeltermine, deren Serie fehlt (kommt bei CalDAV-Abfragen nach Zeitraum vor)
        val seriesUids = bases.filter { !it.second }.map { it.first.uid }.toSet()
        for ((b, isOverride) in bases) {
            if (!isOverride || b.uid in seriesUids || cancelled(b.e)) continue
            val ev = event(b, b.start.local, b.e.first("RECURRENCE-ID")?.let { parseWhen(it, defaultZone) }?.local ?: b.start.local)
            if (inWindow(ev)) out += ev
        }
        return out.distinctBy { it.key }.sortedWith(compareBy({ it.start }, { !it.allDay }, { it.title }))
    }
}
