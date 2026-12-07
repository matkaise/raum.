package app.raum.ui.scenes

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.raum.R
import app.raum.domain.models.Device
import app.raum.domain.models.Scene
import app.raum.domain.usecases.PendingScene
import app.raum.domain.usecases.SceneStep
import app.raum.ui.components.moodSky
import app.raum.ui.theme.LocalGlass
import app.raum.ui.theme.glass
import kotlinx.coroutines.delay
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val Ink = Color(0xFF10131F)
private val Amber = Color(0xFFFFC24F)

/** Schnellwahl im Fenster „Wann?“. */
private val PRESETS = listOf(0, 30, 60, 120, 300, 600, 900, 1800)

/** „30 s“, „2 min“, „1:30 min“, „1 h“, „1 h 30 min“. */
fun durationText(seconds: Int): String {
    val h = seconds / 3600
    val m = seconds % 3600 / 60
    val s = seconds % 60
    return when {
        h > 0 -> if (m > 0) "$h h $m min" else "$h h"
        m > 0 -> if (s > 0) "$m:${s.toString().padStart(2, '0')} min" else "$m min"
        else -> "$s s"
    }
}

/** „Sofort“ bzw. „nach 2 min“. */
@Composable
fun delayLabel(seconds: Int): String =
    if (seconds <= 0) stringResource(R.string.scene_delay_now) else stringResource(R.string.scene_delay_after, durationText(seconds))

/** Countdown „1:42“ bzw. „12:05“ bzw. „1:02:05“. */
fun countdownText(seconds: Long): String {
    val s = seconds.coerceAtLeast(0)
    val h = s / 3600
    val m = s % 3600 / 60
    val r = s % 60
    return if (h > 0) "$h:${m.toString().padStart(2, '0')}:${r.toString().padStart(2, '0')}" else "$m:${r.toString().padStart(2, '0')}"
}

/** Aktuelle Zeit, jede Sekunde neu – für Countdowns. */
@Composable
fun rememberTicker(): Instant {
    val now by produceState(Instant.now()) {
        while (true) { value = Instant.now(); delay(1_000 - System.currentTimeMillis() % 1_000) }
    }
    return now
}

// --- Editor -------------------------------------------------------------------------------------

/** Chip oben rechts auf jeder Gerätekarte: „Sofort“ (grau) oder „nach 2 min“ (gelb). */
@Composable
internal fun DelayChip(seconds: Int, onClick: () -> Unit) {
    val g = LocalGlass.current
    val delayed = seconds > 0
    val label = delayLabel(seconds)
    // Sofort: nur ein Uhr-Knopf, damit der Gerätename Platz hat; verzögert: gelb mit Zeit
    if (!delayed) {
        val desc = stringResource(R.string.scene_delay_title) + " " + label
        Box(
            Modifier.size(40.dp).clip(CircleShape).background(g.chip).clickable(onClickLabel = desc, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Outlined.Schedule, desc, Modifier.size(20.dp), tint = g.ink) }
        return
    }
    Row(
        Modifier.height(36.dp).clip(RoundedCornerShape(18.dp)).background(Amber)
            .clickable(onClickLabel = stringResource(R.string.scene_delay_title), onClick = onClick).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Kurz „2 min“ – die Uhr sagt schon „nach“; vorgelesen wird „Wann? nach 2 min“
        Icon(Icons.Outlined.Schedule, stringResource(R.string.scene_delay_title) + " " + label, Modifier.size(16.dp), tint = Ink)
        Text(durationText(seconds), color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** Gerätebild mit rotem Wolken-Punkt, wenn das Gerät offline ist (statt einer Plakette neben dem Namen). */
@Composable
internal fun OfflineBadge(offline: Boolean, art: @Composable () -> Unit) {
    Box {
        art()
        if (offline) Box(
            Modifier.align(Alignment.BottomEnd).size(22.dp).clip(CircleShape).background(Color.White).padding(2.dp).clip(CircleShape).background(Color(0xFFB3261E)),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Outlined.CloudOff, stringResource(R.string.state_offline), Modifier.size(12.dp), tint = Color.White) }
    }
}

/** Ein Halt im Ablauf: Verzögerung und was dann passiert („11 Lichter aus“ → hier „11 Lichter“). */
data class TimelineStop(val seconds: Int, val summary: String)

/** Ablauf über den Gerätekarten – nur sichtbar, wenn etwas verzögert ist. */
@Composable
internal fun DelayTimeline(stops: List<TimelineStop>) {
    val g = LocalGlass.current
    Column(Modifier.fillMaxWidth().glass(RoundedCornerShape(28.dp), g.glass, g.edge).padding(horizontal = 22.dp, vertical = 14.dp)) {
        Box(Modifier.fillMaxWidth().height(30.dp)) {
            Box(Modifier.align(Alignment.Center).fillMaxWidth().padding(horizontal = 14.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(g.ink.copy(alpha = 0.14f)))
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                stops.forEach { s ->
                    Box(
                        Modifier.size(28.dp).clip(CircleShape).background(if (s.seconds == 0) Ink else Amber).border(3.dp, Ink, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) { if (s.seconds == 0) Icon(Icons.Outlined.PlayArrow, null, Modifier.size(16.dp), tint = Color.White) }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            stops.forEachIndexed { i, s ->
                val align = when (i) { 0 -> TextAlign.Start; stops.lastIndex -> TextAlign.End; else -> TextAlign.Center }
                Column(Modifier.weight(1f), horizontalAlignment = when (align) { TextAlign.Start -> Alignment.Start; TextAlign.End -> Alignment.End; else -> Alignment.CenterHorizontally }) {
                    Text(delayLabel(s.seconds), color = g.ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, textAlign = align)
                    Text(s.summary, color = g.soft, fontSize = 13.sp, textAlign = align, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/**
 * Fenster „Wann?“: Schnellwahl, feiner Regler in 30-s-Schritten und ob die Zeit für alle Geräte dieser Art in der
 * Szene gilt ([groupLabel], etwa „11 Lichter“; null = nur dieses Gerät).
 */
@Composable
internal fun DelaySheet(
    deviceName: String,
    sceneName: String,
    seconds: Int,
    groupLabel: String?,
    onApply: (seconds: Int, all: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val noRipple = remember { MutableInteractionSource() }
    var value by remember { mutableIntStateOf(seconds) }
    var all by remember { mutableStateOf(false) }
    BackHandler(onBack = onDismiss)
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().background(Color(0xFF050814).copy(alpha = 0.4f)).clickable(noRipple, null, onClick = onDismiss))
        CompositionLocalProvider(LocalContentColor provides Ink) {
            Column(
                Modifier.align(Alignment.Center).width(980.dp)
                    .shadow(40.dp, RoundedCornerShape(40.dp)).clip(RoundedCornerShape(40.dp)).background(Color(0xFFF6F7FA))
                    .clickable(noRipple, null) {}.padding(horizontal = 34.dp, vertical = 28.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.scene_delay_title), fontSize = 32.sp)
                        Text(stringResource(R.string.scene_delay_sub, deviceName, sceneName), color = Ink.copy(alpha = 0.62f), fontSize = 15.sp)
                    }
                    Box(
                        Modifier.size(52.dp).clip(CircleShape).background(Ink.copy(alpha = 0.07f)).clickable(onClickLabel = stringResource(R.string.action_close), onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) { Icon(Icons.Outlined.Close, stringResource(R.string.action_close), tint = Ink) }
                }
                Column {
                    SheetLabel(stringResource(R.string.scene_delay_after_start))
                    PRESETS.chunked(4).forEachIndexed { row, chunk ->
                        Row(Modifier.fillMaxWidth().padding(top = if (row > 0) 10.dp else 0.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            chunk.forEach { p ->
                                val sel = value == p
                                Box(
                                    Modifier.weight(1f).height(72.dp).clip(RoundedCornerShape(24.dp)).background(if (sel) Ink else Ink.copy(alpha = 0.07f)).clickable { value = p },
                                    contentAlignment = Alignment.Center,
                                ) { Text(if (p == 0) stringResource(R.string.scene_delay_now) else durationText(p), color = if (sel) Color.White else Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) }
                            }
                        }
                    }
                    Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.scene_delay_finer), color = Ink.copy(alpha = 0.7f), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 4.dp))
                        Row(Modifier.width(280.dp).height(48.dp).clip(RoundedCornerShape(24.dp)).background(Ink.copy(alpha = 0.07f)).padding(3.dp), verticalAlignment = Alignment.CenterVertically) {
                            StepButton(Icons.Outlined.Remove, stringResource(R.string.scene_delay_less)) { value = (value - 30).coerceAtLeast(0) }
                            Text(if (value == 0) stringResource(R.string.scene_delay_now) else durationText(value), fontSize = 17.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
                            StepButton(Icons.Outlined.Add, stringResource(R.string.scene_delay_more)) { value = (value + 30).coerceAtMost(Scene.MAX_DELAY_SECONDS) }
                        }
                        Text(stringResource(R.string.scene_delay_finer_hint), color = Ink.copy(alpha = 0.62f), fontSize = 13.sp)
                    }
                }
                if (groupLabel != null) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SheetLabel(stringResource(R.string.scene_delay_scope))
                    ScopeRow(stringResource(R.string.scene_delay_only, deviceName), !all) { all = false }
                    ScopeRow(stringResource(R.string.scene_delay_all, groupLabel), all) { all = true }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.scene_delay_hint), color = Ink.copy(alpha = 0.62f), fontSize = 14.sp, lineHeight = 19.sp, modifier = Modifier.weight(1f))
                    Box(Modifier.height(56.dp).clip(RoundedCornerShape(28.dp)).clickable(onClick = onDismiss).padding(horizontal = 22.dp), contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.action_cancel), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Box(Modifier.height(56.dp).clip(RoundedCornerShape(28.dp)).background(Ink).clickable { onApply(value, all) }.padding(horizontal = 30.dp), contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.action_apply), color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun SheetLabel(text: String) {
    Text(text.uppercase(), color = Ink.copy(alpha = 0.62f), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.6.sp, modifier = Modifier.padding(start = 4.dp, bottom = 10.dp))
}

@Composable
private fun StepButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Box(Modifier.size(42.dp).clip(CircleShape).background(Color.White).clickable(onClickLabel = label, onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, label, tint = Ink)
    }
}

@Composable
private fun ScopeRow(label: String, selected: Boolean, onClick: () -> Unit) {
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

// --- Laufende Szene -----------------------------------------------------------------------------

/** „11 Lichter · 1 Haushaltsgerät“ für einen Schritt. */
@Composable
fun stepSummary(step: SceneStep, byId: Map<java.util.UUID, Device>): String =
    deviceMix(step.deviceIds.mapNotNull { byId[it] }, step.appliances.size)

/**
 * Szenenkarte, solange verzögerte Schritte ausstehen: Countdown bis zum nächsten Schritt, was erledigt ist und was
 * noch kommt, „Abbrechen“ (nur das Ausstehende) und „Jetzt“ (alles sofort).
 */
@Composable
fun PendingSceneCard(p: PendingScene, byId: Map<java.util.UUID, Device>, onCancel: () -> Unit, onNow: () -> Unit, modifier: Modifier = Modifier) {
    val now = rememberTicker()
    val next = p.next
    val total = Duration.between(p.startedAt, p.endsAt).seconds.coerceAtLeast(1)
    val left = next?.let { Duration.between(now, p.dueAt(it)).seconds } ?: 0
    val progress = (Duration.between(p.startedAt, now).seconds.toFloat() / total).coerceIn(0f, 1f)
    val shape = RoundedCornerShape(28.dp)
    Column(
        modifier.height(290.dp).clip(shape).background(Brush.verticalGradient(moodSky(p.icon))).border(3.dp, Amber, shape).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.size(70.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxSize()) {
                    val w = 7.dp.toPx()
                    val arc = Size(size.width - w, size.height - w)
                    drawArc(Color.White.copy(alpha = 0.18f), 0f, 360f, false, Offset(w / 2, w / 2), arc, style = Stroke(w))
                    drawArc(Amber, -90f, 360f * progress, false, Offset(w / 2, w / 2), arc, style = Stroke(w, cap = StrokeCap.Round))
                }
                Text(countdownText(left), color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            }
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.scene_pending_running).uppercase(), color = Amber, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.4.sp)
                Text(p.name, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(stringResource(R.string.scene_pending_ends, p.endsAt.atZone(ZoneId.systemDefault()).format(HM)), color = Color.White.copy(alpha = 0.8f), fontSize = 13.sp)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            p.steps.filter { !it.done }.take(3).forEach { s ->
                val secs = Duration.between(now, p.dueAt(s)).seconds
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(if (s == next) Amber else Color.White.copy(alpha = 0.5f)))
                    Text(stepSummary(s, byId), color = Color.White, fontSize = 14.sp, fontWeight = if (s == next) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text(stringResource(R.string.scene_pending_in, countdownText(secs)), color = Color.White.copy(alpha = 0.85f), fontSize = 14.sp)
                }
            }
            if (p.steps.any { it.done }) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Outlined.Check, null, Modifier.size(14.dp), tint = Color(0xFF8FD6A0))
                Text(stringResource(R.string.scene_pending_done_part), color = Color.White.copy(alpha = 0.75f), fontSize = 13.sp)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(24.dp)).background(Color.White.copy(alpha = 0.16f)).border(1.dp, Color.White.copy(alpha = 0.5f), RoundedCornerShape(24.dp)).clickable(onClick = onCancel),
                contentAlignment = Alignment.Center,
            ) { Text(stringResource(R.string.action_cancel), color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
            Box(
                Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(24.dp)).background(Amber).clickable(onClick = onNow),
                contentAlignment = Alignment.Center,
            ) { Text(stringResource(R.string.scene_pending_now), color = Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
        }
    }
}

/** Leiste unten auf jeder Seite, solange eine Szene noch Schritte vor sich hat. */
@Composable
fun PendingSceneBar(p: PendingScene, byId: Map<java.util.UUID, Device>, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    val now = rememberTicker()
    val next = p.next ?: return
    val left = Duration.between(now, p.dueAt(next)).seconds
    Row(
        modifier.height(64.dp).shadow(16.dp, RoundedCornerShape(32.dp)).clip(RoundedCornerShape(32.dp)).background(Ink).padding(start = 24.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.size(12.dp).clip(CircleShape).background(Amber))
        Text(p.name, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Text(stringResource(R.string.scene_pending_bar, stepSummary(next, byId), countdownText(left)), color = Color.White.copy(alpha = 0.85f), fontSize = 16.sp, maxLines = 1)
        Spacer(Modifier.width(2.dp))
        Box(
            Modifier.height(46.dp).clip(RoundedCornerShape(23.dp)).background(Color.White.copy(alpha = 0.14f)).clickable(onClick = onCancel).padding(horizontal = 20.dp),
            contentAlignment = Alignment.Center,
        ) { Text(stringResource(R.string.action_cancel), color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
    }
}

private val HM = DateTimeFormatter.ofPattern("HH:mm")
