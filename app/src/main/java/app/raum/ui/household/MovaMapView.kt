package app.raum.ui.household

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.raum.R
import app.raum.mova.MovaPoint
import app.raum.mova.MovaRoom
import app.raum.mova.MowerMap
import app.raum.mova.VacuumMap
import app.raum.ui.theme.LocalGlass
import kotlin.math.min

/** Raumname: eigener Name aus der App, sonst nach Raumart; gleiche Arten werden durchnummeriert („Badezimmer 2“). */
@Composable
fun roomNames(rooms: List<MovaRoom>): Map<Int, String> {
    val types = listOf(
        R.string.mova_room_0, R.string.mova_room_1, R.string.mova_room_2, R.string.mova_room_3, R.string.mova_room_4,
        R.string.mova_room_5, R.string.mova_room_6, R.string.mova_room_7, R.string.mova_room_8, R.string.mova_room_9,
        R.string.mova_room_10, R.string.mova_room_11, R.string.mova_room_12, R.string.mova_room_13, R.string.mova_room_14,
        R.string.mova_room_15,
    ).map { stringResource(it) }
    val seen = mutableMapOf<String, Int>()
    return rooms.sortedBy { it.id }.associate { r ->
        val base = r.name.ifBlank { types.getOrElse(r.type) { types[0] } }
        val n = (seen[base] ?: 0) + 1
        seen[base] = n
        r.id to if (r.name.isBlank() && n > 1) "$base $n" else base
    }
}

/** „Zone1“ → „Zone 1“ */
fun zoneName(name: String, id: Int): String = name.ifBlank { "Zone $id" }.replace(Regex("^(\\D+)(\\d+)$"), "$1 $2")

/** Pastelltöne wie in der MOVA-App: Nachbarräume unterscheiden sich, gewählte Räume werden türkis. */
private val RoomTints = listOf(
    Color(0xFFA9CBEF), Color(0xFFF3DE9C), Color(0xFFA8DEC4), Color(0xFFF5C4A5), Color(0xFFEFB8C8),
    Color(0xFFC9DDA6), Color(0xFFE3D3B8), Color(0xFFB9D4F5), Color(0xFFF7D9B0),
)
private val Picked = Color(0xFF3EC6C0)
private val RobotInk = Color(0xFF1F7F7A)

/**
 * Saugerkarte wie im Entwurf: Räume getönt (gewählte kräftig), Wände dunkel, Namen in der Mitte, Roboter und Station.
 * Tippen auf einen Raum wählt ihn ab/an.
 */
@Composable
fun VacuumMapView(map: VacuumMap, names: Map<Int, String>, selected: Set<Int>, modifier: Modifier, onToggle: ((Int) -> Unit)?) {
    val g = LocalGlass.current
    val wall = if (g.dark) Color(0xFFE8E6F5) else Color(0xFF3B3552)
    val floor = if (g.dark) Color(0x33FFFFFF) else Color(0x99FFFFFF)
    // Ausschnitt: nur der belegte Teil des Rasters
    val crop = remember(map) {
        var x0 = map.width; var y0 = map.height; var x1 = -1; var y1 = -1
        for (y in 0 until map.height) for (x in 0 until map.width) if (map.cell(x, y) != 0) {
            if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
        }
        if (x1 < 0) IntRect(0, 0, map.width - 1, map.height - 1) else IntRect(x0, y0, x1, y1)
    }
    val bitmap = remember(map, selected, g.dark) {
        val w = crop.w; val h = crop.h
        val px = IntArray(w * h)
        val anySel = selected.isNotEmpty()
        val tints = map.rooms.associate { r ->
            val base = RoomTints[(r.id - 1).mod(RoomTints.size)]
            r.id to when {
                r.id in selected -> Picked
                anySel -> base.copy(alpha = 0.4f)
                else -> base
            }.toArgb()
        }
        for (y in 0 until h) for (x in 0 until w) {
            // y wächst in der Karte nach oben – im Bild nach unten, also spiegeln
            val c = cleanCell(map, crop.x0 + x, crop.y1 - y)
            px[y * w + x] = when (c) {
                0 -> 0
                VacuumMap.WALL -> wall.toArgb()
                VacuumMap.FLOOR -> floor.toArgb()
                else -> tints[c] ?: floor.toArgb()
            }
        }
        Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    val measurer = rememberTextMeasurer()
    val toggle by rememberUpdatedState(onToggle)
    val ink = g.ink

    Canvas(
        modifier.pointerInput(map) {
            detectTapGestures { p ->
                val f = fit(crop.w.toFloat(), crop.h.toFloat(), size.width.toFloat(), size.height.toFloat())
                val cx = crop.x0 + ((p.x - f.left) / f.scale).toInt()
                val cy = crop.y1 - ((p.y - f.top) / f.scale).toInt()
                if (cx in 0 until map.width && cy in 0 until map.height) {
                    val c = map.cell(cx, cy)
                    if (c in VacuumMap.ROOM_IDS) toggle?.invoke(c)
                }
            }
        },
    ) {
        val f = fit(crop.w.toFloat(), crop.h.toFloat(), size.width, size.height)
        drawImage(
            bitmap, IntOffset.Zero, IntSize(crop.w, crop.h),
            dstOffset = IntOffset(f.left.toInt(), f.top.toInt()),
            dstSize = IntSize((crop.w * f.scale).toInt(), (crop.h * f.scale).toInt()),
            filterQuality = FilterQuality.None,
        )
        fun toCanvas(cellX: Float, cellY: Float) = Offset(f.left + (cellX - crop.x0 + 0.5f) * f.scale, f.top + (crop.y1 - cellY + 0.5f) * f.scale)
        fun world(p: MovaPoint) = toCanvas((p.x - map.left).toFloat() / map.grid, (p.y - map.top).toFloat() / map.grid)
        // Gefahrene Spur
        map.trace.forEach { stroke ->
            val path = Path()
            stroke.forEachIndexed { i, p -> val o = world(p); if (i == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y) }
            drawPath(path, Color.White.copy(alpha = 0.7f), style = Stroke(1.4.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
        }
        val markers = listOfNotNull(map.robot?.let(::world), map.charger?.let(::world))
        // Namen (nur wenn der Raum groß genug ist); weichen Roboter, Station und einander aus – große Räume zuerst
        val placed = mutableListOf<Rect>()
        map.rooms.sortedByDescending { it.cellCount }.forEach { r ->
            if (r.cellCount * f.scale * f.scale < 1200f) return@forEach
            val label = names[r.id] ?: return@forEach
            val t = measurer.measure(label, TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = ink))
            var c = toCanvas(r.cx, r.cy)
            val clear = 20.dp.toPx() + t.size.height
            markers.firstOrNull { m -> kotlin.math.abs(m.x - c.x) < t.size.width / 2f + 16.dp.toPx() && kotlin.math.abs(m.y - c.y) < clear }?.let { m ->
                c = Offset(c.x, if (c.y >= m.y) m.y + clear else m.y - clear)
            }
            val pad = 6.dp.toPx()
            fun box(at: Offset) = Rect(at.x - t.size.width / 2f - pad, at.y - t.size.height / 2f - pad / 2, at.x + t.size.width / 2f + pad, at.y + t.size.height / 2f + pad / 2)
            val step = t.size.height + pad + 2.dp.toPx()
            // erst an der Mitte, dann abwechselnd darunter/darüber; passt nichts, entfällt der Name (der Chip unten bleibt)
            c = listOf(0f, step, -step, 2 * step, -2 * step).map { Offset(c.x, c.y + it) }
                .firstOrNull { at -> placed.none { it.overlaps(box(at)) } } ?: return@forEach
            placed += box(c)
            drawRoundRect(
                Color.White.copy(alpha = 0.8f), Offset(c.x - t.size.width / 2f - pad, c.y - t.size.height / 2f - pad / 2),
                Size(t.size.width + 2 * pad, t.size.height + pad), CornerRadius(10.dp.toPx()),
            )
            drawText(t, color = Color(0xFF10131F), topLeft = Offset(c.x - t.size.width / 2f, c.y - t.size.height / 2f))
        }
        map.charger?.let { drawDock(world(it)) }
        map.robot?.let { drawRobot(world(it), RobotInk) }
    }
}

/** Gartenkarte: Mähzonen als Flächen mit Namen, Sperrflächen, Station und Mäher. Tippen wählt Zonen. */
@Composable
fun MowerMapView(map: MowerMap, selected: Set<Int>, modifier: Modifier, onToggle: ((Int) -> Unit)?) {
    val g = LocalGlass.current
    val measurer = rememberTextMeasurer()
    val toggle by rememberUpdatedState(onToggle)
    val ink = g.ink
    // Station/Position meldet der Mäher in Zentimetern, die Karte in Millimetern
    val dock = map.dock?.let { MovaPoint(it.x * 10, it.y * 10) }
    val mower = map.mower?.let { MovaPoint(it.x * 10, it.y * 10, it.angle) }
    val bounds = remember(map) {
        val pts = map.zones.flatMap { it.path } + map.forbidden.flatten()
        val minX = pts.minOf { it.x }; val maxX = pts.maxOf { it.x }; val minY = pts.minOf { it.y }; val maxY = pts.maxOf { it.y }
        // Station darf knapp außerhalb liegen; weit weg (falscher Maßstab) wird sie weggelassen
        val near = dock?.takeIf { d -> d.x in (minX - 3000)..(maxX + 3000) && d.y in (minY - 3000)..(maxY + 3000) }
        Rect(
            min(minX, near?.x ?: minX).toFloat() - 600, min(minY, near?.y ?: minY).toFloat() - 600,
            maxOf(maxX, near?.x ?: maxX).toFloat() + 600, maxOf(maxY, near?.y ?: maxY).toFloat() + 600,
        )
    }
    fun fitOf(w: Float, h: Float) = fit(bounds.width, bounds.height, w, h)
    Canvas(
        modifier.pointerInput(map) {
            detectTapGestures { p ->
                val f = fitOf(size.width.toFloat(), size.height.toFloat())
                val wx = bounds.left + (p.x - f.left) / f.scale
                val wy = bounds.bottom - (p.y - f.top) / f.scale
                map.zones.firstOrNull { inside(it.path, wx, wy) }?.let { toggle?.invoke(it.id) }
            }
        },
    ) {
        val f = fitOf(size.width, size.height)
        fun pt(x: Int, y: Int) = Offset(f.left + (x - bounds.left) * f.scale, f.top + (bounds.bottom - y) * f.scale)
        fun path(points: List<MovaPoint>) = Path().apply {
            points.forEachIndexed { i, p -> val o = pt(p.x, p.y); if (i == 0) moveTo(o.x, o.y) else lineTo(o.x, o.y) }
            close()
        }
        val anySel = selected.isNotEmpty()
        map.zones.forEach { z ->
            val p = path(z.path)
            val on = z.id in selected
            drawPath(p, when { on -> Color(0xFF9CCB55); anySel -> Color(0xFFC9E39B).copy(alpha = 0.6f); else -> Color(0xFFB1D873) })
            drawPath(p, Color(0xFF6E9A2A), style = Stroke(2.dp.toPx()))
        }
        map.forbidden.forEach { drawPath(path(it), Color(0x55D9534F)); drawPath(path(it), Color(0xAAD9534F), style = Stroke(1.5.dp.toPx())) }
        map.zones.forEach { z ->
            if (z.path.isEmpty()) return@forEach
            val cx = z.path.sumOf { it.x } / z.path.size; val cy = z.path.sumOf { it.y } / z.path.size
            val t = measurer.measure(zoneName(z.name, z.id), TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = ink))
            val c = pt(cx, cy)
            val pad = 6.dp.toPx()
            drawRoundRect(Color.White.copy(alpha = 0.85f), Offset(c.x - t.size.width / 2f - pad, c.y - t.size.height / 2f - pad / 2),
                Size(t.size.width + 2 * pad, t.size.height + pad), CornerRadius(10.dp.toPx()))
            drawText(t, color = Color(0xFF10131F), topLeft = Offset(c.x - t.size.width / 2f, c.y - t.size.height / 2f))
        }
        dock?.let { d -> if (bounds.contains(Offset(d.x.toFloat(), d.y.toFloat()))) drawDock(pt(d.x, d.y)) }
        mower?.let { m -> if (bounds.contains(Offset(m.x.toFloat(), m.y.toFloat()))) drawRobot(pt(m.x, m.y), Color(0xFF4E6B1C)) }
    }
}

/**
 * Zelle ohne Störpunkte: einzelne „Wand“-Pixel mitten im Raum (Möbelbeine, Messfehler) bekommen die Farbe des Raums.
 */
private fun cleanCell(map: VacuumMap, x: Int, y: Int): Int {
    val c = map.cell(x, y)
    if (c != VacuumMap.WALL) return c
    var walls = 0
    var room = 0
    for (dy in -1..1) for (dx in -1..1) {
        if (dx == 0 && dy == 0) continue
        val nx = x + dx; val ny = y + dy
        if (nx !in 0 until map.width || ny !in 0 until map.height) continue
        val n = map.cell(nx, ny)
        if (n == VacuumMap.WALL) walls++ else if (n in VacuumMap.ROOM_IDS) room = n
    }
    return if (walls <= 1 && room != 0) room else c
}

private data class IntRect(val x0: Int, val y0: Int, val x1: Int, val y1: Int) {
    val w get() = x1 - x0 + 1
    val h get() = y1 - y0 + 1
}

private data class Fit(val scale: Float, val left: Float, val top: Float)

/** Inhalt w×h zentriert und seitengerecht in W×H einpassen. */
private fun fit(w: Float, h: Float, cw: Float, ch: Float): Fit {
    val s = min(cw / w.coerceAtLeast(1f), ch / h.coerceAtLeast(1f))
    return Fit(s, (cw - w * s) / 2, (ch - h * s) / 2)
}

private fun inside(poly: List<MovaPoint>, x: Float, y: Float): Boolean {
    var c = false
    var j = poly.lastIndex
    for (i in poly.indices) {
        val a = poly[i]; val b = poly[j]
        if ((a.y > y) != (b.y > y) && x < (b.x - a.x) * (y - a.y) / (b.y - a.y).toFloat() + a.x) c = !c
        j = i
    }
    return c
}

private fun DrawScope.drawRobot(c: Offset, ink: Color) {
    drawCircle(ink.copy(alpha = 0.25f), 16.dp.toPx(), c)
    drawCircle(Color.White, 10.dp.toPx(), c)
    drawCircle(ink, 10.dp.toPx(), c, style = Stroke(2.5.dp.toPx()))
    drawCircle(ink, 3.dp.toPx(), c.copy(y = c.y - 3.5.dp.toPx()))
}

private fun DrawScope.drawDock(c: Offset) {
    val s = 18.dp.toPx()
    drawRoundRect(Color(0xFF10131F), Offset(c.x - s / 2, c.y - s / 2), Size(s, s), CornerRadius(5.dp.toPx()))
    val bolt = Path().apply {
        val u = s / 18f
        moveTo(c.x + 1 * u, c.y - 6 * u); lineTo(c.x - 4 * u, c.y + 1 * u); lineTo(c.x, c.y + 1 * u)
        lineTo(c.x - 1 * u, c.y + 6 * u); lineTo(c.x + 4 * u, c.y - 1 * u); lineTo(c.x, c.y - 1 * u); close()
    }
    drawPath(bolt, Color(0xFFFFC870))
}
