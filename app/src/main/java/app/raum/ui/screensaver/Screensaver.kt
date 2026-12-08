package app.raum.ui.screensaver

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryAlert
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.DoorFront
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.Router
import androidx.compose.material.icons.outlined.Thermostat
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.raum.R
import app.raum.grohe.GroheService
import app.raum.homeconnect.HomeConnectService
import app.raum.mova.MovaService
import app.raum.ui.HomeUiState
import app.raum.ui.NoticeKind
import app.raum.ui.components.WeatherIcon
import app.raum.ui.components.formatDegrees
import app.raum.ui.components.rememberLongDateFormatter
import app.raum.ui.household.HcColors
import app.raum.ui.household.HouseholdEntry
import app.raum.ui.household.householdEntries
import app.raum.ui.overview.SkyBackdrop
import app.raum.ui.overview.SkyScene
import app.raum.ui.overview.climateOf
import app.raum.ui.theme.Accent
import app.raum.ui.theme.DarkGlass
import app.raum.ui.theme.LocalGlass
import app.raum.ui.theme.SkyContentTheme
import org.koin.compose.koinInject
import java.time.format.DateTimeFormatter
import java.util.Locale

private val TIME = DateTimeFormatter.ofPattern("HH:mm")
private val Ink = Color(0xFFF3F4F8)
private val IdleBg = Color.White.copy(alpha = 0.07f)
private val IdleFg = Ink.copy(alpha = 0.38f)
/** Offene Tür / Störung: kräftiges Orange – deutlich anders als das Bernstein der Lichter. */
private val Alarm = Color(0xFFFF8F5E)
private val TileSize = 168.dp

/**
 * Ruhebildschirm (Entwurf „raum. Ruhebildschirm“, Variante M „Symbole“): Er ist nur aus der Distanz zu sehen –
 * wer davorsteht, weckt das Panel per Annäherung. Oben große Uhr mit Datum und die Außentemperatur, unten vier
 * große runde Symbole für Licht, Haushalt, Tür/Hinweise und Innenklima. Ist nichts los, bleiben sie dunkel;
 * passiert etwas, leuchten sie in ihrer Farbe mit einer großen Zahl – den Zustand erkennt man an der Farbe,
 * ohne zu lesen. Alles steht still bis auf den Minutenwechsel; der Himmel darunter ist abgedunkelt und unbewegt.
 * Berührung oder Annäherung weckt (die weckende Berührung wird in der Activity verschluckt).
 */
@Composable
fun ScreensaverOverlay(visible: Boolean, state: HomeUiState?, scene: SkyScene) {
    AnimatedVisibility(visible, enter = fadeIn(), exit = fadeOut()) {
        // Immer dunkles Glas: der Himmel ist hier abgedunkelt, auch im hellen Schema
        CompositionLocalProvider(LocalGlass provides DarkGlass) {
            SkyContentTheme {
                SkyBackdrop(scene, animate = false)
                Box(Modifier.fillMaxSize().background(Color(0xFF03050E).copy(alpha = 0.55f))) {
                    Column(
                        Modifier.fillMaxSize().padding(start = 72.dp, end = 72.dp, top = 56.dp, bottom = 64.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(48.dp),
                            verticalAlignment = Alignment.Bottom,
                        ) {
                            Clock(scene, Modifier.weight(1f))
                            Outdoor(scene)
                        }
                        if (state != null) Tiles(state, scene)
                    }
                }
            }
        }
    }
}

@Composable
private fun Clock(scene: SkyScene, modifier: Modifier) {
    val now = scene.now
    Column(modifier) {
        Text(
            now.format(rememberLongDateFormatter()), color = Ink.copy(alpha = 0.72f), fontSize = 46.sp, fontWeight = FontWeight.Medium,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 8.dp),
        )
        Text(
            now.format(TIME), color = Ink.copy(alpha = 0.94f), fontSize = 270.sp, lineHeight = 250.sp, fontWeight = FontWeight.SemiBold,
            letterSpacing = (-10).sp, maxLines = 1, softWrap = false, style = TextStyle(fontFeatureSettings = "tnum"),
        )
    }
}

/** Außentemperatur groß mit Wettersymbol. Ohne Wetter und Außensensor: nichts. */
@Composable
private fun Outdoor(scene: SkyScene) {
    val weather = scene.weather
    val outdoor = scene.outdoorCelsius
    if (weather == null && outdoor == null) return
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(18.dp),
        modifier = Modifier.padding(bottom = 16.dp),
    ) {
        if (weather != null) WeatherIcon(weather.condition, night = scene.sunProgress == null, modifier = Modifier.size(130.dp))
        Text(
            outdoor?.let { formatDegrees(it, decimals = false) } ?: "–",
            color = Ink, fontSize = 160.sp, lineHeight = 160.sp, fontWeight = FontWeight.Light, letterSpacing = (-4).sp, maxLines = 1,
        )
    }
}

/** Ein rundes Symbol unten. [ring] zeichnet einen Fortschrittsring (0..1) in [ringColor] um den Kreis. */
private class Tile(
    val icon: ImageVector,
    val bg: Color = IdleBg,
    val fg: Color = IdleFg,
    val value: String = "",
    val ring: Float? = null,
    val ringColor: Color = Color.Unspecified,
)

@Composable
private fun Tiles(state: HomeUiState, scene: SkyScene) {
    val homeConnect: HomeConnectService = koinInject()
    val grohe: GroheService = koinInject()
    val mova: MovaService = koinInject()
    val hc by homeConnect.state.collectAsStateWithLifecycle()
    val gs by grohe.state.collectAsStateWithLifecycle()
    val ms by mova.state.collectAsStateWithLifecycle()
    val household = householdEntries(hc, gs, ms, homeConnect, scene.now.toInstant(), onlyActive = true)

    val climate = climateOf(state, scene.outdoorSensorId)
    val tiles = listOfNotNull(
        lightTile(state.lightsOn),
        householdTile(household),
        noticeTile(state, stringResource(R.string.screensaver_open)),
        climate.celsius?.let { Tile(Icons.Outlined.Thermostat, Accent.Sensor.copy(alpha = 0.2f), Accent.Sensor, formatDegrees(it, decimals = false)) },
    )
    Row(horizontalArrangement = Arrangement.spacedBy(40.dp)) { tiles.forEach { TileView(it) } }
}

/** Licht: Bernstein mit der Anzahl, wenn welche an sind. */
private fun lightTile(on: Int): Tile =
    if (on > 0) Tile(Icons.Outlined.Lightbulb, Accent.Light, Accent.OnLight, on.toString())
    else Tile(Icons.Outlined.Lightbulb)

/**
 * Haushalt: das wichtigste Gerät, das gerade etwas zu sagen hat – Störung · läuft (Ring mit Restzeit) · fertig ·
 * Hinweis (Nachfüllen). Ist alles ruhig, das Symbol des ersten Geräts gedämpft; ganz ohne Geräte keine Kachel.
 */
private fun householdTile(entries: List<HouseholdEntry>): Tile? {
    if (entries.isEmpty()) return null
    val e = entries.filter { !it.summary.calm }.minByOrNull { rank(it) } ?: return Tile(entries.first().icon)
    val s = e.summary
    return when {
        s.alert -> Tile(e.icon, Alarm, Accent.OnHeat, "!")
        s.running -> Tile(
            e.icon, s.accent.copy(alpha = 0.16f), Ink, s.remainingSeconds?.let(::shortDuration).orEmpty(),
            ring = if (s.spinning) 1f else s.progress, ringColor = s.accent,
        )
        s.done -> Tile(e.icon, HcColors.Done, HcColors.OnAccent, "✓")
        s.subAlert -> Tile(e.icon, IdleBg, Accent.Warn, "!", ring = 1f, ringColor = Accent.Warn.copy(alpha = 0.6f))
        else -> Tile(e.icon, s.accent.copy(alpha = 0.16f), s.accent) // geplanter Start
    }
}

private fun rank(e: HouseholdEntry): Int = with(e.summary) {
    when {
        alert -> 0
        running -> 1
        done -> 2
        subAlert -> 3
        else -> 4
    }
}

/** „42′“ unter einer Stunde, sonst „1:20“ – kurz genug für die Kachel. */
private fun shortDuration(seconds: Long): String {
    val m = ((seconds + 59) / 60).coerceAtLeast(0)
    return if (m < 60) "$m′" else String.format(Locale.ROOT, "%d:%02d", m / 60, m % 60)
}

/** Tür/Hinweise: offene Tür orange mit „auf“; andere Meldungen (offline, Batterie) gelb mit „!“; sonst die Tür gedämpft. */
private fun noticeTile(state: HomeUiState, openLabel: String): Tile {
    if (state.notices.any { it.kind == NoticeKind.OPEN }) return Tile(Icons.Outlined.DoorFront, Alarm, Accent.OnHeat, openLabel)
    val other = state.notices.firstOrNull() ?: return Tile(Icons.Outlined.DoorFront)
    val icon = when (other.kind) {
        NoticeKind.OFFLINE -> Icons.Outlined.CloudOff
        NoticeKind.LOW_BATTERY -> Icons.Outlined.BatteryAlert
        NoticeKind.BORDER_ROUTER -> Icons.Outlined.Router
        NoticeKind.OPEN -> Icons.Outlined.DoorFront
    }
    return Tile(icon, IdleBg, Accent.Warn, "!", ring = 1f, ringColor = Accent.Warn.copy(alpha = 0.6f))
}

@Composable
private fun TileView(t: Tile) {
    Box(Modifier.size(TileSize).background(t.bg, CircleShape), contentAlignment = Alignment.Center) {
        t.ring?.let { p ->
            Canvas(Modifier.fillMaxSize()) {
                val w = 10.dp.toPx()
                val inset = w / 2
                val arcSize = androidx.compose.ui.geometry.Size(size.width - w, size.height - w)
                val topLeft = androidx.compose.ui.geometry.Offset(inset, inset)
                drawArc(t.ringColor.copy(alpha = 0.22f), 0f, 360f, false, topLeft, arcSize, style = Stroke(w))
                if (p > 0f) drawArc(t.ringColor, -90f, 360f * p.coerceIn(0f, 1f), false, topLeft, arcSize, style = Stroke(w, cap = StrokeCap.Round))
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(t.icon, null, Modifier.size(56.dp), tint = t.fg)
            if (t.value.isNotEmpty()) {
                Text(
                    t.value, color = t.fg, fontSize = 56.sp, lineHeight = 60.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                )
            }
        }
    }
}
