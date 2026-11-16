package app.raum.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/*
 * Umsortieren wie auf dem iPhone-Homescreen: lange drücken – alle Tasten wackeln, die gedrückte hebt sich und folgt dem
 * Finger, die anderen rücken nach. Solange es wackelt, lässt sich jede Taste sofort ziehen; ein Tipp oder ein paar
 * Sekunden Ruhe beenden das Umsortieren. Die Tasten sind gleich groß und stehen in einer Reihe (oder Spalte).
 */

@Stable
class ReorderState {
    /** Tasten wackeln – Tippen wählt nichts, sondern beendet das Umsortieren. */
    var editing by mutableStateOf(false)
        internal set
    internal var dragKey by mutableStateOf<String?>(null)
    /** Lage der gezogenen Taste entlang der Reihe (px) */
    internal var dragPos by mutableFloatStateOf(0f)
    internal var pointer = 0f
    internal var grab = 0f
    internal var lo = 0
    internal var hi = 0
    internal var local by mutableStateOf<List<String>>(emptyList())
    /** Eben abgelegte Folge, bis die gespeicherte nachkommt (Datenbank, Einstellungen) */
    internal var committed by mutableStateOf<List<String>?>(null)
    internal var touched by mutableIntStateOf(0)

    fun stop() { editing = false; dragKey = null }
}

@Composable
fun rememberReorderState() = remember { ReorderState() }

/**
 * Reihe aus gleich großen Tasten [keys], die sich per langem Druck umsortieren lassen. [onReorder] bekommt die neue
 * Folge; fehlt es, bleibt die Reihe fest. [movable] = false hält eine Taste an ihrem Platz (z. B. „Hinzufügen“ am Ende).
 * Liegt die Reihe in einem Scroll-Bereich, rollt [scroll] mit, wenn eine Taste an den Rand gezogen wird.
 */
@Composable
fun ReorderableLine(
    keys: List<String>,
    itemWidth: Dp,
    itemHeight: Dp,
    spacing: Dp,
    onReorder: ((List<String>) -> Unit)?,
    modifier: Modifier = Modifier,
    vertical: Boolean = false,
    state: ReorderState = rememberReorderState(),
    scroll: ScrollState? = null,
    shape: Shape = RoundedCornerShape(30.dp),
    movable: (String) -> Boolean = { true },
    item: @Composable (key: String) -> Unit,
) {
    val density = LocalDensity.current
    val pitch = with(density) { ((if (vertical) itemHeight else itemWidth) + spacing).toPx() }
    // Abgelegte Folge zeigen, bis die gespeicherte gleich ist – sonst springt die Taste kurz zurück
    val committed = state.committed?.takeIf { it != keys && it.toSet() == keys.toSet() }
    LaunchedEffect(keys) { state.committed?.let { c -> if (c == keys || c.toSet() != keys.toSet()) state.committed = null } }
    val shown = state.local.takeIf { state.dragKey != null } ?: committed ?: keys
    val currentKeys by rememberUpdatedState(keys)
    val currentShown by rememberUpdatedState(shown)
    val currentPitch by rememberUpdatedState(pitch)
    val canMove by rememberUpdatedState { k: String -> onReorder != null && movable(k) }
    val currentOnReorder by rememberUpdatedState(onReorder)
    val haptic by rememberUpdatedState(LocalHapticFeedback.current)

    fun dragTo(p: Float) {
        state.pointer = p
        val k = state.dragKey ?: return
        val pos = (p - state.grab).coerceIn(state.lo * currentPitch, state.hi * currentPitch)
        state.dragPos = pos
        val list = state.local
        val from = list.indexOf(k)
        val target = (pos / currentPitch).roundToInt().coerceIn(state.lo, state.hi)
        if (from >= 0 && target != from) {
            state.local = list.toMutableList().apply { add(target, removeAt(from)) }
            haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
        }
    }

    fun startDrag(slot: Int, p: Float): Boolean {
        val list = currentShown
        val k = list.getOrNull(slot) ?: return false
        if (!canMove(k)) return false
        // Bewegen nur innerhalb des zusammenhängenden Bereichs beweglicher Tasten
        var lo = slot
        while (lo > 0 && canMove(list[lo - 1])) lo--
        var hi = slot
        while (hi < list.lastIndex && canMove(list[hi + 1])) hi++
        state.lo = lo; state.hi = hi
        state.local = list
        state.grab = p - slot * currentPitch
        state.dragPos = slot * currentPitch
        state.pointer = p
        state.dragKey = k
        return true
    }

    fun endDrag() {
        val result = state.local
        if (state.dragKey == null) return
        state.dragKey = null
        state.touched++
        if (result != currentKeys) {
            state.committed = result
            currentOnReorder?.invoke(result)
        } else state.committed = null
    }

    // Ein paar Sekunden ohne Berührung: Umsortieren beenden
    LaunchedEffect(state.editing, state.touched, state.dragKey) {
        if (state.editing && state.dragKey == null) { delay(IDLE_MS); state.editing = false }
    }
    // An den Rand gezogen: Leiste rollt mit
    if (scroll != null) {
        LaunchedEffect(state.dragKey) {
            if (state.dragKey == null) return@LaunchedEffect
            val edge = with(density) { 80.dp.toPx() }
            val step = with(density) { 14.dp.toPx() }
            while (state.dragKey != null) {
                val view = scroll.viewportSize.toFloat()
                val at = state.pointer - scroll.value
                val speed = when {
                    view <= 0f -> 0f
                    at < edge -> -(edge - at) / edge
                    at > view - edge -> (at - (view - edge)) / edge
                    else -> 0f
                }.coerceIn(-1f, 1f)
                if (speed != 0f) {
                    val used = scroll.scrollBy(speed * step)
                    if (used != 0f) dragTo(state.pointer + used)
                }
                withFrameNanos { }
            }
        }
    }

    val gesture = Modifier.pointerInput(vertical) {
        fun main(o: Offset) = if (vertical) o.y else o.x
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val at = main(down.position)
            val slot = (at / currentPitch).toInt()
            if (at < 0f || slot >= currentShown.size) return@awaitEachGesture
            state.touched++
            val slop = viewConfiguration.touchSlop
            if (!state.editing) {
                if (!canMove(currentShown[slot])) return@awaitEachGesture
                // Lange drücken, ohne zu wischen (sonst rollt die Leiste)
                val cancelled = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                    var gone = false
                    while (!gone) {
                        val c = awaitPointerEvent(PointerEventPass.Main).changes.firstOrNull { it.id == down.id }
                        gone = c == null || !c.pressed || (c.position - down.position).getDistance() > slop
                    }
                    true
                }
                if (cancelled != null) return@awaitEachGesture
                state.editing = true
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            } else {
                // Wackelt schon: Ziehen sofort, Tippen beendet
                while (true) {
                    val c = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                    if (!c.pressed) { c.consume(); state.stop(); return@awaitEachGesture }
                    if ((c.position - down.position).getDistance() > slop) { c.consume(); break }
                }
            }
            val dragging = startDrag(slot, at)
            // Bis zum Loslassen alles hier verbrauchen: kein Tipp auf die Taste, kein Rollen der Leiste
            while (true) {
                val c = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                c.consume()
                if (!c.pressed) break
                if (dragging) dragTo(main(c.position))
            }
            if (dragging) endDrag()
        }
    }

    val n = shown.size
    val total = if (n == 0) 0.dp else (if (vertical) itemHeight else itemWidth) * n + spacing * (n - 1)
    val wobble = if (state.editing) {
        rememberInfiniteTransition(label = "wobble").animateFloat(-1f, 1f, infiniteRepeatable(tween(140), RepeatMode.Reverse), label = "wobble")
    } else null
    val amp = if (vertical) 2.2f else 1.6f

    Box(modifier.then(if (vertical) Modifier.size(itemWidth, total) else Modifier.size(total, itemHeight)).then(gesture)) {
        shown.forEachIndexed { i, k ->
            key(k) {
                val dragged = state.dragKey == k
                val target = i * pitch
                val pos = remember { Animatable(target) }
                LaunchedEffect(target, dragged) {
                    if (dragged) snapshotFlow { state.dragPos }.collect { pos.snapTo(it) }
                    else pos.animateTo(target, spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow))
                }
                val lift by animateFloatAsState(if (dragged) 1f else 0f, label = "lift")
                val side = if (i % 2 == 0) 1f else -1f
                Box(
                    Modifier
                        .offset { val v = pos.value.roundToInt(); if (vertical) IntOffset(0, v) else IntOffset(v, 0) }
                        .zIndex(if (dragged) 2f else if (lift > 0f) 1f else 0f)
                        .size(itemWidth, itemHeight)
                        .graphicsLayer {
                            val s = 1f + 0.08f * lift
                            scaleX = s; scaleY = s
                            rotationZ = if (wobble != null && !dragged) wobble.value * amp * side else 0f
                            shadowElevation = lift * 16.dp.toPx()
                            this.shape = shape
                        }
                        // Angehobene Taste als Glasplättchen, auch wenn sie sonst keinen Hintergrund hat
                        .then(if (lift > 0f) Modifier.background(Color.White.copy(alpha = 0.22f * lift), shape) else Modifier),
                ) { item(k) }
            }
        }
    }
}

private const val IDLE_MS = 6_000L
