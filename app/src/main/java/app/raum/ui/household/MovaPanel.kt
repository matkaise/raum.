package app.raum.ui.household

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material.icons.outlined.Air
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.WaterDrop
import androidx.compose.runtime.LaunchedEffect
import app.raum.mova.StationProblem
import app.raum.mova.WearPart
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.BatteryFull
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.outlined.Check
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.raum.mova.MovaMap
import app.raum.mova.MowerMap
import app.raum.mova.VacuumMap
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.raum.R
import app.raum.mova.CleaningMode
import app.raum.mova.MovaActivity
import app.raum.mova.MovaDevice
import app.raum.mova.MovaKind
import app.raum.mova.MovaState
import app.raum.mova.SuctionLevel
import app.raum.ui.theme.LocalGlass

/** Gerätefarben: Sauger Türkis (Wunsch des Nutzers, statt Lila), Mäher Gras. */
object MovaColors {
    val Vacuum = Color(0xFF3EC6C0)
    val Mower = Color(0xFFA6CE4E)
}

/** Umriss-Symbole für Saug- und Mähroboter (Material hat keine). */
object MovaIcons {
    val Vacuum: ImageVector by lazy {
        ImageVector.Builder("Vacuum", 24.dp, 24.dp, 24f, 24f).apply {
            path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f, strokeLineCap = StrokeCap.Round) {
                moveTo(3f, 12f); arcTo(9f, 9f, 0f, true, true, 21f, 12f); arcTo(9f, 9f, 0f, true, true, 3f, 12f); close()
                moveTo(9.8f, 8f); arcTo(2.2f, 2.2f, 0f, true, true, 14.2f, 8f); arcTo(2.2f, 2.2f, 0f, true, true, 9.8f, 8f); close()
                moveTo(6.5f, 15.5f); lineTo(17.5f, 15.5f)
            }
        }.build()
    }

    val Mower: ImageVector by lazy {
        ImageVector.Builder("Mower", 24.dp, 24.dp, 24f, 24f).apply {
            path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(4f, 15.5f); curveTo(4f, 11.9f, 6.9f, 9f, 10.5f, 9f); lineTo(13.5f, 9f); curveTo(17.1f, 9f, 20f, 11.9f, 20f, 15.5f)
                lineTo(20f, 16f); lineTo(4f, 16f); close()
                moveTo(12f, 9f); lineTo(12f, 6.5f)
                moveTo(5.7f, 17.5f); arcTo(1.8f, 1.8f, 0f, true, true, 9.3f, 17.5f); arcTo(1.8f, 1.8f, 0f, true, true, 5.7f, 17.5f); close()
                moveTo(14.7f, 17.5f); arcTo(1.8f, 1.8f, 0f, true, true, 18.3f, 17.5f); arcTo(1.8f, 1.8f, 0f, true, true, 14.7f, 17.5f); close()
            }
        }.build()
    }
}

fun movaIcon(d: MovaDevice): ImageVector = if (d.kind == MovaKind.VACUUM) MovaIcons.Vacuum else MovaIcons.Mower
fun movaAccent(d: MovaDevice): Color = if (d.kind == MovaKind.VACUUM) MovaColors.Vacuum else MovaColors.Mower

/** „Saugt“, „Wischt“, „Mäht“, „Trocknet Mopp“ … */
@Composable
fun movaStatus(d: MovaDevice): String = stringResource(
    when {
        // Station arbeitet, während der Roboter angedockt ist: das ist der interessantere Zustand
        d.station == 1 && d.activity !in setOf(MovaActivity.WORKING, MovaActivity.ERROR) -> R.string.mova_st_washing
        d.station == 2 && d.activity !in setOf(MovaActivity.WORKING, MovaActivity.ERROR) -> R.string.mova_st_drying
        else -> when (d.activity) {
            MovaActivity.WORKING -> when {
                d.kind == MovaKind.MOWER -> R.string.mova_st_mowing
                d.state == 7 -> R.string.mova_st_mopping
                d.state == 12 -> R.string.mova_st_sweep_mop
                else -> R.string.mova_st_cleaning
            }
            MovaActivity.PAUSED -> R.string.hc_status_paused
            MovaActivity.RETURNING -> R.string.mova_st_returning
            MovaActivity.CHARGING -> R.string.mova_st_charging
            MovaActivity.DOCKED -> R.string.mova_st_docked
            MovaActivity.STATION -> R.string.mova_st_station
            MovaActivity.IDLE -> R.string.mova_st_idle
            MovaActivity.MAPPING -> R.string.mova_st_mapping
            MovaActivity.UPDATING -> R.string.mova_st_updating
            MovaActivity.ERROR -> R.string.mova_st_error
            MovaActivity.UNKNOWN -> R.string.mova_st_unknown
        }
    },
)

@Composable
private fun problemText(p: StationProblem) = stringResource(
    when (p) {
        StationProblem.CLEAN_WATER_EMPTY -> R.string.mova_tag_clean_empty
        StationProblem.CLEAN_TANK_MISSING -> R.string.mova_tag_clean_missing
        StationProblem.DIRTY_WATER_FULL -> R.string.mova_tag_dirty_full
        StationProblem.DUST_BAG_MISSING -> R.string.mova_tag_bag_missing
        StationProblem.DUST_BAG_CHECK -> R.string.mova_tag_bag_check
        StationProblem.DETERGENT_LOW -> R.string.mova_tag_detergent_low
    },
)

@Composable
private fun partText(p: WearPart) = stringResource(
    when (p) {
        WearPart.MAIN_BRUSH -> R.string.mova_part_main_brush
        WearPart.SIDE_BRUSH -> R.string.mova_part_side_brush
        WearPart.FILTER -> R.string.mova_part_filter
        WearPart.SENSOR -> R.string.mova_part_sensor
        WearPart.MOP_PAD -> R.string.mova_part_mop
    },
)

/** Kurzstatus für Leiste und Übersicht. Laden zeigt den Akku als Ring, Arbeiten einen kreisenden Bogen. */
@Composable
fun summarizeMova(d: MovaDevice): ApplianceSummary {
    val accent = movaAccent(d)
    if (!d.online) return ApplianceSummary(stringResource(R.string.hc_status_offline), "", 0f, accent, false, false, false, offline = true)
    val battery = d.battery?.let { stringResource(R.string.mova_battery, it) }.orEmpty()
    if (d.hasError) {
        return ApplianceSummary(stringResource(R.string.mova_st_error), d.error?.takeIf { it != 0 }?.let { stringResource(R.string.mova_fault, it) }.orEmpty(), 0f, accent, false, false, true)
    }
    val status = movaStatus(d)
    // Probleme an der Station gehören in die zweite Zeile (roter Punkt am Ring)
    d.stationProblems.firstOrNull()?.let { p -> return ApplianceSummary(status, problemText(p), 0f, accent, d.busyNow, false, false, subAlert = true, spinning = d.busyNow) }
    if (d.chargePausedTemp != 0) {
        val why = stringResource(if (d.chargePausedTemp < 0) R.string.mova_charge_cold else R.string.mova_charge_hot)
        return ApplianceSummary(status, why, 0f, accent, false, false, false, subAlert = (d.battery ?: 100) < 30)
    }
    if (d.station != 0) {
        val sub = d.dryingPercent?.let { stringResource(R.string.mova_drying_pct, it) } ?: battery
        return ApplianceSummary(status, sub, (d.dryingPercent ?: 0) / 100f, accent, true, false, false, spinning = d.dryingPercent == null)
    }
    val run = if (d.kind == MovaKind.VACUUM) listOfNotNull(
        d.cleanedArea?.let { stringResource(R.string.mova_area, it) },
        d.cleaningMinutes?.let { stringResource(R.string.mova_minutes, it) },
    ).joinToString(" · ") else battery
    return when (d.activity) {
        MovaActivity.WORKING, MovaActivity.MAPPING -> ApplianceSummary(status, run, 0f, accent, true, false, false, spinning = true)
        MovaActivity.PAUSED -> ApplianceSummary(status, run, 0f, accent, true, false, false, paused = true)
        MovaActivity.RETURNING, MovaActivity.STATION -> ApplianceSummary(status, battery, 0f, accent, true, false, false, spinning = true)
        MovaActivity.CHARGING -> ApplianceSummary(status, battery, (d.battery ?: 0) / 100f, accent, false, false, false)
        else -> ApplianceSummary(status, battery, 0f, accent, false, false, false)
    }
}

private val MovaDevice.busyNow get() = activity in setOf(MovaActivity.WORKING, MovaActivity.RETURNING, MovaActivity.MAPPING)

/** Detailbereich für einen MOVA-Roboter (Entwurf „raum. MOVA Haushalt“): links Karte, rechts Zustand, Einstellungen, Befehle. */
@Composable
fun ColumnScope.MovaPanel(d: MovaDevice, ms: MovaState, vm: HouseholdViewModel, busy: Boolean) {
    val g = LocalGlass.current
    val s = summarizeMova(d)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Icon(movaIcon(d), null, Modifier.size(30.dp), tint = g.soft)
        Column(Modifier.weight(1f)) {
            Text(d.name, color = g.ink, fontSize = 26.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("MOVA · " + stringResource(if (d.kind == MovaKind.VACUUM) R.string.mova_vacuum else R.string.mova_mower), color = g.soft, fontSize = 14.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { movaChips(d).forEach { HeadChip(it) } }
    }
    if (!d.online) {
        Text(stringResource(R.string.mova_offline_explain), color = g.soft, fontSize = 18.sp, modifier = Modifier.padding(top = 24.dp))
        Spacer(Modifier.weight(1f))
        return
    }

    val map = ms.maps[d.id]
    // Auswahl je Gerät; was es auf der Karte nicht (mehr) gibt, fällt heraus
    var selected by remember(d.id) { mutableStateOf(emptySet<Int>()) }
    val names: Map<Int, String> = when (map) {
        is VacuumMap -> roomNames(map.rooms)
        is MowerMap -> map.zones.associate { it.id to zoneName(it.name, it.id) }
        null -> emptyMap()
    }
    val valid = selected.filter { it in names }.toSet()
    val canPick = !busy && !d.taskOpen
    val toggle: (Int) -> Unit = { id -> selected = if (id in valid) valid - id else valid + id }
    // Nach dem Start ist die Auswahl erledigt
    LaunchedEffect(d.taskOpen) { if (d.taskOpen) selected = emptySet() }

    Row(Modifier.weight(1f).fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        // Links: Karte mit Auswahl darunter (ohne Karte: großer Zustand)
        Column(Modifier.weight(1.3f).fillMaxHeight().clip(RoundedCornerShape(28.dp)).background(g.chip).padding(12.dp)) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (map) {
                    is VacuumMap -> VacuumMapView(map, names, valid, Modifier.fillMaxSize(), if (canPick) toggle else null)
                    is MowerMap -> MowerMapView(map, valid, Modifier.fillMaxSize(), if (canPick) toggle else null)
                    null -> Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        ApplianceRing(movaIcon(d), s, 168.dp, 64.dp)
                        Text(s.status, color = statusColor(s), fontSize = 40.sp, fontWeight = FontWeight.Light, maxLines = 1, modifier = Modifier.padding(top = 16.dp))
                        if (s.sub.isNotBlank()) Text(s.sub, color = subColor(s), fontSize = 18.sp)
                    }
                }
                ms.updatedAt?.let {
                    Text(
                        stringResource(R.string.mova_updated_at, hm(it)), color = g.soft, fontSize = 12.sp,
                        modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
                    )
                }
            }
            if (names.isNotEmpty()) {
                val areas = (map as? MowerMap)?.zones?.associate { it.id to it.area.roundToInt() }.orEmpty()
                Row(
                    Modifier.fillMaxWidth().padding(top = 10.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ModeChip(
                        stringResource(if (map is VacuumMap) R.string.mova_all_rooms else R.string.mova_all_zones), null,
                        valid.isEmpty(), true, canPick,
                    ) { selected = emptySet() }
                    names.entries.sortedBy { if (map is MowerMap) it.key.toString().padStart(3, '0') else it.value }.forEach { (id, name) ->
                        val label = areas[id]?.takeIf { it > 0 }?.let { stringResource(R.string.mova_zone_label, name, it) } ?: name
                        ModeChip(label, if (id in valid) Icons.Outlined.Check else null, id in valid, true, canPick) { toggle(id) }
                    }
                }
            }
        }

        // Rechts: Zustand, Einstellungen (Sauger) bzw. Kennzahlen (Mäher), Befehle – passt ohne Scrollen
        Column(Modifier.width(392.dp).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            if (map != null) StatusBlock(d, s)
            if (d.kind == MovaKind.VACUUM) VacuumSettings(d, vm, busy)
            else MowerFacts(d, map as? MowerMap)
            Spacer(Modifier.weight(1f))
            MovaActions(d, vm, busy, valid, names)
        }
    }
}

/** Zustand kompakt: Ring (kreist beim Arbeiten), Zustand, zweite Zeile. */
@Composable
private fun StatusBlock(d: MovaDevice, s: ApplianceSummary) {
    val g = LocalGlass.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        ApplianceRing(movaIcon(d), s, 84.dp, 32.dp)
        Column(Modifier.weight(1f)) {
            Text(s.status, color = statusColor(s), fontSize = 26.sp, fontWeight = FontWeight.Medium, maxLines = 2, lineHeight = 30.sp)
            val second = when {
                s.sub.isNotBlank() -> s.sub
                d.kind == MovaKind.VACUUM && d.cleanedArea != null -> stringResource(R.string.mova_last_run) + " · " + listOfNotNull(
                    stringResource(R.string.mova_area, d.cleanedArea), d.cleaningMinutes?.let { stringResource(R.string.mova_minutes, it) },
                ).joinToString(" · ")
                else -> ""
            }
            if (second.isNotBlank()) Text(second, color = subColor(s), fontSize = 15.sp, maxLines = 2)
        }
    }
}

@Composable
private fun VacuumSettings(d: MovaDevice, vm: HouseholdViewModel, busy: Boolean) {
    d.cleaningMode?.let { mode ->
        Column {
            SectionLabel(stringResource(R.string.mova_cleaning))
            val modes = listOf(CleaningMode.SWEEP, CleaningMode.MOP, CleaningMode.SWEEP_AND_MOP)
            val picked = modes.indexOf(if (mode == CleaningMode.MOP_AFTER_SWEEP) CleaningMode.SWEEP_AND_MOP else mode)
            // Während einer Reinigung lässt sich die Art nicht wechseln
            Segmented(
                listOf(stringResource(R.string.mova_mode_sweep), stringResource(R.string.mova_mode_mop), stringResource(R.string.mova_mode_both)),
                picked, Modifier.fillMaxWidth().alpha(if (d.taskOpen) 0.5f else 1f), enabled = !busy && !d.taskOpen,
            ) { vm.movaCleaningMode(d.id, modes[it]) }
        }
    }
    d.suctionLevel?.let { level ->
        Column {
            SectionLabel(stringResource(R.string.mova_suction))
            Segmented(
                listOf(
                    stringResource(R.string.mova_suction_quiet), stringResource(R.string.mova_suction_standard),
                    stringResource(R.string.mova_suction_strong), stringResource(R.string.mova_suction_max),
                ),
                SuctionLevel.entries.indexOf(level), Modifier.fillMaxWidth(), enabled = !busy,
            ) { vm.movaSuction(d.id, SuctionLevel.entries[it]) }
        }
    }
}

/** Mäher: Rasenfläche und Zonen als Kacheln (Akku steht oben; Schnitthöhe u. a. stellt der MOVA 600 nicht über die Cloud). */
@Composable
private fun MowerFacts(d: MovaDevice, map: MowerMap?) {
    if (map == null) {
        d.battery?.let { StatTile(stringResource(R.string.mova_battery_label), "$it %", Modifier.fillMaxWidth(), fill = it / 100f, accent = movaAccent(d)) }
        return
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (map.totalArea > 0) StatTile(stringResource(R.string.mova_lawn_area), stringResource(R.string.mova_area, map.totalArea.roundToInt()), Modifier.weight(1f))
        StatTile(stringResource(R.string.mova_zones), map.zones.size.toString(), Modifier.weight(1f))
    }
}

@Composable
private fun MovaActions(d: MovaDevice, vm: HouseholdViewModel, busy: Boolean, targets: Set<Int>, names: Map<Int, String>) {
    val g = LocalGlass.current
    val accent = movaAccent(d)
    val working = d.activity == MovaActivity.WORKING
    val paused = d.activity == MovaActivity.PAUSED
    val home = d.activity in setOf(MovaActivity.DOCKED, MovaActivity.CHARGING, MovaActivity.RETURNING, MovaActivity.STATION)
    val ready = d.activity != MovaActivity.UPDATING && d.activity != MovaActivity.UNKNOWN
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (working) {
            ActionButton(stringResource(R.string.mova_pause), Icons.Outlined.Pause, g.ink, inverseInk(), Modifier.fillMaxWidth(), enabled = !busy) { vm.movaPause(d.id) }
        } else {
            val vacuum = d.kind == MovaKind.VACUUM
            val label = when {
                paused -> stringResource(R.string.mova_resume)
                targets.size == 1 -> stringResource(if (vacuum) R.string.mova_clean_named else R.string.mova_mow_named, names[targets.first()].orEmpty())
                targets.size > 1 -> stringResource(if (vacuum) R.string.mova_clean_rooms else R.string.mova_mow_zones, targets.size)
                else -> stringResource(if (vacuum) R.string.mova_start else R.string.mova_start_mowing)
            }
            ActionButton(label, Icons.Outlined.PlayArrow, accent, HcColors.OnAccent, Modifier.fillMaxWidth(), enabled = !busy && ready) {
                val ids = targets.sorted()
                when {
                    paused || ids.isEmpty() -> vm.movaStart(d.id)
                    vacuum -> vm.movaRooms(d.id, ids)
                    else -> vm.movaZones(d.id, ids)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ActionButton(stringResource(R.string.mova_dock), Icons.Outlined.Home, g.chip, g.ink, Modifier.weight(1f), height = 56.dp, enabled = !busy && ready && !home) { vm.movaDock(d.id) }
            if (d.taskOpen) ActionButton(stringResource(R.string.mova_stop), Icons.Outlined.Stop, g.chip, g.ink, Modifier.weight(1f), height = 56.dp, enabled = !busy) { vm.movaStop(d.id) }
        }
    }
}

/** Kachel mit Wert; [fill] zeichnet einen schmalen Balken (Akku). */
@Composable
private fun StatTile(label: String, value: String, modifier: Modifier, fill: Float? = null, accent: Color? = null) {
    val g = LocalGlass.current
    Column(modifier.clip(RoundedCornerShape(20.dp)).background(g.glassSolid).padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(label.uppercase(), color = g.soft, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.2.sp, maxLines = 1)
        Text(value, color = g.ink, fontSize = 22.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        if (fill != null && accent != null) {
            Box(Modifier.padding(top = 6.dp).fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(g.track)) {
                Box(Modifier.fillMaxWidth(fill.coerceIn(0f, 1f)).fillMaxHeight().clip(RoundedCornerShape(3.dp)).background(accent))
            }
        }
    }
}

/**
 * Tags im Kopf: Akku immer, Mopp waschen/trocknen, Probleme an der Station (rot), fällige Verschleißteile (rot, in einem
 * Tag zusammengefasst), Störungscode.
 */
@Composable
private fun movaChips(d: MovaDevice): List<ChipSpec> {
    if (!d.online) return listOf(ChipSpec(Icons.Outlined.CloudOff, stringResource(R.string.hc_status_offline), warn = true))
    val chips = mutableListOf<ChipSpec>()
    d.error?.takeIf { it != 0 }?.let { chips += ChipSpec(Icons.Outlined.NotificationsActive, stringResource(R.string.mova_fault, it), warn = true) }
    d.stationProblems.forEach { chips += ChipSpec(Icons.Outlined.WaterDrop, problemText(it), warn = true) }
    if (d.partsDue.isNotEmpty()) {
        chips += ChipSpec(Icons.Outlined.Build, stringResource(R.string.mova_tag_maintenance, d.partsDue.map { partText(it.first) }.joinToString(", ")), warn = true)
    }
    if (d.station != 0) {
        chips += ChipSpec(Icons.Outlined.Air, d.dryingPercent?.let { stringResource(R.string.mova_drying_pct, it) } ?: movaStatus(d), tint = movaAccent(d))
    }
    d.battery?.let { b ->
        val charging = d.activity == MovaActivity.CHARGING
        chips += ChipSpec(if (charging) Icons.Outlined.BatteryChargingFull else Icons.Outlined.BatteryFull, stringResource(R.string.mova_battery, b), warn = b <= 15 && !charging)
    }
    return chips
}
