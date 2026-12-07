package app.raum.ui.scenes

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.raum.R
import app.raum.appliances.ApplianceKind
import app.raum.appliances.SceneAppliance
import app.raum.domain.models.ApplianceAction
import app.raum.homeconnect.HcType
import app.raum.homeconnect.enumTail
import app.raum.homeconnect.prettify
import app.raum.mova.MowerMap
import app.raum.mova.VacuumMap
import app.raum.ui.household.GroheColors
import app.raum.ui.household.GroheIcon
import app.raum.ui.household.MovaColors
import app.raum.ui.household.MovaIcons
import app.raum.ui.household.accentFor
import app.raum.ui.household.iconFor
import app.raum.ui.household.roomNames
import app.raum.ui.household.zoneName
import app.raum.ui.theme.LocalGlass
import app.raum.ui.theme.glass
import java.time.LocalTime
import java.time.format.DateTimeFormatter

private val Ink = Color(0xFF10131F)
private val OkInk = Color(0xFF1E6B40)
private val WarnInk = Color(0xFF7A4600)
private val HM = DateTimeFormatter.ofPattern("HH:mm")

// --- Bild und Farbe ---------------------------------------------------------------------------

private fun hcType(kind: ApplianceKind): HcType = when (kind) {
    ApplianceKind.COFFEE -> HcType.COFFEE
    ApplianceKind.OVEN -> HcType.OVEN
    ApplianceKind.DISHWASHER -> HcType.DISHWASHER
    ApplianceKind.WASHER -> HcType.WASHER
    ApplianceKind.DRYER -> HcType.DRYER
    ApplianceKind.WASHER_DRYER -> HcType.WASHER_DRYER
    ApplianceKind.FRIDGE -> HcType.FRIDGE
    else -> HcType.OTHER
}

internal fun kindAccent(kind: ApplianceKind): Color = when (kind) {
    ApplianceKind.VACUUM -> MovaColors.Vacuum
    ApplianceKind.MOWER -> MovaColors.Mower
    ApplianceKind.WATER -> GroheColors.Water
    else -> accentFor(hcType(kind))
}

internal fun kindIcon(kind: ApplianceKind): ImageVector = when (kind) {
    ApplianceKind.VACUUM -> MovaIcons.Vacuum
    ApplianceKind.MOWER -> MovaIcons.Mower
    ApplianceKind.WATER -> GroheIcon
    else -> iconFor(hcType(kind))
}

/** Gerätebild im Kreis: Akzentfarbe des Geräts wie auf der Seite „Haushalt“. */
@Composable
internal fun ApplianceArt(kind: ApplianceKind, size: Dp = 52.dp, muted: Boolean = false) {
    val accent = kindAccent(kind)
    Box(Modifier.size(size).clip(CircleShape).background(Color.White), contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxSize().background(if (muted) Ink.copy(alpha = 0.06f) else accent.copy(alpha = 0.3f)))
        Icon(kindIcon(kind), null, Modifier.size(size * 0.5f), tint = if (muted) Ink.copy(alpha = 0.55f) else Ink)
    }
}

private fun source(kind: ApplianceKind): String = when (kind) {
    ApplianceKind.VACUUM, ApplianceKind.MOWER -> "MOVA"
    ApplianceKind.WATER -> "Grohe"
    else -> "Home Connect"
}

@Composable
private fun timeLabel(kind: ApplianceKind, at: String?): String = when {
    at == null -> stringResource(R.string.scene_app_now)
    kind.finishTime -> stringResource(R.string.scene_app_finish_at, at)
    else -> stringResource(R.string.scene_app_start_at, at)
}

@Composable
private fun programLabel(app: SceneAppliance?, key: String?): String =
    key?.let { k -> app?.programs?.firstOrNull { it.first == k }?.second ?: prettify(enumTail(k) ?: k) }
        ?: stringResource(R.string.scene_app_program_device)

// --- Karte im Editor ----------------------------------------------------------------------------

/** Haushaltsgerät in der Szene: Bild, Name, knappe Bedienung des Auftrags; Feinheiten im Einstellfenster. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ApplianceCard(
    app: SceneAppliance?,
    action: ApplianceAction,
    onChange: (ApplianceAction) -> Unit,
    onSettings: () -> Unit,
    onRemove: () -> Unit,
) {
    val g = LocalGlass.current
    val kind = app?.kind ?: if (action is ApplianceAction.Clean || action is ApplianceAction.Dock) ApplianceKind.VACUUM else ApplianceKind.OTHER
    val id = action.applianceId
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(28.dp), g.glass, g.edge).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ApplianceArt(kind)
            Column(Modifier.weight(1f)) {
                Text(app?.name ?: stringResource(R.string.device_unknown), color = g.ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(source(kind), color = g.soft, fontSize = 13.sp, maxLines = 1)
            }
            if (app != null && !app.online) {
                Row(
                    Modifier.height(28.dp).clip(RoundedCornerShape(14.dp)).background(Color(0xFFB3261E).copy(alpha = 0.1f)).padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Outlined.CloudOff, null, Modifier.size(14.dp), tint = Color(0xFFB3261E))
                    Spacer(Modifier.width(5.dp))
                    Text(stringResource(R.string.state_offline), color = Color(0xFFB3261E), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(g.chip).clickable(onClickLabel = stringResource(R.string.scene_remove_device), onClick = onRemove),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Outlined.Close, stringResource(R.string.scene_remove_device), Modifier.size(18.dp), tint = g.ink) }
        }
        when {
            kind.powerOnly -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OnOff((action as? ApplianceAction.Power)?.on == true, Modifier.width(150.dp)) { onChange(ApplianceAction.Power(id, it)) }
                if (kind == ApplianceKind.COFFEE) Text(stringResource(R.string.scene_app_coffee_hint), color = g.soft, fontSize = 13.sp, lineHeight = 17.sp, modifier = Modifier.weight(1f))
            }
            kind.robot -> {
                val cleaning = action is ApplianceAction.Clean
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Choice(stringResource(if (kind == ApplianceKind.MOWER) R.string.scene_app_mow else R.string.scene_app_clean), cleaning, Modifier.weight(1f)) {
                        if (!cleaning) onChange(ApplianceAction.Clean(id))
                    }
                    Choice(stringResource(R.string.scene_app_dock), action is ApplianceAction.Dock, Modifier.weight(1f)) { onChange(ApplianceAction.Dock(id)) }
                }
                if (action is ApplianceAction.Clean) AreaChips(app, kind, action.areas) { onChange(action.copy(areas = it)) }
            }
            kind.startable -> {
                val starting = action is ApplianceAction.Start
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Choice(stringResource(R.string.scene_app_start), starting, Modifier.weight(1f)) { if (!starting) onChange(ApplianceAction.Start(id)) }
                    Choice(stringResource(R.string.scene_app_stop), action is ApplianceAction.Stop, Modifier.weight(1f)) { onChange(ApplianceAction.Stop(id)) }
                }
                if (action is ApplianceAction.Start) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val program = if (action.programKey == null) stringResource(R.string.scene_app_program_device_short) else programLabel(app, action.programKey)
                        SettingChip(program, Icons.Outlined.Tune, Modifier.weight(1f), onSettings)
                        SettingChip(timeLabel(kind, action.at), Icons.Outlined.Schedule, Modifier.weight(1f), onSettings)
                    }
                    if (app != null) ReadyLine(app, action.catchUp, noProgram = action.programKey == null && app.selectedProgram == null)
                }
            }
        }
    }
}

@Composable
private fun SettingChip(label: String, icon: ImageVector, modifier: Modifier, onClick: () -> Unit) {
    val g = LocalGlass.current
    Row(
        modifier.height(44.dp).clip(RoundedCornerShape(22.dp)).background(g.chip).clickable(onClickLabel = label, onClick = onClick).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = g.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Icon(icon, null, Modifier.size(18.dp), tint = g.ink)
    }
}

/** Ob der Start gerade ginge – grün, sonst gelb mit dem, was beim Ausführen passieren würde. */
@Composable
private fun ReadyLine(app: SceneAppliance, catchUp: Boolean, noProgram: Boolean) {
    val ok = app.online && app.remoteStart == true && app.doorOpen != true && !app.running && !noProgram
    val text = when {
        ok -> stringResource(R.string.scene_app_remote_ok)
        app.running -> stringResource(R.string.scene_app_running)
        noProgram -> stringResource(R.string.scene_app_no_program)
        catchUp -> stringResource(R.string.scene_app_not_ready_catch_up)
        else -> stringResource(R.string.scene_app_not_ready_skip)
    }
    val ink = if (ok) OkInk else WarnInk
    Row(
        Modifier.fillMaxWidth().height(34.dp).clip(RoundedCornerShape(17.dp)).background(ink.copy(alpha = 0.12f)).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(if (ok) Icons.Outlined.Check else Icons.Outlined.ErrorOutline, null, Modifier.size(16.dp), tint = ink)
        Text(text, color = ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Räume (Sauger) bzw. Zonen (Mäher) zum Antippen; keine Auswahl = alles. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AreaChips(app: SceneAppliance?, kind: ApplianceKind, areas: List<Int>, onChange: (List<Int>) -> Unit) {
    val g = LocalGlass.current
    val accent = kindAccent(kind)
    val names: Map<Int, String> = when (val m = app?.map) {
        is VacuumMap -> roomNames(m.rooms)
        is MowerMap -> m.zones.associate { it.id to zoneName(it.name, it.id) }
        else -> emptyMap()
    }
    // Gespeicherte Räume behalten, auch wenn die Karte gerade fehlt
    val shown = names + areas.filterNot { it in names }.associateWith { "#$it" }
    if (shown.isEmpty()) {
        Text(stringResource(R.string.scene_app_no_map), color = g.soft, fontSize = 13.sp)
        return
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val all = areas.isEmpty()
        AreaChip(stringResource(if (kind == ApplianceKind.MOWER) R.string.scene_app_all_zones else R.string.scene_app_all_rooms), all, accent) { onChange(emptyList()) }
        shown.forEach { (id, name) ->
            val on = id in areas
            AreaChip(name, on, accent) { onChange(if (on) areas - id else areas + id) }
        }
    }
}

@Composable
private fun AreaChip(label: String, selected: Boolean, accent: Color, onClick: () -> Unit) {
    val g = LocalGlass.current
    Box(
        Modifier.height(36.dp).clip(RoundedCornerShape(18.dp)).background(if (selected) accent else g.chip).clickable(onClick = onClick).padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = if (selected) Ink else g.ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1) }
}

// --- Auswahl ------------------------------------------------------------------------------------

/** Kachel in „Geräte hinzufügen“: Geräte, die in Szenen nichts tun können, mit Begründung statt wählbar. */
@Composable
internal fun AppliancePickTile(a: SceneAppliance, already: Boolean, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val capable = a.kind.sceneCapable
    val bg = if (selected) Ink else Ink.copy(alpha = 0.06f)
    Box(
        modifier.height(132.dp).alpha(if (already) 0.5f else 1f).clip(RoundedCornerShape(22.dp)).background(if (capable) bg else Ink.copy(alpha = 0.03f))
            .clickable(enabled = capable && !already, onClickLabel = a.name, onClick = onClick),
    ) {
        Column(Modifier.fillMaxSize().padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            ApplianceArt(a.kind, 50.dp, muted = !capable)
            Text(a.name, color = if (selected) Color.White else Ink.copy(alpha = if (capable) 1f else 0.7f), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
            val sub = when {
                already -> stringResource(R.string.scene_already_in)
                !capable -> stringResource(if (a.kind == ApplianceKind.WATER) R.string.scene_app_not_for_scenes_water else R.string.scene_app_not_for_scenes)
                !a.online -> stringResource(R.string.state_offline)
                else -> null
            }
            sub?.let { Text(it, color = if (selected) Color.White.copy(alpha = 0.7f) else Ink.copy(alpha = 0.62f), fontSize = 12.sp, textAlign = TextAlign.Center, maxLines = 2, lineHeight = 15.sp) }
        }
        if (selected) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(10.dp).size(26.dp).clip(CircleShape).background(Color(0xFFFFC24F)),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Outlined.Check, null, Modifier.size(16.dp), tint = Ink) }
        }
    }
}

// --- Einstellfenster ----------------------------------------------------------------------------

/**
 * Programm starten im Einstellfenster: links Bild und Zustand jetzt, rechts Programm, Zeit und was passiert, wenn
 * das Gerät beim Ausführen nicht bereit ist.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ApplianceSheet(
    app: SceneAppliance?,
    action: ApplianceAction.Start,
    sceneName: String,
    onLoad: () -> Unit,
    onChange: (ApplianceAction) -> Unit,
    onDismiss: () -> Unit,
) {
    val noRipple = remember { MutableInteractionSource() }
    val kind = app?.kind ?: ApplianceKind.OTHER
    LaunchedEffect(action.applianceId) { onLoad() }
    BackHandler(onBack = onDismiss)
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().background(Color(0xFF050814).copy(alpha = 0.4f)).clickable(noRipple, null, onClick = onDismiss))
        CompositionLocalProvider(LocalContentColor provides Ink) {
            Column(
                Modifier.align(Alignment.Center).width(1000.dp).height(680.dp)
                    .shadow(40.dp, RoundedCornerShape(40.dp)).clip(RoundedCornerShape(40.dp)).background(Color(0xFFF6F7FA))
                    .clickable(noRipple, null) {}.padding(horizontal = 34.dp, vertical = 28.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(app?.name ?: stringResource(R.string.device_unknown), fontSize = 32.sp)
                        Text(stringResource(R.string.scene_app_in, sceneName), color = Ink.copy(alpha = 0.62f), fontSize = 15.sp)
                    }
                    Box(
                        Modifier.size(52.dp).clip(CircleShape).background(Ink.copy(alpha = 0.07f)).clickable(onClickLabel = stringResource(R.string.action_close), onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) { Icon(Icons.Outlined.Close, stringResource(R.string.action_close), tint = Ink) }
                }
                Row(Modifier.weight(1f).padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(40.dp)) {
                    Column(Modifier.width(260.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        ApplianceArt(kind, 180.dp)
                        if (app != null) NowCard(app)
                    }
                    Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState())) {
                        SheetLabel(stringResource(R.string.scene_app_program))
                        val programs = app?.programs.orEmpty()
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SheetChip(stringResource(R.string.scene_app_program_device), action.programKey == null) { onChange(action.copy(programKey = null)) }
                            programs.forEach { (key, name) -> SheetChip(name, action.programKey == key) { onChange(action.copy(programKey = key)) } }
                        }
                        if (programs.isEmpty()) Text(stringResource(R.string.scene_app_programs_loading), color = Ink.copy(alpha = 0.62f), fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp, start = 4.dp))

                        SheetLabel(stringResource(R.string.scene_app_when), Modifier.padding(top = 22.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            SheetChip(stringResource(R.string.scene_app_now), action.at == null, Modifier.width(130.dp)) { onChange(action.copy(at = null)) }
                            TimeStepper(kind, action.at, Modifier.weight(1f)) { onChange(action.copy(at = it)) }
                        }
                        Text(
                            stringResource(if (kind.finishTime) R.string.scene_app_time_hint_finish else R.string.scene_app_time_hint_start),
                            color = Ink.copy(alpha = 0.62f), fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp, start = 4.dp),
                        )

                        SheetLabel(stringResource(R.string.scene_app_not_ready), Modifier.padding(top = 22.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            RadioRow(stringResource(R.string.scene_app_skip), !action.catchUp) { onChange(action.copy(catchUp = false)) }
                            RadioRow(stringResource(R.string.scene_app_catch_up, ApplianceAction.CATCH_UP_HOURS.toInt()), action.catchUp) { onChange(action.copy(catchUp = true)) }
                        }
                    }
                }
                Box(
                    Modifier.padding(top = 16.dp).fillMaxWidth().height(60.dp).clip(RoundedCornerShape(30.dp)).background(Ink).clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) { Text(stringResource(R.string.action_done), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) }
            }
        }
    }
}

@Composable
private fun SheetLabel(text: String, modifier: Modifier = Modifier) {
    Text(text.uppercase(), color = Ink.copy(alpha = 0.62f), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.6.sp, modifier = modifier.padding(start = 4.dp, bottom = 10.dp))
}

@Composable
private fun SheetChip(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.height(48.dp).clip(RoundedCornerShape(24.dp)).background(if (selected) Ink else Ink.copy(alpha = 0.07f)).clickable(onClick = onClick).padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = if (selected) Color.White else Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1) }
}

/** Uhrzeit in 15-Minuten-Schritten; ohne Uhrzeit startet der erste Tipp bei einer sinnvollen Vorgabe. */
@Composable
private fun TimeStepper(kind: ApplianceKind, at: String?, modifier: Modifier, onChange: (String) -> Unit) {
    val time = at?.let { runCatching { LocalTime.parse(it) }.getOrNull() }
    val selected = time != null
    fun shift(minutes: Long) {
        val base = time ?: LocalTime.now().withMinute(0).withSecond(0).withNano(0).plusHours(if (kind.finishTime) 4 else 2)
        onChange((if (time == null) base else base.plusMinutes(minutes)).format(HM))
    }
    val fg = if (selected) Color.White else Ink
    Row(
        modifier.height(48.dp).clip(RoundedCornerShape(24.dp)).background(if (selected) Ink else Ink.copy(alpha = 0.07f)).padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(42.dp).clip(CircleShape).background(fg.copy(alpha = 0.14f)).clickable(onClickLabel = stringResource(R.string.scene_app_earlier)) { shift(-15) }, contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Remove, stringResource(R.string.scene_app_earlier), tint = fg)
        }
        Text(
            time?.let { timeLabel(kind, it.format(HM)) } ?: stringResource(if (kind.finishTime) R.string.scene_app_pick_finish else R.string.scene_app_pick_start),
            color = fg, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
            modifier = Modifier.weight(1f).clickable { if (time == null) shift(0) },
        )
        Box(Modifier.size(42.dp).clip(CircleShape).background(fg.copy(alpha = 0.14f)).clickable(onClickLabel = stringResource(R.string.scene_app_later)) { shift(15) }, contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Add, stringResource(R.string.scene_app_later), tint = fg)
        }
    }
}

@Composable
private fun RadioRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(52.dp).clip(RoundedCornerShape(26.dp)).background(Color.White)
            .border(2.dp, if (selected) Ink else Ink.copy(alpha = 0.1f), RoundedCornerShape(26.dp)).clickable(onClick = onClick).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(22.dp).clip(CircleShape).border(2.dp, Ink, CircleShape), contentAlignment = Alignment.Center) {
            if (selected) Box(Modifier.size(12.dp).clip(CircleShape).background(Ink))
        }
        Text(label, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** Zustand jetzt: Verbindung, Fernstart, Tür. */
@Composable
private fun NowCard(app: SceneAppliance) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Color.White).padding(horizontal = 18.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.scene_app_now_state).uppercase(), color = Ink.copy(alpha = 0.62f), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.4.sp)
        if (!app.online) StatusLine(stringResource(R.string.state_offline), false)
        else {
            if (app.running) StatusLine(stringResource(R.string.scene_app_running), false)
            StatusLine(stringResource(if (app.remoteStart == true) R.string.scene_app_remote_on else R.string.scene_app_remote_off), app.remoteStart == true)
            app.doorOpen?.let { StatusLine(stringResource(if (it) R.string.hc_door_open else R.string.hc_door_closed), !it) }
        }
    }
}

@Composable
private fun StatusLine(text: String, ok: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(if (ok) Icons.Outlined.Check else Icons.Outlined.ErrorOutline, null, Modifier.size(16.dp), tint = if (ok) OkInk else WarnInk)
        Text(text, color = if (ok) Ink else WarnInk, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}
