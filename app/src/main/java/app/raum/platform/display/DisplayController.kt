package app.raum.platform.display

import app.raum.R
import androidx.annotation.StringRes

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.log10

enum class SleepAction(@StringRes val labelRes: Int) { SCREENSAVER(R.string.sleep_screensaver), DISPLAY_OFF(R.string.sleep_display_off) }

data class DisplaySettings(
    /** null = nie in den Ruhezustand */
    val sleepAfterSeconds: Int? = 120,
    val sleepAction: SleepAction = SleepAction.SCREENSAVER,
    val proximityWake: Boolean = true,
    /**
     * So lange muss der Näherungssensor durchgehend „nah“ melden, bevor er das Panel weckt (Hysterese):
     * Wer nur vorbeiläuft, löst den Sensor kürzer aus. 0 = sofort bei jeder Änderung (altes Verhalten).
     */
    val proximityDwellMs: Int = 1000,
    val autoBrightness: Boolean = true,
    val manualBrightness: Float = 0.7f,
    val minBrightness: Float = 0.08f,
    val maxBrightness: Float = 1.0f,
)

enum class DisplayMode { ACTIVE, SCREENSAVER, OFF }

/** Abbildung Umgebungslicht → Displayhelligkeit (logarithmisch, wie das Auge wahrnimmt). */
object BrightnessCurve {
    /** 0 lx → min, ab ~1000 lx (helles Tageslicht innen) → max. */
    fun target(lux: Float, min: Float, max: Float): Float {
        val t = (log10(lux.coerceAtLeast(0f) + 1f) / log10(1001f)).coerceIn(0f, 1f)
        return min + (max - min) * t
    }
}

/**
 * Steuert Ruhezustand und Helligkeit des Panels (Spez. 4.1, M5).
 *
 * Plattformunabhängig: Sensorwerte kommen als Flows, die Zeit über [nowMs]. Die Android-Seite
 * (Fensterhelligkeit, Display aus/an) setzt nur um, was [mode] und [brightness] vorgeben.
 */
class DisplayController(
    private val settings: StateFlow<DisplaySettings>,
    private val lux: Flow<Float?>,
    private val proximityNear: Flow<Boolean?>,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** Darf das Display wirklich ausgeschaltet werden (nur als Device Owner)? */
    private val canTurnOff: () -> Boolean = { false },
    private val tickMs: Long = 500,
    /** Zuletzt gelernter Ruhezustand des Näherungssensors (null = noch unbekannt), siehe [restingNear]. */
    restingNear: Boolean? = null,
    /** Meldet einen neu gelernten Ruhezustand, damit er einen Neustart übersteht. */
    private val onRestingLearned: (Boolean) -> Unit = {},
) {
    private val _mode = MutableStateFlow(DisplayMode.ACTIVE)
    val mode: StateFlow<DisplayMode> = _mode.asStateFlow()

    private val _brightness = MutableStateFlow(settings.value.manualBrightness)
    /** Fensterhelligkeit 0..1 */
    val brightness: StateFlow<Float> = _brightness.asStateFlow()

    private val _lux = MutableStateFlow<Float?>(null)
    val currentLux: StateFlow<Float?> = _lux.asStateFlow()
    /** Gedeuteter Rohzustand des Sensors – je nach HAL auch in Ruhe „nah“. */
    private val _near = MutableStateFlow<Boolean?>(null)
    private val _presence = MutableStateFlow<Boolean?>(null)
    /** true = jemand vor dem Panel, d. h. der Sensor weicht von seinem Ruhezustand ab. */
    val currentNear: StateFlow<Boolean?> = _presence.asStateFlow()

    /**
     * Ruhezustand des Sensors („niemand da“). Nötig, weil nicht jedes HAL „nah“ meint, wenn es nah sagt: Das
     * Rockchip-Panel meldet in Ruhe dauerhaft 0 („nah“) und springt nur auf 1, solange jemand davor ist.
     *
     * Gelernt in zwei Stufen: Der Sensor meldet beim Start keinen Anfangswert, das erste Ereignis ist also ein
     * Wechsel *weg* von der Ruhe (vorläufig). Danach gilt der Zustand, in dem der Sensor insgesamt deutlich am
     * meisten Zeit verbringt – das wird gespeichert und gilt nach einem Neustart sofort.
     */
    @Volatile private var restingNear: Boolean? = restingNear
    private var restingConfirmed = restingNear != null
    @Volatile private var nearSince = nowMs()
    /** Bisher gemessene Zeit je Zustand (ohne die laufende Phase). */
    private var msNear = 0L
    private var msFar = 0L

    @Volatile private var lastActivity = nowMs()
    private var started = false

    fun start() {
        if (started) return
        started = true
        scope.launch { lux.collect { _lux.value = it } }
        scope.launch {
            proximityNear.collect { near ->
                val before = _near.value
                _near.value = near
                if (near == null) { _presence.value = null; return@collect }
                if (near == before) return@collect
                val now = nowMs()
                if (before == null) {
                    if (restingNear == null) restingNear = !near
                } else {
                    if (before) msNear += now - nearSince else msFar += now - nearSince
                }
                nearSince = now
                val present = isPresence(near)
                _presence.value = present
                onProximityChange(present)
            }
        }
        scope.launch {
            while (true) {
                tick()
                delay(tickMs)
            }
        }
    }

    private var pendingWake: Job? = null

    private fun isPresence(near: Boolean): Boolean = restingNear?.let { near != it } ?: near

    private fun onProximityChange(present: Boolean) {
        pendingWake?.cancel()
        pendingWake = null
        val s = settings.value
        if (!s.proximityWake) return
        // Im aktiven Zustand hält jede Bewegung vor dem Panel es wach.
        if (_mode.value == DisplayMode.ACTIVE) { userActivity(); return }
        if (s.proximityDwellMs <= 0) {
            // Sofort: jede Änderung weckt, auch die Rückkehr in den Ruhezustand.
            wake()
        } else if (present) {
            // Hysterese: erst wecken, wenn jemand die ganze Verweildauer über vor dem Panel bleibt. Kehrt der Sensor
            // vorher in den Ruhezustand zurück, bricht diese Änderung das Warten ab – Vorbeigehen weckt so nicht.
            pendingWake = scope.launch {
                delay(s.proximityDwellMs.toLong())
                if (_presence.value == true && settings.value.proximityWake) wake()
            }
        }
    }

    /** Berührung o. Ä. im aktiven Zustand. */
    fun userActivity() {
        lastActivity = nowMs()
    }

    /** Aus Ruhezustand/Display aus aufwecken. */
    fun wake() {
        lastActivity = nowMs()
        if (_mode.value != DisplayMode.ACTIVE) {
            _mode.value = DisplayMode.ACTIVE
            // Beim Aufwecken sofort passende Helligkeit statt langsamem Hochfahren
            _brightness.value = targetBrightness()
        }
    }

    /** Sofort in den Ruhezustand (z. B. Taste „Bildschirm aus“). */
    fun sleepNow() = goToSleep()

    internal fun tick() {
        learnResting()
        val s = settings.value
        val timeout = s.sleepAfterSeconds
        if (_mode.value == DisplayMode.ACTIVE && timeout != null && nowMs() - lastActivity >= timeout * 1000L) {
            goToSleep()
        }
        val target = targetBrightness()
        val current = _brightness.value
        // Sanfte Annäherung, kleine Schwankungen ignorieren (kein Flackern)
        val next = if (abs(target - current) < 0.01f) target else current + (target - current) * 0.35f
        if (abs(next - current) >= 0.005f || next == target) _brightness.value = next
    }

    private fun learnResting() {
        val n = _near.value ?: return
        // Ältere Messungen allmählich vergessen, damit sich das Bild anpassen kann (Umhängen, anderes HAL)
        if (msNear + msFar > RESTING_WINDOW_MS) { msNear /= 2; msFar /= 2 }
        val running = nowMs() - nearSince
        val near = msNear + if (n) running else 0L
        val far = msFar + if (!n) running else 0L
        if (near + far < RESTING_MIN_OBSERVED_MS) return
        val candidate = when {
            near >= far * RESTING_DOMINANCE -> true
            far >= near * RESTING_DOMINANCE -> false
            else -> return
        }
        if (candidate == restingNear && restingConfirmed) return
        val changed = candidate != restingNear
        restingNear = candidate
        restingConfirmed = true
        if (changed) {
            _presence.value = n != candidate
            if (_presence.value != true) pendingWake?.cancel()
        }
        onRestingLearned(candidate)
    }

    private fun goToSleep() {
        val s = settings.value
        _mode.value = if (s.sleepAction == SleepAction.DISPLAY_OFF && canTurnOff()) DisplayMode.OFF else DisplayMode.SCREENSAVER
    }

    private fun targetBrightness(): Float {
        val s = settings.value
        return when (_mode.value) {
            DisplayMode.OFF -> 0f
            DisplayMode.SCREENSAVER -> minOf(s.minBrightness, 0.05f)
            DisplayMode.ACTIVE -> {
                val l = _lux.value
                if (s.autoBrightness && l != null) BrightnessCurve.target(l, s.minBrightness, s.maxBrightness)
                else s.manualBrightness
            }
        }.coerceIn(0f, 1f)
    }

    companion object {
        /** Erst nach so viel beobachteter Zeit wird der Ruhezustand aus den Messungen bestimmt. */
        const val RESTING_MIN_OBSERVED_MS = 60_000L
        /** Ruhe ist der Zustand mit mindestens so viel mehr Zeit als der andere. */
        const val RESTING_DOMINANCE = 3L
        const val RESTING_WINDOW_MS = 6 * 3_600_000L
    }
}
