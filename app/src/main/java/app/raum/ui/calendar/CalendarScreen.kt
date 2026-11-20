package app.raum.ui.calendar

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.raum.R
import app.raum.calendar.CalEvent
import app.raum.calendar.CalPerson
import app.raum.calendar.CalSourceKind
import app.raum.calendar.CalendarService
import app.raum.calendar.CalendarState
import app.raum.ui.components.RingTabSpec
import app.raum.ui.components.RingTabStrip
import app.raum.ui.components.WeatherIcon
import app.raum.ui.components.currentLocale
import app.raum.ui.components.formatTemperature
import app.raum.ui.household.rememberNow
import app.raum.ui.overview.LocalSkyScene
import app.raum.ui.overview.SkyChip
import app.raum.ui.theme.LocalGlass
import app.raum.ui.theme.SkyText
import app.raum.ui.theme.SkyTextSoft
import app.raum.ui.theme.SkyTextStyle
import app.raum.ui.theme.glass
import org.koin.compose.koinInject
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId

private const val ALL = "all"

/**
 * Kalender-Seite (Entwurf „Kalender: der Tag als Band auf dem Himmel“): oben die Personen als Ring-Leiste, darunter der
 * gewählte Tag als Himmelsband, unten die nächsten sechs Tage mit Wetter. Nur lesen.
 */
@Composable
fun CalendarScreen(onOpenSettings: () -> Unit, service: CalendarService = koinInject()) {
    val st by service.state.collectAsStateWithLifecycle()
    val scene = LocalSkyScene.current
    LaunchedEffect(Unit) { service.refreshSoon() }
    val zone = ZoneId.systemDefault()
    val now = rememberNow(30_000)
    val today = now.atZone(zone).toLocalDate()
    val locale = currentLocale()
    var who by rememberSaveable { mutableStateOf(ALL) }
    // Nicht gespeichert: wer die Seite wieder öffnet, sieht heute
    var picked by remember { mutableLongStateOf(today.toEpochDay()) }
    // Nach Mitternacht oder für vergangene Tage zurück auf heute
    val date = LocalDate.ofEpochDay(picked).takeIf { !it.isBefore(today) } ?: today
    var open by remember { mutableStateOf<CalEvent?>(null) }
    val people = st.config.people.filter { p -> st.config.calendars.any { it.personId == p.id && it.enabled } }
    if (who != ALL && people.none { it.id == who }) who = ALL

    fun matches(e: CalEvent): Boolean = who == ALL || st.personOf(e)?.id.let { it == null || it == who }

    Column(Modifier.fillMaxSize().padding(start = 8.dp, end = 24.dp, top = 20.dp, bottom = 24.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, bottom = 10.dp).heightIn(min = 136.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(stringResource(R.string.nav_calendar), style = SkyTextStyle, color = SkyText, fontSize = 56.sp, fontWeight = FontWeight.Light, letterSpacing = (-1.5).sp, lineHeight = 58.sp)
                if (st.active) SkyChip(Icons.Outlined.Cloud, SkyText, headline(st), height = 40)
            }
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                if (st.active && people.isNotEmpty()) PersonTabs(st, people, today, zone, who) { who = it }
            }
        }
        if (!st.active || scene == null) {
            EmptyCalendar(onOpenSettings)
            return@Column
        }
        val dayEvents = st.on(date, zone).filter(::matches)
        val lanes = run {
            val present = dayEvents.filter { !it.spansInto(date, zone) }.map { st.personOf(it) }.distinctBy { it?.id }
            val ordered = st.config.people.filter { p -> present.any { it?.id == p.id } } + present.filter { it == null }
            ordered.ifEmpty { listOf(people.firstOrNull { it.id == who }) }.take(4)
        }
        val title = when (date) {
            today -> stringResource(R.string.cal_today_long, dayTitle(date, locale))
            today.plusDays(1) -> stringResource(R.string.cal_tomorrow) + " · " + dayTitle(date, locale)
            else -> dayTitle(date, locale)
        }
        SkyDayBand(st, date, title, lanes, dayEvents, scene, now, onEvent = { open = it })

        Row(Modifier.padding(start = 12.dp, top = 20.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.cal_week).uppercase(), color = SkyText, style = SkyTextStyle, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.6.sp)
        }
        Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            // Heute vorne, damit man nach einem anderen Tag wieder zurückkommt
            (0..5).forEach { off ->
                val d = today.plusDays(off.toLong())
                DayCard(
                    st, d, st.on(d, zone).filter(::matches), scene.days.firstOrNull { it.date == d },
                    selected = d == date, locale = locale, label = if (off == 0) stringResource(R.string.cal_today) else shortDay(d, locale),
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                ) { picked = d.toEpochDay() }
            }
        }
    }
    open?.let { e -> EventDialog(st, e, onDismiss = { open = null }) }
}

@Composable
private fun headline(st: CalendarState): String {
    val sources = st.config.sources.filter { it.enabled }
    val names = buildList {
        if (sources.any { it.kind == CalSourceKind.ICLOUD }) add("iCloud")
        if (sources.any { it.kind == CalSourceKind.LINK && CalendarService.isGoogle(it.host) }) add("Google")
        if (sources.any { it.kind == CalSourceKind.LINK && !CalendarService.isGoogle(it.host) }) add(stringResource(R.string.cal_other_links))
    }
    val n = st.config.calendars.count { c -> c.enabled && sources.any { it.id == c.sourceId } }
    return (names + pluralStringResource(R.plurals.cal_count, n, n)).joinToString(" · ")
}

/** Ring = wie voll der Tag ist (Termine zwischen 6 und 23 Uhr). */
private fun busyShare(events: List<CalEvent>, date: LocalDate, zone: ZoneId): Float {
    val from = date.atStartOfDay(zone).plusHours(6).toInstant()
    val to = date.atStartOfDay(zone).plusHours(23).toInstant()
    val minutes = events.filter { !it.allDay }.sumOf { e ->
        val s = maxOf(e.start, from); val en = minOf(e.end, to)
        if (en.isAfter(s)) Duration.between(s, en).toMinutes() else 0L
    }
    return (minutes / (17f * 60f)).coerceIn(0.04f, 1f)
}

@Composable
private fun PersonTabs(st: CalendarState, people: List<CalPerson>, today: LocalDate, zone: ZoneId, who: String, onPick: (String) -> Unit) {
    val all = st.on(today, zone)
    val tabs = buildList {
        add(
            RingTabSpec(
                key = ALL, label = stringResource(R.string.cal_everyone), status = pluralStringResource(R.plurals.cal_today_count, all.size, all.size),
                icon = Icons.Outlined.Person, ring = busyShare(all, today, zone), ringColor = Color.White, ringColorSelected = Ink,
                coreContent = {
                    Box(Modifier.fillMaxSize().background(Color(0xFFF1F2F6)), contentAlignment = Alignment.Center) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            people.take(4).chunked(2).forEach { row ->
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) { row.forEach { p -> Box(Modifier.size(10.dp).clip(CircleShape).background(personFill(p))) } }
                            }
                        }
                    }
                },
            ),
        )
        people.forEach { p ->
            val mine = all.filter { st.personOf(it)?.id == p.id }
            add(
                RingTabSpec(
                    key = p.id, label = p.name, status = pluralStringResource(R.plurals.cal_today_count, mine.size, mine.size),
                    icon = Icons.Outlined.Person, ring = busyShare(mine, today, zone), ringColor = personFill(p), ringColorSelected = personDot(p),
                    coreContent = {
                        Box(Modifier.fillMaxSize().background(personFill(p)), contentAlignment = Alignment.Center) {
                            Text(p.name.take(1).uppercase(), color = Ink, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        }
                    },
                ),
            )
        }
    }
    RingTabStrip(tabs, who, stringResource(R.string.nav_calendar), onPick = onPick)
}

@Composable
private fun DayCard(
    st: CalendarState, date: LocalDate, events: List<CalEvent>, weather: app.raum.data.weather.DayForecast?,
    selected: Boolean, locale: java.util.Locale, label: String, modifier: Modifier, onClick: () -> Unit,
) {
    val g = LocalGlass.current
    val shape = RoundedCornerShape(28.dp)
    val bg = if (selected) Modifier.clip(shape).background(Color.White) else Modifier.glass(shape, g.glass, g.edge)
    val ink = if (selected) Ink else g.ink
    val soft = if (selected) Ink.copy(alpha = 0.62f) else g.soft
    Column(
        modifier.then(bg).clip(shape).clickable(onClick = onClick).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = ink, fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            weather?.let { w ->
                WeatherIcon(w.symbol, Modifier.size(22.dp))
                w.max?.let { Text(formatTemperature(it), color = ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 4.dp)) }
            }
        }
        val zone = ZoneId.systemDefault()
        val allDay = events.filter { it.spansInto(date, zone) }
        val timed = events.filter { !it.spansInto(date, zone) }
        val maxRows = 5
        var rows = 0
        allDay.take(2).forEach { e ->
            rows++
            Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(tintPill(st.tintOf(e))).padding(horizontal = 10.dp, vertical = 6.dp)) {
                Text(
                    listOfNotNull(e.title, untilText(e, date, zone, locale)).joinToString(" · "),
                    color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        timed.take(maxRows - rows).forEach { e ->
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Box(Modifier.padding(top = 6.dp).size(8.dp).clip(CircleShape).background(tintDot(st.tintOf(e))))
                Text(
                    buildString { append(hhmm(e.start)); append(' '); append(e.title) },
                    color = ink, fontSize = 14.sp, lineHeight = 19.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        val hidden = allDay.size.coerceAtMost(2).let { allDay.size - it } + (timed.size - (maxRows - rows).coerceAtLeast(0)).coerceAtLeast(0)
        if (hidden > 0) Text(pluralStringResource(R.plurals.cal_more, hidden, hidden), color = soft, fontSize = 13.sp)
        if (events.isEmpty()) Text(stringResource(R.string.cal_no_events), color = soft, fontSize = 13.sp)
    }
}

@Composable
private fun EmptyCalendar(onOpenSettings: () -> Unit) {
    val g = LocalGlass.current
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 560.dp).glass(RoundedCornerShape(32.dp), g.glass, g.edge).padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.size(72.dp).clip(CircleShape).background(Color(0xFFE3EEFB)), contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.CalendarMonth, null, Modifier.size(34.dp), tint = Color(0xFF3A78C2))
            }
            Text(stringResource(R.string.cal_empty_title), color = g.ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Text(stringResource(R.string.cal_empty_sub), color = g.soft, fontSize = 15.sp)
            Spacer(Modifier.height(4.dp))
            Box(
                Modifier.height(52.dp).clip(RoundedCornerShape(26.dp)).background(g.ink).clickable(onClick = onOpenSettings).padding(horizontal = 24.dp),
                contentAlignment = Alignment.Center,
            ) { Text(stringResource(R.string.cal_open_settings), color = if (g.dark) Ink else Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
        }
    }
}
