package app.raum.ui.calendar

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material.icons.outlined.Umbrella
import androidx.compose.material.icons.outlined.WaterDrop
import androidx.compose.material.icons.outlined.WbTwilight
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.raum.R
import app.raum.calendar.CalEvent
import app.raum.calendar.CalPerson
import app.raum.calendar.CalSourceKind
import app.raum.calendar.CalendarService
import app.raum.calendar.CalendarState
import app.raum.calendar.PersonColors
import app.raum.data.weather.DayForecast
import app.raum.ui.components.RaumDialog
import app.raum.ui.components.currentLocale
import app.raum.ui.household.rememberNow
import app.raum.ui.overview.SkyScene
import app.raum.ui.theme.SkyText
import app.raum.ui.theme.SkyTextSoft
import app.raum.ui.theme.SkyTextStyle
import org.koin.compose.koinInject
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle as DayStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

internal val Ink = Color(0xFF10131F)

/** Farben aus [PersonColors] nach Index; null = „Alle“. */
internal fun tintFill(t: Int?): Color = Color(if (t == null) PersonColors.ALL_FILL else PersonColors.fill[t.mod(PersonColors.COUNT)])
internal fun tintDot(t: Int?): Color = Color(if (t == null) PersonColors.ALL_DOT else PersonColors.dot[t.mod(PersonColors.COUNT)])
/** Fläche der Termin-Pille: Kalenderfarbe aufgehellt, dunkle Schrift */
internal fun tintPill(t: Int?): Color = lerp(tintFill(t), Color.White, 0.42f)

internal fun personFill(p: CalPerson?): Color = tintFill(p?.color)
internal fun personDot(p: CalPerson?): Color = tintDot(p?.color)

private val HHMM = DateTimeFormatter.ofPattern("HH:mm")
internal fun hhmm(i: Instant, zone: ZoneId = ZoneId.systemDefault()): String = i.atZone(zone).format(HHMM)

/** Zeitleiste eines Tages von [h0] bis [h1] Uhr. */
internal class DayFrame(val date: LocalDate, val zone: ZoneId, val h0: Float = 6f, val h1: Float = 24f) {
    fun hourOf(i: Instant): Float {
        val z = i.atZone(zone)
        return ChronoUnit.DAYS.between(date, z.toLocalDate()) * 24f + z.hour + z.minute / 60f
    }
    fun frac(h: Float) = ((h - h0) / (h1 - h0)).coerceIn(0f, 1f)
}

/** Stunden mit Regen (≥ 0,3 mm/h), zu Spannen zusammengefasst – als Schraffur im Band. */
internal fun rainSpans(days: List<DayForecast>, frame: DayFrame): List<Pair<Float, Float>> {
    val day = days.firstOrNull { it.date == frame.date } ?: return emptyList()
    val wet = day.hours.filter { (it.precipitation ?: 0.0) >= 0.3 }.map { h -> frame.hourOf(h.time).let { it to it + h.periodHours } }.sortedBy { it.first }
    val out = mutableListOf<Pair<Float, Float>>()
    for (s in wet) {
        val last = out.lastOrNull()
        if (last != null && s.first <= last.second + 0.01f) out[out.lastIndex] = last.first to maxOf(last.second, s.second) else out += s
    }
    return out
}

/** „1 Std 27 Min“ */
@Composable
internal fun durationText(d: Duration): String {
    val m = d.toMinutes().coerceAtLeast(0)
    return if (m >= 60) stringResource(R.string.cal_dur_hm, m / 60, m % 60) else stringResource(R.string.cal_dur_m, m)
}

internal fun dayTitle(date: LocalDate, locale: Locale): String =
    date.format(DateTimeFormatter.ofPattern("EEEE, d. MMMM", locale))

internal fun shortDay(date: LocalDate, locale: Locale): String =
    date.dayOfWeek.getDisplayName(DayStyle.SHORT, locale).removeSuffix(".") + " " + date.dayOfMonth + "."

/** Eine Zeile im Himmelsband: Person (Avatar nur in ihrer ersten Zeile) und platzierte Termine (Termin, x, Breite). */
internal class LaneRow(val person: CalPerson?, val first: Boolean) {
    val items = mutableListOf<Triple<CalEvent, Dp, Dp>>()
    var end: Dp = 0.dp
}

/**
 * Verteilt Termine auf Zeilen. [place] liefert Startposition und gewünschte Breite. Reihenfolge der Versuche:
 * passende Zeile der Person zur richtigen Zeit → neue Zeile (solange [maxRows] nicht erreicht) → in der freiesten Zeile
 * nach rechts verschoben bzw. gekürzt (mindestens [minWidth]). Nur was dann noch nicht passt, fällt weg.
 */
internal fun layoutLanes(
    lanes: List<CalPerson?>, events: List<CalEvent>, maxRows: Int, right: Dp, personOf: (CalEvent) -> String?,
    minWidth: Dp = 96.dp, gap: Dp = 6.dp, place: (CalEvent) -> Pair<Dp, Dp>,
): List<LaneRow> {
    val groups = lanes.take(maxRows).map { p -> p?.id to mutableListOf(LaneRow(p, first = true)) }
    var total = groups.size
    events.sortedBy { it.start }.forEach { e ->
        val rows = groups.firstOrNull { it.first == personOf(e) }?.second ?: return@forEach
        val (a, want) = place(e)
        val w = want.coerceAtMost(right)
        val at = minOf(a, right - w) // späte Termine rechtsbündig
        val free = rows.firstOrNull { it.end <= at }
        val row: LaneRow
        var px = at
        var pw = w
        when {
            free != null -> row = free
            total < maxRows -> { row = LaneRow(rows.first().person, first = false).also { rows += it }; total++ }
            else -> {
                row = rows.minBy { it.end }
                px = maxOf(a, row.end)
                pw = minOf(w, right - px)
                if (pw < minWidth) return@forEach
            }
        }
        row.items += Triple(e, px, pw)
        row.end = px + pw + gap
    }
    return groups.flatMap { it.second }
}

/** Für [date] wie ganztägig: echte Ganztagstermine und Termine mit Uhrzeit, die an einem früheren Tag begonnen haben. */
internal fun CalEvent.spansInto(date: LocalDate, zone: ZoneId): Boolean = allDay || start.atZone(zone).toLocalDate().isBefore(date)

/** „bis Do. 26.“ bzw. „bis 20:00“ für mehrtägige Termine an [date]; null, wenn der Termin an [date] endet bzw. eintägig ist. */
@Composable
internal fun untilText(e: CalEvent, date: LocalDate, zone: ZoneId, locale: Locale): String? {
    val endZ = e.end.atZone(zone)
    val atMidnight = endZ.toLocalTime() == java.time.LocalTime.MIDNIGHT
    val last = if (e.allDay) e.endDate?.minusDays(1) else if (atMidnight) endZ.toLocalDate().minusDays(1) else endZ.toLocalDate()
    return when {
        last == null -> null
        last.isAfter(date) -> stringResource(R.string.cal_until, shortDay(last, locale))
        !e.allDay && !atMidnight && e.spansInto(date, zone) -> stringResource(R.string.cal_until, hhmm(e.end, zone))
        else -> null
    }
}

/** Woher der Termin kommt – für „ändern in iCloud“. */
internal fun sourceName(st: CalendarState, e: CalEvent): String {
    val cal = st.calendar(e.calendarId) ?: return "iCloud"
    val src = st.source(cal.sourceId) ?: return "iCloud"
    return when {
        src.kind == CalSourceKind.ICLOUD -> "iCloud"
        CalendarService.isGoogle(src.host) -> "Google"
        else -> src.host ?: src.label
    }
}

/** Ganztägige Termine als kleine Pille (Familie, Feiertage, Ferien). */
@Composable
internal fun AllDayChip(e: CalEvent, tint: Int?, onSky: Boolean, suffix: String? = null, onClick: () -> Unit) {
    Row(
        Modifier.height(32.dp).clip(RoundedCornerShape(16.dp)).background(if (onSky) Color.White.copy(alpha = 0.88f) else tintPill(tint))
            .clickable(onClick = onClick).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(tintDot(tint)))
        Text(listOfNotNull(e.title, suffix).joinToString(" · "), color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

// ------------------------------------------------------------------------------------------------
// Übersicht: schmales Band „Heute“ unter dem Kopf
// ------------------------------------------------------------------------------------------------

/**
 * Tagesband der Übersicht: 06–24 Uhr, Termine oben mit Person, Spur mit Dauer, Regen als Schraffur, Sonnenuntergang
 * unten. Ohne Termine heute nur eine Zeile (mit dem nächsten Termin morgen) – die Übersicht soll nicht wachsen.
 */
@Composable
fun TodayBand(scene: SkyScene, onOpen: () -> Unit, service: CalendarService = koinInject()) {
    val st by service.state.collectAsStateWithLifecycle()
    if (!st.active) return
    val zone = ZoneId.systemDefault()
    val now = rememberNow(30_000)
    val today = now.atZone(zone).toLocalDate()
    val locale = currentLocale()
    val events = st.on(today, zone)
    val timed = events.filter { !it.spansInto(today, zone) }
    val allDay = events.filter { it.spansInto(today, zone) }
    val upcoming = timed.filter { it.end.isAfter(now) }
    var open by remember { mutableStateOf<CalEvent?>(null) }

    Column(Modifier.fillMaxWidth().padding(top = 22.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, bottom = 10.dp).height(36.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.cal_today).uppercase(), color = SkyText, style = SkyTextStyle, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.6.sp)
            val next = timed.firstOrNull { it.start.isAfter(now) }
            val summary = when {
                timed.isEmpty() && allDay.isEmpty() -> {
                    val tomorrow = st.on(today.plusDays(1), zone).firstOrNull { !it.allDay }
                    listOfNotNull(stringResource(R.string.cal_no_events), tomorrow?.let { "${stringResource(R.string.cal_tomorrow)} ${hhmm(it.start)} ${it.title}" }).joinToString(" · ")
                }
                upcoming.isEmpty() -> stringResource(R.string.cal_none_left)
                next != null -> pluralStringResource(R.plurals.cal_events_count, upcoming.size, upcoming.size) + " · " +
                    stringResource(R.string.cal_in, durationText(Duration.between(now, next.start)))
                else -> pluralStringResource(R.plurals.cal_events_count, upcoming.size, upcoming.size)
            }
            Text(summary, color = SkyTextSoft, style = SkyTextStyle, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            allDay.take(2).forEach { e -> AllDayChip(e, st.tintOf(e), onSky = true, suffix = untilText(e, today, zone, locale)) { open = e } }
            if (allDay.size > 2) Text(pluralStringResource(R.plurals.cal_more, allDay.size - 2, allDay.size - 2), color = SkyTextSoft, fontSize = 13.sp)
            Spacer(Modifier.weight(1f))
            Row(
                Modifier.height(36.dp).clip(RoundedCornerShape(18.dp)).background(Color.White.copy(alpha = 0.16f)).clickable(onClick = onOpen)
                    .padding(start = 14.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.nav_calendar), color = SkyText, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(20.dp), tint = SkyText)
            }
        }
        if (upcoming.isNotEmpty()) {
            val frame = DayFrame(today, zone, h0 = minOf(6f, timed.minOf { DayFrame(today, zone).hourOf(it.start) }.coerceAtLeast(0f)), h1 = 24f)
            CompactBand(st, frame, timed, now, rainSpans(scene.days, frame), scene.sunset) { open = it }
        }
    }
    open?.let { e -> EventDialog(st, e, onDismiss = { open = null }) }
}

@Composable
private fun CompactBand(
    st: CalendarState, frame: DayFrame, timed: List<CalEvent>, now: Instant, rain: List<Pair<Float, Float>>, sunset: ZonedDateTime?,
    onEvent: (CalEvent) -> Unit,
) {
    val shape = RoundedCornerShape(28.dp)
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val base = LocalTextStyle.current
    val titleStyle = base.merge(TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold))
    val subStyle = base.merge(TextStyle(fontSize = 12.sp))
    BoxWithConstraints(
        Modifier.fillMaxWidth().height(88.dp).clip(shape).background(Color.White.copy(alpha = 0.14f)).border(1.dp, Color.White.copy(alpha = 0.22f), shape),
    ) {
        val pad = 12.dp
        val w = maxWidth - pad * 2
        fun x(h: Float): Dp = pad + w * frame.frac(h)
        val nowH = frame.hourOf(now)
        // Vergangenes abdunkeln, Regen schraffieren
        Box(Modifier.width(x(nowH)).fillMaxSize().background(Color(0x2910131F)))
        RainHatch(rain.map { (a, b) -> x(a) to x(b) }, Modifier.fillMaxSize())
        // Spur
        Box(Modifier.offset(pad, 54.dp).width(w).height(8.dp).clip(RoundedCornerShape(4.dp)).background(Color.White.copy(alpha = 0.26f)))
        timed.forEach { e ->
            val a = x(frame.hourOf(e.start)); val b = x(frame.hourOf(e.end).coerceAtMost(frame.h1))
            Box(Modifier.offset(a, 54.dp).width(maxOf(b - a, 8.dp)).height(8.dp).clip(RoundedCornerShape(4.dp)).background(tintFill(st.tintOf(e))))
        }
        // Beschriftungen: nach Beginn, ohne Überlappung; was nicht passt, fällt weg
        var minX = 0.dp
        timed.filter { it.end.isAfter(now) }.forEach { e ->
            val p = st.personOf(e)
            val sub = listOfNotNull(hhmm(e.start), p?.name).joinToString(" · ")
            val wTitle = (with(density) { measurer.measure(e.title, titleStyle).size.width.toDp() } + 4.dp).coerceAtMost(180.dp)
            val wSub = with(density) { measurer.measure(sub, subStyle).size.width.toDp() } + 13.dp + 4.dp
            val labelW = maxOf(wTitle, wSub)
            val lx = maxOf(x(frame.hourOf(e.start)), minX)
            if (lx + labelW > maxWidth - 8.dp) return@forEach
            minX = lx + labelW + 14.dp
            Column(Modifier.offset(lx, 10.dp).width(labelW).clickable { onEvent(e) }) {
                Text(e.title, color = SkyText, style = SkyTextStyle, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(tintFill(st.tintOf(e))))
                    Text(sub, color = SkyTextSoft, fontSize = 12.sp, maxLines = 1)
                }
            }
        }
        // Jetzt
        Box(Modifier.offset(x(nowH) - 1.dp, 0.dp).width(2.dp).fillMaxSize().background(Color.White.copy(alpha = 0.9f)))
        Box(Modifier.offset(x(nowH) - 7.dp, 51.dp).size(14.dp).clip(CircleShape).background(Color.White))
        // Unten: Stunden, Regen, Sonnenuntergang
        val labels = mutableListOf<Pair<Dp, @Composable () -> Unit>>()
        rain.firstOrNull { it.second > nowH }?.let { (a, _) ->
            labels += x(maxOf(a, nowH)) + 4.dp to { BandMark(Icons.Outlined.WaterDrop, stringResource(R.string.weather_rain)) }
        }
        sunset?.let { s ->
            val h = frame.hourOf(s.toInstant())
            if (h > nowH) labels += x(h) - 6.dp to { BandMark(Icons.Outlined.WbTwilight, "↓ " + hhmm(s.toInstant())) }
        }
        val hours = listOf(6, 9, 12, 15, 18, 21, 24).filter { it >= frame.h0 }
        val taken = labels.map { it.first }
        val nowX = x(nowH)
        hours.forEach { h ->
            val hx = x(h.toFloat())
            val free = taken.none { kotlin.math.abs((it - hx).value) < 76f } && kotlin.math.abs((hx - nowX).value) > 22f
            if (free) {
                Text(
                    "%02d".format(h), color = SkyText.copy(alpha = 0.7f), fontSize = 12.sp,
                    modifier = Modifier.offset(minOf(hx, maxWidth - 22.dp), 68.dp),
                )
            }
        }
        labels.forEach { (lx, content) -> Box(Modifier.offset(lx, 67.dp)) { content() } }
    }
}

@Composable
private fun BandMark(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(icon, null, Modifier.size(13.dp), tint = SkyText)
        Text(text, color = SkyText.copy(alpha = 0.92f), fontSize = 12.sp, maxLines = 1)
    }
}

/** Schräge Schraffur für Regenstunden. */
@Composable
internal fun RainHatch(spans: List<Pair<Dp, Dp>>, modifier: Modifier) {
    if (spans.isEmpty()) return
    Canvas(modifier) {
        spans.forEach { (a, b) ->
            val l = a.toPx(); val r = b.toPx()
            clipRect(left = l, right = r) {
                drawRect(Color(0x2E28375A), topLeft = Offset(l, 0f), size = androidx.compose.ui.geometry.Size(r - l, size.height))
                var x = l - size.height
                while (x < r) {
                    drawLine(Color(0x38D2E4FF), Offset(x, size.height), Offset(x + size.height * 0.47f, 0f), strokeWidth = 2.dp.toPx())
                    x += 10.dp.toPx()
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------------------------
// Kalender-Seite: großes Himmelsband
// ------------------------------------------------------------------------------------------------

/** Himmelsfarben über den Tag – an echtem Sonnenauf- und -untergang ausgerichtet. */
internal fun skyStops(frame: DayFrame, sunrise: Float, sunset: Float): Array<Pair<Float, Color>> {
    fun f(h: Float) = frame.frac(h)
    return listOf(
        0f to Color(0xFF141A3D),
        f(sunrise - 0.9f) to Color(0xFF3B3D6E),
        f(sunrise) to Color(0xFFC98A8E),
        f(sunrise + 1.1f) to Color(0xFF6F9ACB),
        f((sunrise + sunset) / 2) to Color(0xFF5A8CC6),
        f(sunset - 1f) to Color(0xFF8AA3C8),
        f(sunset) to Color(0xFFD99A86),
        f(sunset + 1f) to Color(0xFF5F4677),
        f(sunset + 2.6f) to Color(0xFF262A55),
        1f to Color(0xFF10152F),
    ).sortedBy { it.first }.distinctBy { it.first }.toTypedArray()
}

/**
 * Der gewählte Tag als Band: Hintergrund ist der Himmel dieses Tages, Sonnenbogen von Auf- bis Untergang, Jetzt-Linie
 * durch die Sonne, je Person eine Bahn mit Termin-Pillen, Regen als Schraffur, ganztägige Termine oben rechts.
 */
@Composable
internal fun SkyDayBand(
    st: CalendarState, date: LocalDate, title: String, lanes: List<CalPerson?>, events: List<CalEvent>,
    scene: SkyScene, now: Instant, onEvent: (CalEvent) -> Unit, modifier: Modifier = Modifier,
) {
    val zone = ZoneId.systemDefault()
    val frame = DayFrame(date, zone, 6f, 23.5f)
    val shift = ChronoUnit.DAYS.between(now.atZone(zone).toLocalDate(), date)
    val sunrise = scene.sunrise?.plusDays(shift)?.let { frame.hourOf(it.toInstant()) } ?: 7.5f
    val sunset = scene.sunset?.plusDays(shift)?.let { frame.hourOf(it.toInstant()) } ?: 17f
    val isToday = shift == 0L
    val nowH = frame.hourOf(now)
    val timed = events.filter { !it.spansInto(date, zone) }
    val allDay = events.filter { it.spansInto(date, zone) }
    val shape = RoundedCornerShape(32.dp)
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val stops = remember(date, sunrise, sunset) { skyStops(frame, sunrise, sunset) }

    BoxWithConstraints(modifier.fillMaxWidth().height(330.dp).clip(shape).background(Brush.horizontalGradient(*stops))) {
        val pad = 24.dp
        val w = maxWidth - pad * 2
        fun x(h: Float): Dp = pad + w * frame.frac(h)
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.45f to Color.Transparent, 1f to Color(0x470A0E1E))))
        RainHatch(rainSpans(scene.days, frame).map { (a, b) -> x(a) to x(b) }, Modifier.fillMaxSize())

        // Sonnenbogen
        Canvas(Modifier.fillMaxSize()) {
            val x0 = x(sunrise).toPx(); val x1 = x(sunset).toPx()
            val base = 150.dp.toPx(); val ctrlY = (-70).dp.toPx()
            val cx = (x0 + x1) / 2
            val arc = Path().apply { moveTo(x0, base); quadraticTo(cx, ctrlY, x1, base) }
            drawPath(arc, Color.White.copy(alpha = 0.5f), style = Stroke(2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 7.dp.toPx()))))
            if (isToday && nowH in sunrise..sunset) {
                val t = (nowH - sunrise) / (sunset - sunrise)
                fun q(a: Float, b: Float, c: Float, t: Float) = (1 - t) * (1 - t) * a + 2 * (1 - t) * t * b + t * t * c
                val done = Path().apply {
                    moveTo(x0, base)
                    var s = 0f
                    while (s <= t) { lineTo(q(x0, cx, x1, s), q(base, ctrlY, base, s)); s += 0.02f }
                }
                drawPath(done, Color(0xFFFFD27A), style = Stroke(3.dp.toPx(), cap = StrokeCap.Round))
                val sun = Offset(q(x0, cx, x1, t), q(base, ctrlY, base, t))
                drawCircle(Color(0x52FFD27A), 24.dp.toPx(), sun)
                drawCircle(Color(0xFFFFD27A), 10.dp.toPx(), sun)
            }
        }
        scene.sunrise?.plusDays(shift)?.let { Text("↑ " + hhmm(it.toInstant()), color = SkyTextSoft, fontSize = 12.sp, modifier = Modifier.offset(x(sunrise) - 24.dp, 158.dp)) }
        scene.sunset?.plusDays(shift)?.let { Text("↓ " + hhmm(it.toInstant()), color = SkyTextSoft, fontSize = 12.sp, modifier = Modifier.offset(x(sunset) - 24.dp, 158.dp)) }

        Text(title.uppercase(), color = SkyText, style = SkyTextStyle, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.6.sp, modifier = Modifier.offset(pad, 20.dp))
        Row(Modifier.align(Alignment.TopEnd).padding(top = 14.dp, end = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            allDay.take(3).forEach { e -> AllDayChip(e, st.tintOf(e), onSky = true, suffix = untilText(e, date, zone, currentLocale())) { onEvent(e) } }
            if (allDay.size > 3) Text(pluralStringResource(R.plurals.cal_more, allDay.size - 3, allDay.size - 3), color = SkyText, fontSize = 13.sp, modifier = Modifier.align(Alignment.CenterVertically))
        }
        rainSpans(scene.days, frame).firstOrNull()?.let { (a, b) ->
            val rx = x(a) + 14.dp
            val nowX = x(nowH)
            val clash = isToday && nowH in frame.h0..frame.h1 && rx > nowX - 140.dp && rx < nowX + 40.dp
            Row(Modifier.offset(if (clash) nowX + 38.dp else rx, 56.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Outlined.Umbrella, null, Modifier.size(16.dp), tint = SkyText)
                Text(
                    stringResource(R.string.cal_rain_span, "%02d".format(a.toInt() % 24), "%02d".format(b.toInt().coerceAtMost(24) % 24)),
                    color = SkyText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                )
            }
        }

        // Jetzt-Linie
        if (isToday && nowH in frame.h0..frame.h1) {
            Box(Modifier.offset(x(nowH) - 1.dp, 84.dp).width(2.dp).height(212.dp).background(Color.White.copy(alpha = 0.85f)))
            Box(Modifier.offset(x(nowH) - 28.dp, 56.dp).width(56.dp).height(24.dp).clip(RoundedCornerShape(12.dp)).background(Color.White), contentAlignment = Alignment.Center) {
                Text(hhmm(now), color = Ink, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }

        // Bahnen: je Person eine Zeile; was nicht neben den vorigen Termin passt, bekommt eine weitere Zeile
        // derselben Person (höchstens vier Zeilen insgesamt). Erst dann wird verschoben bzw. der Titel gekürzt.
        val timeStyle = LocalTextStyle.current.merge(TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Bold))
        val titleStyle = LocalTextStyle.current.merge(TextStyle(fontSize = 14.sp))
        val right = maxWidth - 8.dp
        val rows = layoutLanes(lanes, timed, maxRows = 4, right = right, personOf = { st.personOf(it)?.id }) { e ->
            val a = x(frame.hourOf(e.start)); val b = x(frame.hourOf(e.end))
            val tw = with(density) {
                measurer.measure(hhmm(e.start), timeStyle).size.width.toDp() + 6.dp + measurer.measure(e.title, titleStyle).size.width.toDp()
            }.plus(6.dp).coerceAtMost(260.dp)
            a to maxOf(tw + 24.dp, b - a)
        }
        val n = rows.size.coerceAtLeast(1)
        val top = 180.dp
        val step = if (n <= 1) 0.dp else minOf(38.dp, (270.dp - top) / (n - 1))
        val pillH = if (step in 1.dp..33.dp) 28.dp else 32.dp
        if (timed.isEmpty()) {
            Text(stringResource(R.string.cal_no_events), color = SkyTextSoft, style = SkyTextStyle, fontSize = 16.sp, modifier = Modifier.offset(pad, 214.dp))
        }
        if (timed.isNotEmpty()) rows.forEachIndexed { i, row ->
            val p = row.person
            val y = top + step * i
            Box(Modifier.offset(58.dp, y + pillH / 2).width(maxWidth - 78.dp).height(1.dp).background(Color.White.copy(alpha = 0.18f)))
            if (row.first) {
                Box(Modifier.offset(22.dp, y + (pillH - 28.dp) / 2).size(28.dp).clip(CircleShape).background(personFill(p)), contentAlignment = Alignment.Center) {
                    Text(p?.name?.take(1)?.uppercase() ?: "∗", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                }
            }
            row.items.forEach { (e, px, pw) ->
                Row(
                    Modifier.offset(px, y).width(pw).height(pillH).clip(RoundedCornerShape(16.dp)).background(tintPill(st.tintOf(e))).clickable { onEvent(e) }
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(hhmm(e.start), color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text(e.title, color = Ink, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        listOf(6, 9, 12, 15, 18, 21).forEach { h ->
            Text("%02d".format(h), color = SkyTextSoft, fontSize = 12.sp, modifier = Modifier.offset(x(h.toFloat()) - 8.dp, 304.dp))
        }
    }
}

// ------------------------------------------------------------------------------------------------
// Termin: nur lesen
// ------------------------------------------------------------------------------------------------

@Composable
fun EventDialog(st: CalendarState, e: CalEvent, onDismiss: () -> Unit) {
    val locale = currentLocale()
    val zone = ZoneId.systemDefault()
    val person = st.personOf(e)
    val cal = st.calendar(e.calendarId)
    RaumDialog(
        title = e.title.ifBlank { "–" }, onDismiss = onDismiss, width = 640.dp,
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_done)) } },
    ) {
        val day = DateTimeFormatter.ofPattern("EEE d. MMMM", locale)
        val whenText = if (e.allDay) {
            val last = e.endDate!!.minusDays(1)
            listOfNotNull(
                e.startDate!!.format(day),
                if (last != e.startDate) stringResource(R.string.cal_until, last.format(day)) else null,
                stringResource(R.string.cal_all_day),
            ).joinToString(" · ")
        } else {
            val s = e.start.atZone(zone); val en = e.end.atZone(zone)
            s.format(day) + " · " + hhmm(e.start) + (if (e.end.isAfter(e.start)) "–" + (if (en.toLocalDate() != s.toLocalDate()) en.format(day) + " " else "") + hhmm(e.end) else "")
        }
        Text(whenText, fontSize = 18.sp)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(28.dp).clip(CircleShape).background(personFill(person)), contentAlignment = Alignment.Center) {
                Text(person?.name?.take(1)?.uppercase() ?: "∗", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
            Text(listOfNotNull(person?.name ?: stringResource(R.string.cal_everyone), cal?.name).distinctBy { it.lowercase() }.joinToString(" · "), fontSize = 16.sp)
        }
        e.location?.let {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Outlined.Place, null, Modifier.size(20.dp))
                Text(it, fontSize = 16.sp)
            }
        }
        e.notes?.let { Text(it, fontSize = 15.sp, maxLines = 8, overflow = TextOverflow.Ellipsis, color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant) }
        Text(stringResource(R.string.cal_read_only, sourceName(st, e)), fontSize = 13.sp, color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
