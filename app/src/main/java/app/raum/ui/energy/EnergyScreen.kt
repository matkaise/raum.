package app.raum.ui.energy

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.ElectricCar
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.HomeWork
import androidx.compose.material.icons.outlined.Power
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.StopCircle
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.raum.R
import app.raum.energy.ChargeAction
import app.raum.energy.ChargeSession
import app.raum.energy.ChargeStats
import app.raum.energy.ChargeStatsRange
import app.raum.energy.EnergyRange
import app.raum.energy.EnergyService
import app.raum.energy.EnergyState
import app.raum.energy.MeterSeries
import app.raum.energy.SolarRange
import app.raum.energy.SolarSeries
import app.raum.energy.WallboxReply
import app.raum.ui.components.RingTabSpec
import app.raum.ui.components.RingTabStrip
import app.raum.ui.household.ActionButton
import app.raum.ui.household.HcColors
import app.raum.ui.household.Segmented
import app.raum.ui.theme.LocalGlass
import app.raum.ui.theme.SkyText
import app.raum.ui.theme.SkyTextSoft
import app.raum.ui.theme.SkyTextStyle
import app.raum.ui.theme.glass
import java.text.NumberFormat
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import org.koin.compose.koinInject

private val Ink = Color(0xFF10131F)
private val ChargeGreen = Color(0xFF2F8F5B)
private val ChargeGreenInk = Color(0xFF1F6B42)
private val CheapAmber = Color(0xFFE9A659)
private val CheapBar = Color(0xFFD9862F)
private val CheapText = Color(0xFFA9611C)
private val NormalBar = Color(0xFF4C6C8C)
private val CarBar = Color(0xFF3E9E68)
private val SunBar = Color(0xFFE0952F)
private val SunGrid = Color(0xFFE0952F).copy(alpha = 0.32f)

// Fürs Hochrechnen der Ladezeit – dieselben Werte wie im Wallbox-Ablauf (Model Y RWD, 57,5 kWh, 91 % Wirkungsgrad)
private const val BATTERY_KWH = 57.5
private const val CHARGE_EFFICIENCY = 0.91

/**
 * „Energie“ (Entwurf „raum. Energie“): oben rechts der Umschalter Auto / Wohnung wie bei Räume und Haushalt.
 * Auto: 3D-Modell, dessen Lack sich mit dem Akkustand grün füllt, rechts Ladeplan, Spartarif und Laden.
 * Wohnung: Stromverbrauch als Balken (heute, 7 Tage, 30 Tage, Jahr).
 */
@Composable
fun EnergyScreen(onOpenSettings: () -> Unit, service: EnergyService = koinInject()) {
    val st by service.state.collectAsStateWithLifecycle()
    var view by rememberSaveable { mutableStateOf(if (st.wallboxConfigured) "car" else "home") }
    // Im Auto-Tab: „Jetzt“ oder „Statistik“ (die Statistik kommt aus dem Zähler-Sammler)
    var carStats by rememberSaveable { mutableStateOf(false) }
    if (!st.meterConfigured) carStats = false
    if (!st.wallboxConfigured && view == "car") view = "home"
    if (!st.meterConfigured && view != "car" && st.wallboxConfigured) view = "car"
    LaunchedEffect(Unit) { service.refresh() }
    LaunchedEffect(Unit) { while (true) { service.ensureMeter(EnergyRange.TODAY); service.ensureSolar(SolarRange.TODAY); delay(60_000) } }

    val locale = LocalConfiguration.current.locales[0]
    val carName = st.carName.ifBlank { stringResource(R.string.energy_car_default) }
    val wb = st.wallbox

    Column(Modifier.fillMaxSize().padding(start = 8.dp, end = 24.dp, top = 20.dp, bottom = 24.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, bottom = 18.dp),
            verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Column(Modifier.widthIn(min = 220.dp, max = 420.dp)) {
                Text(stringResource(R.string.nav_energy), style = SkyTextStyle, color = SkyText, fontSize = 56.sp, fontWeight = FontWeight.Light, letterSpacing = (-1.5).sp, lineHeight = 58.sp)
                Text(headline(wb), style = SkyTextStyle, color = SkyTextSoft, fontSize = 17.sp, lineHeight = 22.sp, maxLines = 2, modifier = Modifier.padding(top = 8.dp))
            }
            Spacer(Modifier.weight(1f))
            val tabs = buildList {
                if (st.wallboxConfigured) {
                    val soc = wb?.tesla?.soc
                    add(RingTabSpec(
                        "car", carName, carTabStatus(wb, locale), Icons.Outlined.ElectricCar,
                        ring = soc?.let { (it / 100).toFloat() }, ringColor = Color(0xFF7BE3A6), ringColorSelected = ChargeGreen,
                        active = wb?.wallbox?.charging == true, accentOn = ChargeGreenInk, accentOff = Color(0xFFC8F3D2),
                        badge = st.wallboxError && wb == null,
                    ))
                }
                if (st.meterConfigured) {
                    val today = st.meter[EnergyRange.TODAY]
                    add(RingTabSpec(
                        "home", stringResource(R.string.energy_home), today?.let { stringResource(R.string.energy_home_today, fmt(it.total, 1, locale)) } ?: "–",
                        Icons.Outlined.HomeWork,
                    ))
                    val sun = st.solar[SolarRange.TODAY]
                    add(RingTabSpec(
                        "sun", stringResource(R.string.energy_sun), sun?.let { stringResource(R.string.energy_home_today, fmt(it.generationKwh, 1, locale)) } ?: "–",
                        Icons.Outlined.WbSunny, active = (wb?.automation?.solarLive?.estPvKw ?: 0.0) >= 0.5,
                    ))
                }
            }
            if (tabs.size > 1) RingTabStrip(tabs, view, stringResource(R.string.energy_choose)) { view = it }
        }
        val panel = Modifier.weight(1f).fillMaxWidth()
        when {
            !st.active -> EmptyEnergy(onOpenSettings, panel)
            view == "car" && carStats -> ChargeStatsPanel(st, carName, service, locale, panel) { carStats = it }
            view == "car" -> CarPanel(st, carName, service, locale, panel) { carStats = it }
            view == "sun" && st.meterConfigured -> SunPanel(st, service, locale, panel)
            else -> HomePanel(st, carName, service, locale, panel)
        }
    }
}

@Composable
private fun headline(wb: WallboxReply?): String = when {
    wb == null -> stringResource(R.string.nav_energy_sub)
    wb.automation.inCheapWindow -> stringResource(R.string.energy_headline_cheap, hour(wb.automation.cheapHours.last + 1))
    else -> stringResource(R.string.energy_headline_normal, hour(wb.automation.cheapHours.first))
}

private fun hour(h: Int) = "%02d:00".format(h % 24)

@Composable
private fun carTabStatus(wb: WallboxReply?, locale: Locale): String {
    if (wb == null) return "–"
    val soc = wb.tesla.soc?.let { socText(it, wb.tesla.socEstimated) }
    val state = when {
        wb.wallbox.charging -> stringResource(R.string.energy_tab_charging)
        wb.wallbox.pluggedIn -> stringResource(R.string.energy_tab_plugged)
        wb.tesla.navigation.active -> stringResource(R.string.energy_tab_coming_home, wb.tesla.navigation.etaTime ?: "")
        else -> stringResource(R.string.energy_tab_away)
    }
    return listOfNotNull(soc, state).joinToString(" · ")
}

private fun socText(soc: Double, estimated: Boolean) = (if (estimated) "~" else "") + soc.roundToInt() + " %"

private fun fmt(v: Double, decimals: Int, locale: Locale): String =
    NumberFormat.getNumberInstance(locale).apply { minimumFractionDigits = decimals; maximumFractionDigits = decimals }.format(v)

@Composable
private fun EmptyEnergy(onOpenSettings: () -> Unit, modifier: Modifier) {
    val g = LocalGlass.current
    Column(modifier.glass(RoundedCornerShape(36.dp), g.glassStrong, g.edge).padding(40.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Outlined.Bolt, null, Modifier.size(48.dp), tint = g.soft)
        Text(stringResource(R.string.energy_empty), color = g.ink, fontSize = 18.sp, modifier = Modifier.padding(top = 12.dp))
        Spacer(Modifier.height(16.dp))
        ActionButton(stringResource(R.string.settings_energy), Icons.Outlined.Power, g.chip, g.ink, Modifier.width(280.dp), height = 52.dp, onClick = onOpenSettings)
    }
}

// --- Auto -----------------------------------------------------------------------------------

@Composable
private fun CarPanel(st: EnergyState, carName: String, service: EnergyService, locale: Locale, modifier: Modifier, onStats: (Boolean) -> Unit) {
    val g = LocalGlass.current
    val wb = st.wallbox
    // Rechts nur, solange geladen wird – sonst bekommt das Auto die ganze Breite
    val charging = wb?.wallbox?.charging == true
    Row(modifier.glass(RoundedCornerShape(36.dp), g.glassStrong, g.edge).padding(horizontal = 28.dp, vertical = 24.dp), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
        Column(Modifier.weight(1f).fillMaxHeight()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Icon(Icons.Outlined.ElectricCar, null, Modifier.size(28.dp), tint = g.ink)
                Column(Modifier.weight(1f)) {
                    Text(carName, color = g.ink, fontSize = 24.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                    Text(stringResource(R.string.energy_wallbox_sub), color = g.soft, fontSize = 14.sp, maxLines = 1)
                }
                StatusPill(st)
                if (st.meterConfigured) CarPartSwitch(stats = false, onStats)
            }
            if (wb == null) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (st.wallboxError) Text(stringResource(R.string.energy_wallbox_unreachable), color = g.warn, fontSize = 16.sp)
                    else CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 3.dp)
                }
                return@Column
            }
            val soc = wb.tesla.soc
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                // Weicher Schatten unter dem Auto – Filament zeichnet keinen Boden
                Canvas(Modifier.fillMaxSize()) {
                    val cx = size.width * 0.5f; val cy = size.height * 0.74f
                    drawOval(
                        Brush.radialGradient(listOf(Ink.copy(alpha = 0.22f), Color.Transparent), center = Offset(cx, cy), radius = size.width * 0.36f),
                        topLeft = Offset(cx - size.width * 0.36f, cy - size.height * 0.08f), size = Size(size.width * 0.72f, size.height * 0.16f),
                    )
                }
                CarView(CarLook(wb.wallbox.pluggedIn, wb.wallbox.charging), Modifier.fillMaxSize())
                if (wb.tesla.navigation.active && !wb.wallbox.pluggedIn) ComingHome(carName, wb, locale, Modifier.align(Alignment.TopStart).padding(top = 8.dp))
            }
            // Unten links Akkustand und Balken mit Ladeziel, rechts (nicht beim Laden) der Knopf
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text(soc?.let { socText(it, wb.tesla.socEstimated) } ?: "–", color = g.ink, fontSize = 56.sp, fontWeight = FontWeight.Light, lineHeight = 58.sp)
                        Text(socNote(wb), color = g.soft, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(bottom = 8.dp))
                    }
                    if (soc != null) {
                        val target = wb.chargeTarget
                        val label = wb.chargeTargetReason?.let { stringResource(R.string.energy_target_reason, target, it) }
                            ?: stringResource(R.string.energy_target, target)
                        BatteryBar(soc, target, label, charging, Modifier.padding(top = 10.dp))
                    }
                }
                if (!charging && wb.wallbox.pluggedIn) ChargeButton(st, wb, service, Modifier.width(390.dp))
            }
        }
        if (charging) CarControls(st, wb, service, locale, Modifier.width(390.dp).fillMaxHeight())
    }
}

/** Dunkles Band über dem Auto, solange das Navi nach Hause führt. */
@Composable
private fun ComingHome(name: String, wb: WallboxReply, locale: Locale, modifier: Modifier) {
    val nav = wb.tesla.navigation
    Row(
        modifier.clip(RoundedCornerShape(28.dp)).background(Ink).padding(start = 12.dp, end = 22.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Home, null, Modifier.size(22.dp), tint = Color.White)
        }
        Column {
            Text(stringResource(R.string.energy_coming_home, name, nav.etaTime ?: ""), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Medium, maxLines = 1)
            comingHomeSub(wb, locale)?.let { Text(it, color = Color.White.copy(alpha = 0.72f), fontSize = 14.sp, maxLines = 1) }
        }
    }
}

/** „in 12 Min. · noch 9,4 km“ – was davon bekannt ist. */
@Composable
private fun comingHomeSub(wb: WallboxReply, locale: Locale): String? {
    val nav = wb.tesla.navigation
    return listOfNotNull(
        nav.etaMinutes?.let { stringResource(R.string.energy_coming_home_minutes, it.roundToInt().coerceAtLeast(0)) },
        nav.distanceKm?.let { stringResource(R.string.energy_coming_home_km, fmt(it, if (it < 10) 1 else 0, locale)) },
    ).joinToString(" · ").ifEmpty { null }
}

@Composable
private fun StatusPill(st: EnergyState) {
    val wb = st.wallbox
    val locale = LocalConfiguration.current.locales[0]
    val (text, bg, ink, dot) = when {
        wb == null -> Quad(stringResource(if (st.wallboxError) R.string.energy_status_unknown else R.string.energy_loading), Ink.copy(alpha = 0.07f), Ink, Ink.copy(alpha = 0.4f))
        st.busy == ChargeAction.START && !wb.wallbox.charging -> Quad(stringResource(R.string.energy_starting), ChargeGreen.copy(alpha = 0.12f), ChargeGreenInk, ChargeGreen)
        st.busy == ChargeAction.STOP && wb.wallbox.charging -> Quad(stringResource(R.string.energy_stopping), Ink.copy(alpha = 0.07f), Ink, Ink.copy(alpha = 0.45f))
        !wb.wallbox.online -> Quad(stringResource(R.string.energy_status_offline), Color(0xFFB3261E).copy(alpha = 0.1f), Color(0xFFB3261E), Color(0xFFB3261E))
        wb.wallbox.problem || wb.wallbox.status == "Faulted" -> Quad(stringResource(R.string.energy_status_fault), Color(0xFFB3261E).copy(alpha = 0.1f), Color(0xFFB3261E), Color(0xFFB3261E))
        wb.wallbox.charging -> Quad(stringResource(R.string.energy_status_charging, fmt(wb.wallbox.powerKw, 1, locale) + " kW"), ChargeGreen.copy(alpha = 0.16f), ChargeGreenInk, ChargeGreen)
        // „SuspendedEV“ heißt nur: das Auto nimmt gerade keinen Strom – beim Start ein paar Sekunden ganz normal.
        // „Voll“ nur, wenn der Akku wirklich am Ladelimit ist.
        wb.wallbox.status == "SuspendedEV" && (wb.tesla.soc ?: 0.0) >= wb.tesla.chargeLimit - 1 ->
            Quad(stringResource(R.string.energy_status_full), ChargeGreen.copy(alpha = 0.12f), ChargeGreenInk, ChargeGreen)
        wb.wallbox.status == "SuspendedEV" -> Quad(stringResource(R.string.energy_status_waiting_car), ChargeGreen.copy(alpha = 0.12f), ChargeGreenInk, ChargeGreen)
        wb.wallbox.pluggedIn -> Quad(stringResource(R.string.energy_status_plugged), ChargeGreen.copy(alpha = 0.12f), ChargeGreenInk, ChargeGreen)
        wb.tesla.navigation.active -> Quad(stringResource(R.string.energy_status_coming_home), Ink.copy(alpha = 0.07f), Ink, ChargeGreen)
        else -> Quad(stringResource(R.string.energy_status_unplugged), Ink.copy(alpha = 0.07f), Ink, Ink.copy(alpha = 0.45f))
    }
    Row(Modifier.height(36.dp).clip(RoundedCornerShape(18.dp)).background(bg).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(dot))
        Text(text, color = ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

private data class Quad(val a: String, val b: Color, val c: Color, val d: Color)

@Composable
private fun socNote(wb: WallboxReply): String {
    val t = wb.tesla
    if (t.soc == null) return stringResource(R.string.energy_soc_unknown)
    val at = t.socReportedAt ?: t.socUpdatedAt
    return when {
        t.fromCar && !t.socEstimated -> at?.let { stringResource(R.string.energy_soc_live, it) } ?: stringResource(R.string.energy_soc_live_plain)
        t.fromCar -> at?.let { stringResource(R.string.energy_soc_estimated_from_car, it) } ?: stringResource(R.string.energy_soc_estimated_plain)
        else -> stringResource(R.string.energy_soc_estimated_plain)
    }
}

@Composable
private fun CarControls(st: EnergyState, wb: WallboxReply?, service: EnergyService, locale: Locale, modifier: Modifier) {
    val g = LocalGlass.current
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (wb == null) return@Column
        val w = wb.wallbox
        when {
            // Lädt gerade: Leistung groß, darunter geladen und Dauer
            w.charging -> {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(26.dp)).background(ChargeGreen.copy(alpha = 0.13f)).padding(horizontal = 22.dp, vertical = 20.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.size(10.dp).clip(CircleShape).background(ChargeGreen))
                        Text(stringResource(R.string.energy_charging_now).uppercase(), color = if (g.dark) Color(0xFFC8F3D2) else ChargeGreenInk, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp)
                    }
                    // Home Assistant meldet die Leistung erst ein, zwei Minuten nach dem Start – bis dahin nicht „0 kW“ zeigen
                    val measuring = w.powerKw < 0.1
                    Row(verticalAlignment = Alignment.Bottom, modifier = Modifier.padding(top = 8.dp)) {
                        Text(if (measuring) "–" else fmt(w.powerKw, 1, locale), color = g.ink, fontSize = 48.sp, fontWeight = FontWeight.Light, lineHeight = 50.sp)
                        Text(" kW", color = g.soft, fontSize = 20.sp, modifier = Modifier.padding(bottom = 6.dp))
                    }
                    val note = if (measuring) stringResource(R.string.energy_power_pending) else fullAt(wb)
                    note?.let { Text(it, color = g.soft, fontSize = 14.sp, modifier = Modifier.padding(top = 4.dp)) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    // Nur diese Ladung – nicht die Summe seit dem Einstecken (ältere Antworten ohne die Felder: die Summe)
                    val kwh = w.runKwh ?: w.totalPlugKwh
                    val minutes = w.runDurationMin ?: w.sessionDurationMin
                    Fact(
                        stringResource(R.string.energy_charged), (if (w.energyEstimated) "~" else "") + fmt(kwh, 1, locale) + " kWh",
                        if (w.energyEstimated) stringResource(R.string.energy_charged_estimated) else null, Modifier.weight(1f),
                    )
                    val since = w.runStartedAt ?: LocalTime.now().minusMinutes(minutes.toLong()).format(DateTimeFormatter.ofPattern("HH:mm"))
                    Fact(stringResource(R.string.energy_duration), duration(minutes), stringResource(R.string.energy_since, since), Modifier.weight(1f))
                }
            }
        }
        Spacer(Modifier.weight(1f))
        ChargeButton(st, wb, service, Modifier.fillMaxWidth())
    }
}

/** Großer Knopf: Jetzt laden / Laden stoppen, darunter ein Hinweis, wenn die Wallbox nicht reagiert hat. */
@Composable
private fun ChargeButton(st: EnergyState, wb: WallboxReply, service: EnergyService, modifier: Modifier) {
    val g = LocalGlass.current
    val w = wb.wallbox
    Column(modifier) {
        val busy = st.busy == ChargeAction.START || st.busy == ChargeAction.STOP
        val btn = Modifier.fillMaxWidth()
        when {
            busy -> ActionButton(
                stringResource(if (st.busy == ChargeAction.START) R.string.energy_starting else R.string.energy_stopping),
                Icons.Outlined.Schedule, g.chip, g.soft, btn, height = 72.dp, enabled = false,
            ) {}
            w.charging -> ActionButton(stringResource(R.string.energy_stop), Icons.Outlined.StopCircle, Ink, Color.White, btn, height = 72.dp) { service.command(ChargeAction.STOP) }
            else -> ActionButton(stringResource(R.string.energy_start), Icons.Outlined.Bolt, HcColors.Coffee, Color(0xFF1F1206), btn, height = 72.dp, enabled = w.online) { service.command(ChargeAction.START) }
        }
        if (st.failed == ChargeAction.START || st.failed == ChargeAction.STOP) {
            Text(stringResource(R.string.energy_failed), color = g.warn, fontSize = 13.sp, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
        }
    }
}

/** „bis 80 % · ca. 12:10“ bzw. „voll ca. 14:20“ – aus Akkustand, Ladeziel und Leistung hochgerechnet. */
@Composable
private fun fullAt(wb: WallboxReply): String? {
    val soc = wb.tesla.soc ?: return null
    val target = wb.chargeTarget
    if (wb.wallbox.powerKw < 0.3 || soc >= target) return null
    val hours = (target - soc) / 100.0 * BATTERY_KWH / CHARGE_EFFICIENCY / wb.wallbox.powerKw
    val at = LocalTime.now().plusMinutes((hours * 60).roundToInt().toLong()).format(DateTimeFormatter.ofPattern("HH:mm"))
    return if (target >= 100) stringResource(R.string.energy_soc_full_at, at) else stringResource(R.string.energy_until_target, target, at)
}

/**
 * Akku als Balken: grün bis zum Akkustand, ein Strich beim Ladeziel mit Beschriftung darüber. Beim Laden zeigt ein
 * laufendes Streifenstück, was bis zum Ziel noch fehlt. Die Streifen bewegen sich nur im Zeichnen, ohne Neuaufbau.
 */
@Composable
private fun BatteryBar(soc: Double, target: Int, label: String, charging: Boolean, modifier: Modifier) {
    val g = LocalGlass.current
    val level = (soc / 100).toFloat().coerceIn(0f, 1f)
    val goal = (target / 100f).coerceIn(0f, 1f)
    val phase = if (charging) {
        rememberInfiniteTransition(label = "battery").animateFloat(0f, 1f, infiniteRepeatable(tween(1200, easing = LinearEasing)), label = "stripes")
    } else null
    val track = g.ink.copy(alpha = 0.08f)
    val marker = g.ink
    Column(modifier.fillMaxWidth()) {
        // Beschriftung endet am Strich (rechte Hälfte) oder beginnt dort (linke Hälfte)
        if (goal >= 0.5f) {
            Box(Modifier.fillMaxWidth(goal), contentAlignment = Alignment.CenterEnd) {
                Text(label, color = g.ink, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
            }
        } else {
            Row(Modifier.fillMaxWidth()) {
                Spacer(Modifier.fillMaxWidth(goal))
                Text(label, color = g.ink, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
            }
        }
        Canvas(Modifier.fillMaxWidth().height(28.dp).padding(top = 4.dp)) {
            val h = 16.dp.toPx(); val top = (size.height - h) / 2f
            val r = CornerRadius(h / 2f)
            val w = size.width
            drawRoundRect(track, Offset(0f, top), Size(w, h), r)
            if (level > 0f) {
                drawRoundRect(
                    Brush.horizontalGradient(listOf(BatteryDeep, BatteryLight), 0f, w * level),
                    Offset(0f, top), Size(w * level, h), r,
                )
            }
            val p = phase?.value
            if (p != null && goal > level) {
                // Was bis zum Ziel fehlt: helles Grün mit wandernden Schrägstreifen
                val x0 = w * level; val x1 = w * goal
                val clip = Path().apply { addRoundRect(RoundRect(Rect(x0, top, x1, top + h), topRight = r, bottomRight = r)) }
                clipPath(clip) {
                    drawRect(BatteryLight.copy(alpha = 0.22f), Offset(x0, top), Size(x1 - x0, h))
                    val step = 12.dp.toPx()
                    var x = x0 - h - step + p * step
                    while (x < x1) {
                        drawLine(BatteryLight.copy(alpha = 0.6f), Offset(x, top + h), Offset(x + h, top), strokeWidth = 5.dp.toPx())
                        x += step
                    }
                }
            }
            val mx = (w * goal).coerceIn(1.dp.toPx(), w - 1.dp.toPx())
            drawRoundRect(marker, Offset(mx - 1.dp.toPx(), 0f), Size(2.dp.toPx(), size.height), CornerRadius(1.dp.toPx()))
        }
    }
}

private val BatteryDeep = Color(0xFF2A7F51)
private val BatteryLight = Color(0xFF46B977)

private fun duration(min: Int): String = if (min < 60) "$min min" else "${min / 60} h %02d".format(min % 60)

@Composable
private fun Fact(label: String, value: String, sub: String?, modifier: Modifier) {
    val g = LocalGlass.current
    Column(modifier.clip(RoundedCornerShape(18.dp)).background(g.chip).padding(horizontal = 16.dp, vertical = 14.dp)) {
        Text(label.uppercase(), color = g.soft, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp, maxLines = 1)
        Text(value, color = g.ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.padding(top = 4.dp))
        sub?.let { Text(it, color = g.soft, fontSize = 12.sp, maxLines = 1) }
    }
}

// --- Wohnung --------------------------------------------------------------------------------

@Composable
private fun HomePanel(st: EnergyState, carName: String, service: EnergyService, locale: Locale, modifier: Modifier) {
    val g = LocalGlass.current
    var range by rememberSaveable { mutableStateOf(EnergyRange.TODAY) }
    // „Mit Auto“: was die Wallbox geladen hat, gestapelt auf den Verbrauch der Wohnung (nicht für „heute“)
    var withCar by rememberSaveable { mutableStateOf(false) }
    val showCar = withCar && range != EnergyRange.TODAY
    LaunchedEffect(range) { service.ensureMeter(range) }
    LaunchedEffect(range, showCar) { if (showCar) service.ensureCarMeter(range) }
    val series = st.meter[range]
    val car = if (showCar) st.carMeter[range] else null
    Column(modifier.glass(RoundedCornerShape(36.dp), g.glassStrong, g.edge).padding(horizontal = 28.dp, vertical = 24.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Icon(Icons.Outlined.HomeWork, null, Modifier.size(28.dp), tint = g.ink)
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.energy_home), color = g.ink, fontSize = 24.sp, fontWeight = FontWeight.Medium)
                Text(stringResource(R.string.energy_home_sub), color = g.soft, fontSize = 14.sp)
            }
            val ranges = EnergyRange.entries
            Segmented(ranges.map { stringResource(rangeLabel(it)) }, ranges.indexOf(range), Modifier.width(440.dp)) { range = ranges[it] }
        }
        Row(Modifier.weight(1f).fillMaxWidth().padding(top = 20.dp), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
            Column(Modifier.weight(1f).fillMaxHeight()) {
                when {
                    series == null && st.meterError -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { Text(stringResource(R.string.energy_meter_error), color = g.warn, fontSize = 16.sp) }
                    series == null || (showCar && car == null) -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 3.dp) }
                    else -> {
                        val total = series.total + (car?.total ?: 0.0)
                        Row(verticalAlignment = Alignment.Bottom) {
                            Column(Modifier.weight(1f)) {
                                BigNumber(total, "kWh", locale)
                                val sub = if (car != null) stringResource(R.string.energy_home_and_car, fmt(series.total, 1, locale), carName, fmt(car.total, 1, locale)) else rangeSub(series, locale)
                                Text(sub, color = g.soft, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (range != EnergyRange.TODAY) CarToggle(carName, withCar) { withCar = !withCar }
                                Legend(buildList {
                                    if (range == EnergyRange.TODAY) { add(CheapBar to stringResource(R.string.energy_cheap_rate)); add(NormalBar to stringResource(R.string.energy_normal_rate)) }
                                    if (car != null) { add(NormalBar to stringResource(R.string.energy_home)); add(CarBar to carName) }
                                    else if (series.bars.any { it.ghost != null }) add(Ink.copy(alpha = 0.16f) to if (range == EnergyRange.YEAR) (series.start.year - 1).toString() else stringResource(R.string.energy_yesterday))
                                })
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        BarChart(homeChart(series, car, locale), locale, Modifier.fillMaxWidth().height(280.dp))
                    }
                }
            }
            Column(Modifier.width(300.dp).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (series != null) {
                    if (car != null) {
                        Tile(stringResource(R.string.energy_home), fmt(series.total, 1, locale))
                        Tile(stringResource(R.string.energy_car_charged, carName), fmt(car.total, 1, locale), dot = CarBar)
                        if (range == EnergyRange.YEAR) Tile(stringResource(R.string.energy_car_prev_year, carName, series.start.year - 1), car.previousTotal?.let { fmt(it, 0, locale) } ?: "–")
                        else {
                            val all = series.total + car.total
                            Tile(stringResource(R.string.energy_car_share, carName), if (all > 0) (car.total / all * 100).roundToInt().toString() else "–", unit = "%")
                        }
                    } else tiles(series, locale).forEach { (k, v) -> Tile(k, v) }
                }
                Spacer(Modifier.weight(1f))
                series?.lastMeasurement?.let { LastMeasurement(it) }
                FetchButton(st, service)
            }
        }
    }
}

@Composable
private fun BigNumber(v: Double, unit: String, locale: Locale) {
    val g = LocalGlass.current
    Row(verticalAlignment = Alignment.Bottom) {
        Text(fmt(v, if (v >= 100) 0 else if (v >= 10) 1 else 2, locale), color = g.ink, fontSize = 56.sp, fontWeight = FontWeight.Light, lineHeight = 58.sp)
        Text(" $unit", color = g.soft, fontSize = 20.sp, modifier = Modifier.padding(bottom = 8.dp))
    }
}

@Composable
private fun LastMeasurement(at: java.time.LocalDateTime) {
    val g = LocalGlass.current
    Text(stringResource(R.string.energy_last_measurement, at.format(DateTimeFormatter.ofPattern(if (at.toLocalDate() == LocalDate.now()) "HH:mm" else "d.M. HH:mm"))), color = g.soft, fontSize = 13.sp)
}

@Composable
private fun FetchButton(st: EnergyState, service: EnergyService) {
    val g = LocalGlass.current
    ActionButton(
        stringResource(if (st.syncing) R.string.energy_fetching else R.string.energy_fetch_now), Icons.Outlined.Refresh, g.chip, g.ink,
        Modifier.fillMaxWidth(), height = 52.dp, enabled = !st.syncing,
    ) { service.syncMeter() }
}

/** Schalter „Mit Tessi“ über dem Diagramm. */
@Composable
private fun CarToggle(name: String, on: Boolean, onClick: () -> Unit) {
    val g = LocalGlass.current
    val bg = if (on) Ink else Color.Transparent
    val ink = if (on) Color.White else g.ink
    Row(
        Modifier.height(40.dp).clip(RoundedCornerShape(20.dp)).background(bg)
            .then(if (on) Modifier else Modifier.border(1.dp, g.ink.copy(alpha = 0.18f), RoundedCornerShape(20.dp)))
            .clickable(onClick = onClick).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Outlined.ElectricCar, null, Modifier.size(18.dp), tint = ink)
        Text(stringResource(R.string.energy_with_car, name), color = ink, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

private fun rangeLabel(r: EnergyRange) = when (r) {
    EnergyRange.TODAY -> R.string.energy_range_today
    EnergyRange.WEEK -> R.string.energy_range_week
    EnergyRange.MONTH -> R.string.energy_range_month
    EnergyRange.YEAR -> R.string.energy_range_year
}

@Composable
private fun rangeSub(s: MeterSeries, locale: Locale): String {
    val today = LocalDate.now()
    return when (s.range) {
        EnergyRange.TODAY -> {
            val last = s.lastMeasurement?.takeIf { it.toLocalDate() == today }
            val base = last?.let { stringResource(R.string.energy_until, it.format(DateTimeFormatter.ofPattern("HH:mm"))) } ?: stringResource(R.string.energy_range_today)
            listOfNotNull(base, s.previousTotal?.let { stringResource(R.string.energy_yesterday_total, fmt(it, 2, locale)) }).joinToString(" · ")
        }
        EnergyRange.WEEK, EnergyRange.MONTH -> {
            val f = DateTimeFormatter.ofPattern("d. MMM", locale)
            "${s.start.format(f)} – ${today.format(f)}"
        }
        EnergyRange.YEAR -> listOfNotNull(
            stringResource(R.string.energy_year_so_far, s.start.year),
            s.previousTotal?.let { stringResource(R.string.energy_prev_year_total, s.start.year - 1, fmt(it, 0, locale)) },
        ).joinToString(" · ")
    }
}

@Composable
private fun tiles(s: MeterSeries, locale: Locale): List<Pair<String, String>> {
    val dayF = DateTimeFormatter.ofPattern("d.M.", locale)
    return when (s.range) {
        EnergyRange.TODAY -> listOf(
            stringResource(R.string.energy_normal_rate) to (s.normalKwh?.let { fmt(it, 2, locale) } ?: "–"),
            stringResource(R.string.energy_cheap_rate) to (s.cheapKwh?.let { fmt(it, 2, locale) } ?: "–"),
            stringResource(R.string.energy_yesterday) to (s.previousTotal?.let { fmt(it, 2, locale) } ?: "–"),
        )
        EnergyRange.WEEK, EnergyRange.MONTH -> listOf(
            stringResource(R.string.energy_avg_day) to (s.averagePerDay?.let { fmt(it, 1, locale) } ?: "–"),
            (s.maxDay?.let { stringResource(R.string.energy_max_day, it.first.format(dayF)) } ?: stringResource(R.string.energy_max_day, "")) to (s.maxDay?.let { fmt(it.second, 1, locale) } ?: "–"),
            (s.minDay?.let { stringResource(R.string.energy_min_day, it.first.format(dayF)) } ?: stringResource(R.string.energy_min_day, "")) to (s.minDay?.let { fmt(it.second, 1, locale) } ?: "–"),
        )
        EnergyRange.YEAR -> listOf(
            stringResource(R.string.energy_avg_day) to (s.averagePerDay?.let { fmt(it, 1, locale) } ?: "–"),
            (s.maxMonth?.let { stringResource(R.string.energy_max_month, java.time.Month.of(it.first).getDisplayName(TextStyle.SHORT, locale)) } ?: stringResource(R.string.energy_max_month, "")) to (s.maxMonth?.let { fmt(it.second, 0, locale) } ?: "–"),
            stringResource(R.string.energy_prev_year, s.start.year - 1) to (s.previousTotal?.let { fmt(it, 0, locale) } ?: "–"),
        )
    }
}

@Composable
private fun Tile(label: String, value: String, unit: String = "kWh", sub: String? = null, dot: Color? = null, background: Color? = null, compact: Boolean = false) {
    val g = LocalGlass.current
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(background ?: g.chip).padding(horizontal = 18.dp, vertical = if (compact) 9.dp else 14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            dot?.let { Box(Modifier.size(9.dp).clip(CircleShape).background(it)) }
            Text(label.uppercase(), color = g.soft, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Row(verticalAlignment = Alignment.Bottom, modifier = Modifier.padding(top = 2.dp)) {
            Text(value, color = g.ink, fontSize = if (compact) 26.sp else 30.sp, fontWeight = FontWeight.Normal, lineHeight = if (compact) 30.sp else 36.sp)
            if (unit.isNotEmpty()) Text(" $unit", color = g.soft, fontSize = 15.sp, modifier = Modifier.padding(bottom = 5.dp))
        }
        sub?.let { Text(it, color = g.soft, fontSize = 13.sp, maxLines = 2) }
    }
}

@Composable
private fun Legend(items: List<Pair<Color, String>>) {
    val g = LocalGlass.current
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.padding(bottom = 6.dp)) {
        items.forEach { (c, t) ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(10.dp).clip(RoundedCornerShape(3.dp)).background(c)); Text(t, color = g.soft, fontSize = 13.sp)
            }
        }
    }
}

private fun niceCeil(v: Double): Double {
    if (v <= 0) return 1.0
    val e = 10.0.pow(kotlin.math.floor(log10(v)))
    for (m in doubleArrayOf(1.0, 1.2, 1.5, 2.0, 2.5, 3.0, 4.0, 5.0, 6.0, 8.0, 10.0)) if (m * e >= v) return m * e
    return ceil(v)
}

/** Ein Balken: unten [a], darauf gestapelt [b], dahinter der Vergleich [ghost]. */
private data class ChartBar(val a: Double?, val b: Double? = null, val ghost: Double? = null, val colorA: Color, val colorB: Color = Color.Transparent)

/** Was das Diagramm zeichnet; [band] hinterlegt Balken (Spartarif). */
private data class ChartModel(val bars: List<ChartBar>, val labels: List<String>, val gap: Dp, val unit: String, val band: IntRange? = null)

@Composable
private fun homeChart(s: MeterSeries, car: MeterSeries?, locale: Locale): ChartModel {
    val today = LocalDate.now()
    val labels = s.bars.indices.map { i ->
        when (s.range) {
            EnergyRange.TODAY -> if (i % 3 == 0) "%02d".format(i) else ""
            EnergyRange.WEEK -> s.start.plusDays(i.toLong()).let { d -> if (d == today) stringResource(R.string.energy_range_today) else d.dayOfWeek.getDisplayName(TextStyle.SHORT, locale) }
            EnergyRange.MONTH -> if (i % 7 == 0) s.start.plusDays(i.toLong()).format(DateTimeFormatter.ofPattern("d.M.")) else ""
            EnergyRange.YEAR -> java.time.Month.of(i + 1).getDisplayName(TextStyle.SHORT, locale).take(3)
        }
    }
    val bars = s.bars.mapIndexed { i, b ->
        val c = when { b.cheap -> CheapBar; b.partial -> NormalBar.copy(alpha = 0.45f); else -> NormalBar }
        val carBar = car?.bars?.getOrNull(i)
        ChartBar(b.value, carBar?.value, if (car == null) b.ghost else null, c, if (b.partial) CarBar.copy(alpha = 0.5f) else CarBar)
    }
    val gap = when (s.range) { EnergyRange.WEEK -> 22.dp; EnergyRange.YEAR -> 14.dp; else -> 6.dp }
    val band = if (s.range == EnergyRange.TODAY) {
        val first = s.bars.indexOfFirst { it.cheap }; val last = s.bars.indexOfLast { it.cheap }
        if (first >= 0) first..last else null
    } else null
    return ChartModel(bars, labels, gap, "kWh", band)
}

@Composable
private fun BarChart(m: ChartModel, locale: Locale, modifier: Modifier) {
    val g = LocalGlass.current
    val max = niceCeil(m.bars.maxOfOrNull { maxOf((it.a ?: 0.0) + (it.b ?: 0.0), it.ghost ?: 0.0) } ?: 0.0)
    Column(modifier) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            Canvas(Modifier.fillMaxSize().padding(top = 18.dp)) {
                val w = size.width; val h = size.height
                val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 6f))
                drawLine(g.ink.copy(alpha = 0.14f), Offset(0f, 0f), Offset(w, 0f), pathEffect = dash)
                drawLine(g.ink.copy(alpha = 0.10f), Offset(0f, h / 2), Offset(w, h / 2), pathEffect = dash)
                drawLine(g.ink.copy(alpha = 0.2f), Offset(0f, h), Offset(w, h))
                val n = m.bars.size
                if (n == 0) return@Canvas
                val gp = m.gap.toPx()
                val bw = (w - gp * (n - 1)) / n
                m.band?.let { b -> drawRoundRect(CheapAmber.copy(alpha = 0.14f), Offset(b.first * (bw + gp) - gp / 2, 0f), Size((b.last - b.first + 1) * (bw + gp), h), CornerRadius(6.dp.toPx())) }
                val r = CornerRadius(minOf(5.dp.toPx(), bw / 2))
                fun seg(x: Float, top: Float, height: Float, c: Color, roundTop: Boolean, roundBottom: Boolean) {
                    val path = Path().apply {
                        addRoundRect(RoundRect(Rect(x, top, x + bw, top + height),
                            topLeft = if (roundTop) r else CornerRadius.Zero, topRight = if (roundTop) r else CornerRadius.Zero,
                            bottomRight = if (roundBottom) r else CornerRadius.Zero, bottomLeft = if (roundBottom) r else CornerRadius.Zero))
                    }
                    drawPath(path, c)
                }
                m.bars.forEachIndexed { i, b ->
                    val x = i * (bw + gp)
                    b.ghost?.let { gv -> val gh = (gv / max * h).toFloat(); drawRoundRect(g.ink.copy(alpha = 0.10f), Offset(x, h - gh), Size(bw, gh), r) }
                    val av = b.a ?: 0.0; val bv = b.b ?: 0.0
                    if (b.a == null && b.b == null) return@forEachIndexed
                    val ah = if (b.a != null) maxOf(if (av > 0) 2f else 0f, (av / max * h).toFloat()) else 0f
                    val bh = (bv / max * h).toFloat()
                    val stacked = bh >= 1f
                    if (ah > 0f) seg(x, h - ah, ah, b.colorA, roundTop = !stacked, roundBottom = true)
                    if (stacked) seg(x, h - ah - bh, bh, b.colorB, roundTop = true, roundBottom = ah <= 0f)
                }
            }
            Text(fmt(max, if (max < 10) 1 else 0, locale) + " " + m.unit, color = g.soft, fontSize = 11.sp, modifier = Modifier.align(Alignment.TopStart))
        }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(m.gap)) {
            // Beschriftung darf über den eigenen Balken hinausragen („19.11.“ über einem schmalen Tag)
            m.labels.forEach { l -> Text(l, color = g.soft, fontSize = 11.sp, maxLines = 1, softWrap = false, modifier = Modifier.weight(1f).wrapContentWidth(Alignment.Start, unbounded = true)) }
        }
    }
}

/** „Jetzt | Statistik“ oben rechts im Auto-Tab. */
@Composable
private fun CarPartSwitch(stats: Boolean, onStats: (Boolean) -> Unit) {
    Segmented(listOf(stringResource(R.string.energy_part_now), stringResource(R.string.energy_part_stats)), if (stats) 1 else 0, Modifier.width(250.dp)) { onStats(it == 1) }
}

// --- Ladestatistik ---------------------------------------------------------------------------

@Composable
private fun ChargeStatsPanel(st: EnergyState, carName: String, service: EnergyService, locale: Locale, modifier: Modifier, onStats: (Boolean) -> Unit) {
    val g = LocalGlass.current
    var range by rememberSaveable { mutableStateOf(ChargeStatsRange.MONTH) }
    LaunchedEffect(range) { service.ensureChargeStats(range) }
    val s = st.chargeStats[range]
    Column(modifier.glass(RoundedCornerShape(36.dp), g.glassStrong, g.edge).padding(horizontal = 28.dp, vertical = 24.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Icon(Icons.Outlined.ElectricCar, null, Modifier.size(28.dp), tint = g.ink)
            Column(Modifier.weight(1f)) {
                Text(carName, color = g.ink, fontSize = 24.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                Text(stringResource(R.string.energy_stats_sub), color = g.soft, fontSize = 14.sp, maxLines = 1)
            }
            val ranges = ChargeStatsRange.entries
            Segmented(listOf(stringResource(R.string.energy_range_month), stringResource(R.string.energy_range_year)), ranges.indexOf(range), Modifier.width(250.dp)) { range = ranges[it] }
            CarPartSwitch(stats = true, onStats)
        }
        Row(Modifier.weight(1f).fillMaxWidth().padding(top = 20.dp), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
            Column(Modifier.weight(1f).fillMaxHeight()) {
                when {
                    s == null && st.chargeStatsError -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { Text(stringResource(R.string.energy_stats_error), color = g.warn, fontSize = 16.sp) }
                    s == null -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 3.dp) }
                    else -> {
                        Row(verticalAlignment = Alignment.Bottom) {
                            Column(Modifier.weight(1f)) {
                                BigNumber(s.totalKwh, stringResource(R.string.energy_stats_unit), locale)
                                Text(statsSub(s, locale), color = g.soft, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Legend(buildList {
                                add(CheapBar to stringResource(R.string.energy_cheap_rate)); add(NormalBar to stringResource(R.string.energy_normal_rate))
                                if (s.bars.any { it.ghost != null }) add(Ink.copy(alpha = 0.16f) to (s.start.year - 1).toString())
                            })
                        }
                        Spacer(Modifier.weight(1f))
                        BarChart(statsChart(s, locale), locale, Modifier.fillMaxWidth().height(190.dp))
                        Row(Modifier.fillMaxWidth().padding(top = 20.dp), verticalAlignment = Alignment.Bottom) {
                            Text(stringResource(R.string.energy_stats_when), color = g.ink, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                            val busy = s.busiestHours?.let { stringResource(R.string.energy_stats_mostly, "%02d".format(it), "%02d".format(it + 2)) }
                            Text(listOfNotNull(busy, stringResource(R.string.energy_stats_frame)).joinToString(" · "), color = g.soft, fontSize = 13.sp, maxLines = 1)
                        }
                        HourStrip(s.byHour, st.wallbox?.automation?.cheapHours ?: (9 until 17), Modifier.fillMaxWidth().padding(top = 8.dp))
                    }
                }
            }
            Column(Modifier.width(300.dp).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (s != null) {
                    Tile(
                        stringResource(R.string.energy_stats_cheap_share), s.cheapPct?.roundToInt()?.toString() ?: "–", unit = "%",
                        sub = stringResource(R.string.energy_stats_cheap_of, fmt(s.cheapKwh, if (s.cheapKwh >= 100) 0 else 1, locale), fmt(s.totalKwh, if (s.totalKwh >= 100) 0 else 1, locale)),
                        background = CheapBar.copy(alpha = 0.14f), compact = true,
                    )
                    Tile(stringResource(R.string.energy_stats_savings), "~" + s.savingsChf.roundToInt(), unit = "CHF", sub = stringResource(R.string.energy_stats_savings_sub), compact = true)
                    Tile(
                        stringResource(R.string.energy_stats_solar), s.solarPct?.let { "≤ " + it.roundToInt() } ?: "–", unit = "%",
                        sub = s.solarMaxKwh?.let { stringResource(R.string.energy_stats_solar_sub, fmt(it, 0, locale)) }, compact = true,
                    )
                    if (s.sessions.isNotEmpty()) {
                        Text(stringResource(R.string.energy_stats_recent), color = g.ink, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 2.dp))
                        Column { s.sessions.takeLast(3).reversed().forEach { SessionRow(it, st.wallbox?.automation?.cheapHours, locale) } }
                    }
                }
            }
        }
    }
}

@Composable
private fun statsSub(s: ChargeStats, locale: Locale): String {
    val period = when (s.range) {
        ChargeStatsRange.MONTH -> DateTimeFormatter.ofPattern("d. MMM", locale).let { f -> "${s.start.format(f)} – ${LocalDate.now().format(f)}" }
        ChargeStatsRange.YEAR -> stringResource(R.string.energy_year_so_far, s.start.year)
    }
    val count = if (s.sessions.isEmpty()) stringResource(R.string.energy_stats_none)
    else pluralStringResource(R.plurals.energy_stats_sessions, s.sessions.size, s.sessions.size, fmt(s.averageSessionKwh ?: 0.0, 1, locale))
    val prev = s.previousTotal?.let { stringResource(R.string.energy_stats_prev, s.start.year - 1, fmt(it, 0, locale)) }
    return listOfNotNull(period, count, prev).joinToString(" · ")
}

@Composable
private fun statsChart(s: ChargeStats, locale: Locale): ChartModel {
    val labels = s.bars.indices.map { i ->
        when (s.range) {
            ChargeStatsRange.MONTH -> if (i % 7 == 0) s.start.plusDays(i.toLong()).format(DateTimeFormatter.ofPattern("d.M.")) else ""
            ChargeStatsRange.YEAR -> java.time.Month.of(i + 1).getDisplayName(TextStyle.SHORT, locale).take(3)
        }
    }
    val bars = s.bars.map { b ->
        ChartBar(b.cheap, b.normal, b.ghost, if (b.partial) CheapBar.copy(alpha = 0.55f) else CheapBar, if (b.partial) NormalBar.copy(alpha = 0.45f) else NormalBar)
    }
    return ChartModel(bars, labels, if (s.range == ChargeStatsRange.YEAR) 14.dp else 6.dp, "kWh")
}

/** 24 Felder, je dunkler, desto mehr wurde zu dieser Uhrzeit geladen; die Spartarif-Stunden sind umrandet. */
@Composable
private fun HourStrip(byHour: List<Double>, cheap: IntRange, modifier: Modifier) {
    val g = LocalGlass.current
    val max = byHour.maxOrNull()?.takeIf { it > 0 } ?: 1.0
    Column(modifier) {
        Canvas(Modifier.fillMaxWidth().height(38.dp)) {
            val gap = 3.dp.toPx(); val pad = 4.dp.toPx()
            val cw = (size.width - gap * 23) / 24
            val top = pad; val h = size.height - 2 * pad
            byHour.forEachIndexed { i, v ->
                val c = if (v <= 0.0) g.ink.copy(alpha = 0.06f) else CarBar.copy(alpha = (0.15 + 0.85 * v / max).toFloat())
                drawRoundRect(c, Offset(i * (cw + gap), top), Size(cw, h), CornerRadius(4.dp.toPx()))
            }
            if (!cheap.isEmpty()) {
                val x0 = cheap.first * (cw + gap) - gap; val x1 = (cheap.last + 1) * (cw + gap)
                drawRoundRect(CheapBar.copy(alpha = 0.6f), Offset(x0, 1.dp.toPx()), Size(x1 - x0, size.height - 2.dp.toPx()), CornerRadius(8.dp.toPx()), style = androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx()))
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().height(20.dp).padding(top = 3.dp)) {
            val marks = listOf(0, 6, cheap.first, 12, cheap.last + 1, 21).distinct().sorted()
            marks.forEach { h ->
                Text(
                    "%02d".format(h), color = if (h == cheap.first || h == cheap.last + 1) CheapText else g.soft, fontSize = 11.sp,
                    modifier = Modifier.offset(x = maxWidth * (h / 24f)),
                )
            }
        }
    }
}

@Composable
private fun SessionRow(x: ChargeSession, cheap: IntRange?, locale: Locale) {
    val g = LocalGlass.current
    val day = x.start.format(DateTimeFormatter.ofPattern("EE d.M.", locale))
    val share = (x.cheapShare * 100).roundToInt()
    val tariff = when {
        share >= 99 -> stringResource(R.string.energy_cheap_rate)
        share <= 1 -> stringResource(R.string.energy_normal_rate)
        else -> stringResource(R.string.energy_stats_part_cheap, share)
    }
    Column {
        Box(Modifier.fillMaxWidth().height(1.dp).background(g.ink.copy(alpha = 0.08f)))
        Row(Modifier.fillMaxWidth().height(38.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(if (share >= 50) CheapBar else NormalBar))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.energy_stats_session_when, day, "%02d".format(x.start.hour), "%02d".format(x.end.hour)), color = g.ink, fontSize = 14.sp, maxLines = 1)
                Text(tariff, color = g.soft, fontSize = 12.sp, lineHeight = 14.sp, maxLines = 1)
            }
            Text(fmt(x.kwh, 1, locale) + " kWh", color = g.ink, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }
}

// --- Sonne ----------------------------------------------------------------------------------

@Composable
private fun SunPanel(st: EnergyState, service: EnergyService, locale: Locale, modifier: Modifier) {
    val g = LocalGlass.current
    var range by rememberSaveable { mutableStateOf(SolarRange.TODAY) }
    LaunchedEffect(range) { service.ensureSolar(range) }
    val s = st.solar[range]
    val auto = st.wallbox?.automation
    Column(modifier.glass(RoundedCornerShape(36.dp), g.glassStrong, g.edge).padding(horizontal = 28.dp, vertical = 24.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Icon(Icons.Outlined.WbSunny, null, Modifier.size(28.dp), tint = g.ink)
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.energy_sun), color = g.ink, fontSize = 24.sp, fontWeight = FontWeight.Medium)
                Text(stringResource(R.string.energy_sun_sub), color = g.soft, fontSize = 14.sp)
            }
            val ranges = SolarRange.entries
            val labels = listOf(stringResource(R.string.energy_range_today), stringResource(R.string.energy_sun_range_month), stringResource(R.string.energy_range_year))
            Segmented(labels, ranges.indexOf(range), Modifier.width(360.dp)) { range = ranges[it] }
        }
        Row(Modifier.weight(1f).fillMaxWidth().padding(top = 20.dp), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
            Column(Modifier.weight(1f).fillMaxHeight()) {
                when {
                    s == null && st.solarError -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { Text(stringResource(R.string.energy_sun_error), color = g.warn, fontSize = 16.sp) }
                    s == null -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 3.dp) }
                    else -> {
                        Row(verticalAlignment = Alignment.Bottom) {
                            Column(Modifier.weight(1f)) {
                                BigNumber(s.generationKwh, "kWh", locale)
                                Text(sunSub(s, locale), color = g.soft, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Legend(buildList {
                                add(SunBar to stringResource(R.string.energy_sun_used)); add(SunGrid to stringResource(R.string.energy_sun_grid))
                                if (s.bars.any { it.ghost != null }) add(Ink.copy(alpha = 0.16f) to (s.start.year - 1).toString())
                            })
                        }
                        Spacer(Modifier.weight(1f))
                        BarChart(sunChart(s, locale), locale, Modifier.fillMaxWidth().height(280.dp))
                    }
                }
            }
            Column(Modifier.width(300.dp).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // Jetzt: Wetterstation Güttingen, alle 10 Min. – der Zähler kommt 1–3 Std. später
                val live = auto?.solarLive
                val liveNow = live?.takeIf { it.fresh && it.estPvKw != null }
                Tile(
                    stringResource(R.string.energy_sun_now), liveNow?.estPvKw?.let { fmt(it, 1, locale) } ?: "–", unit = "kW",
                    sub = liveNow?.let { l -> stringResource(R.string.energy_sun_now_sub, (l.radiationWm2 ?: 0.0).roundToInt(), l.measuredAt?.takeLast(5) ?: "") }
                        ?: stringResource(R.string.energy_sun_now_none),
                    dot = if ((liveNow?.estPvKw ?: 0.0) >= 0.05) SunBar else null, background = SunBar.copy(alpha = 0.13f),
                )
                auto?.solarForecastPvKwh?.let { kwh ->
                    val isToday = auto.solarForecastDate == LocalDate.now().toString()
                    Tile(
                        stringResource(if (isToday) R.string.energy_sun_forecast_today else R.string.energy_sun_forecast_tomorrow), "~" + kwh.roundToInt(),
                        sub = auto.solarForecastCloudPct?.let { stringResource(R.string.energy_sun_clouds, it.roundToInt()) },
                    )
                }
                if (s != null) Tile(
                    stringResource(R.string.energy_sun_self), s.selfPct?.roundToInt()?.toString() ?: "–", unit = "%",
                    sub = (s.generationKwh - s.usedKwh).coerceAtLeast(0.0).let { grid -> stringResource(R.string.energy_sun_to_grid, fmt(grid, if (grid >= 100) 0 else 1, locale)) },
                )
                Spacer(Modifier.weight(1f))
                s?.lastMeasurement?.let { LastMeasurement(it) }
                FetchButton(st, service)
            }
        }
    }
}

@Composable
private fun sunSub(s: SolarSeries, locale: Locale): String = when (s.range) {
    SolarRange.TODAY -> listOfNotNull(
        s.selfPct?.let { stringResource(R.string.energy_sun_used_pct, it.roundToInt()) },
        s.peak?.let { (at, kw) -> stringResource(R.string.energy_sun_peak, fmt(kw, 1, locale), at.format(DateTimeFormatter.ofPattern("HH:mm"))) },
    ).joinToString(" · ").ifEmpty { stringResource(R.string.energy_range_today) }
    SolarRange.MONTH -> listOfNotNull(
        s.start.format(DateTimeFormatter.ofPattern("LLLL", locale)),
        s.bestDay?.let { (d, kwh) -> stringResource(R.string.energy_sun_best_day, d.format(DateTimeFormatter.ofPattern("d.M.")), fmt(kwh, 1, locale)) },
    ).joinToString(" · ")
    SolarRange.YEAR -> listOfNotNull(
        stringResource(R.string.energy_year_so_far, s.start.year),
        s.previousTotal?.let { stringResource(R.string.energy_prev_year_total, s.start.year - 1, fmt(it, 0, locale)) },
    ).joinToString(" · ")
}

@Composable
private fun sunChart(s: SolarSeries, locale: Locale): ChartModel {
    val labels = s.bars.indices.map { i ->
        when (s.range) {
            SolarRange.TODAY -> if (i % 8 == 0) "%02d".format(s.firstHour + i / 4) else ""
            SolarRange.MONTH -> (i + 1).let { d -> if (d == 1 || d % 5 == 0) "$d." else "" }
            SolarRange.YEAR -> java.time.Month.of(i + 1).getDisplayName(TextStyle.SHORT, locale).take(3)
        }
    }
    val bars = s.bars.map { b ->
        ChartBar(b.used, b.surplus, b.ghost, if (b.partial) SunBar.copy(alpha = 0.6f) else SunBar, SunGrid)
    }
    val gap = when (s.range) { SolarRange.TODAY -> 2.dp; SolarRange.MONTH -> 6.dp; SolarRange.YEAR -> 14.dp }
    return ChartModel(bars, labels, gap, if (s.range == SolarRange.TODAY) "kW" else "kWh")
}

/** Karte für „Gerade aktiv“ in der Übersicht: während das Auto lädt oder mit dem Navi nach Hause fährt. */
@Composable
fun CarGlanceCard(st: EnergyState, modifier: Modifier, onOpen: () -> Unit) {
    val g = LocalGlass.current
    val wb = st.wallbox ?: return
    val locale = LocalConfiguration.current.locales[0]
    val name = st.carName.ifBlank { stringResource(R.string.energy_car_default) }
    val soc = wb.tesla.soc
    val charging = wb.wallbox.charging
    Row(modifier.glass(RoundedCornerShape(28.dp), g.glass, g.edge).clickable(onClick = onOpen).padding(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
        Box(Modifier.size(120.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val stroke = 12.dp.toPx()
                val inset = Offset(stroke / 2, stroke / 2); val arc = Size(size.width - stroke, size.height - stroke)
                drawArc(g.track, 0f, 360f, false, inset, arc, style = androidx.compose.ui.graphics.drawscope.Stroke(stroke))
                drawArc(ChargeGreen, -90f, 360f * ((soc ?: 0.0) / 100).toFloat(), false, inset, arc, style = androidx.compose.ui.graphics.drawscope.Stroke(stroke, cap = androidx.compose.ui.graphics.StrokeCap.Round))
            }
            Text(soc?.let { socText(it, wb.tesla.socEstimated) } ?: "–", color = g.ink, fontSize = 24.sp, fontWeight = FontWeight.Light)
        }
        Column(Modifier.weight(1f)) {
            val label = stringResource(if (charging) R.string.energy_glance_charging else R.string.energy_glance_coming_home)
            Text(label.uppercase(), color = if (g.dark) Color(0xFFC8F3D2) else ChargeGreenInk, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp)
            if (charging) {
                Text(name, color = g.ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                // Dieselben Werte wie die Ladeansicht: nur diese Ladung, geschätzt mit „~“, Leistung erst wenn gemessen
                val w = wb.wallbox
                val power = if (w.powerKw < 0.1) "–" else fmt(w.powerKw, 1, locale)
                val kwh = (if (w.energyEstimated) "~" else "") + fmt(w.runKwh ?: w.totalPlugKwh, 1, locale)
                Text("$power kW · $kwh kWh", color = g.soft, fontSize = 14.sp, maxLines = 1)
            } else {
                Text("$name · ${wb.tesla.navigation.etaTime ?: ""}", color = g.ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                comingHomeSub(wb, locale)?.let { Text(it, color = g.soft, fontSize = 14.sp, maxLines = 1) }
            }
        }
    }
}

/** Ob die Übersicht die Auto-Karte zeigt. */
fun showCarGlance(st: EnergyState): Boolean {
    val wb = st.wallbox ?: return false
    return wb.wallbox.charging || (wb.tesla.navigation.active && !wb.wallbox.pluggedIn)
}
