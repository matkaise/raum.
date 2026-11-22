package app.raum.mova

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Karte eines MOVA-Roboters. Koordinaten in Millimetern (Sauger) bzw. Zentimetern (Mäher) wie vom Gerät geliefert. */
sealed interface MovaMap

data class MovaPoint(val x: Int, val y: Int, val angle: Int = 0)

/**
 * Sauger: Rasterbild, je Zelle [ROOM_IDS] Raum-ID, [WALL], [FLOOR] (Boden ohne Raum) oder 0 (außen). Zelle (x, y) liegt
 * bei Welt-Koordinate (left + x·grid, top + y·grid); y wächst nach oben (das Bild wird beim Zeichnen gespiegelt).
 */
data class VacuumMap(
    val width: Int,
    val height: Int,
    val grid: Int,
    val left: Int,
    val top: Int,
    val cells: ByteArray,
    val rooms: List<MovaRoom>,
    val robot: MovaPoint?,
    val charger: MovaPoint?,
    /** Gefahrene Spur (Welt-Koordinaten); jede Teilliste ist ein zusammenhängender Strich */
    val trace: List<List<MovaPoint>> = emptyList(),
) : MovaMap {
    fun cell(x: Int, y: Int): Int = cells[y * width + x].toInt() and 0xFF

    companion object {
        const val WALL = 255
        const val FLOOR = 254
        val ROOM_IDS = 1..63
    }

    override fun equals(other: Any?) = other is VacuumMap && other.width == width && other.height == height &&
        other.rooms == rooms && other.robot == robot && other.charger == charger && other.cells.contentEquals(cells)
    override fun hashCode() = cells.contentHashCode() * 31 + rooms.hashCode()
}

/** Raum der Saugerkarte. [name] leer → Name aus [type] (Wohnzimmer, Küche …). Mitte in Zellen. */
data class MovaRoom(val id: Int, val name: String, val type: Int, val cx: Float, val cy: Float, val cellCount: Int)

/** Mäher: Mähzonen, Sperrflächen und Wege als Polygone (Zentimeter). */
data class MowerMap(
    /** Kartenplatz des Mähers (0, 1 …) – Ganzflächen-Start braucht ihn (+1) */
    val index: Int,
    val zones: List<MowerZone>,
    val forbidden: List<List<MovaPoint>>,
    val paths: List<List<MovaPoint>>,
    val totalArea: Double,
    val mower: MovaPoint? = null,
    val dock: MovaPoint? = null,
) : MovaMap

data class MowerZone(val id: Int, val name: String, val area: Double, val path: List<MovaPoint>)

object MovaMapDecoder {
    /** Map-IV je Modell (aus der Gerätetabelle von Tasshack/dreame-vacuum); V70 Ultra (r5978…, r5979…). */
    private val IV = mapOf("r5978" to "NRwnBj5FsNPgBNbT", "r5979" to "NRwnBj5FsNPgBNbT")
    fun ivFor(model: String): String? = model.substringAfterLast('.').let { m -> IV.entries.firstOrNull { m.startsWith(it.key) }?.value }

    private const val HEADER = 27

    /** Base64(url) → (AES-CBC mit SHA-256(Schlüssel)[0:32] und Modell-IV, falls Schlüssel) → zlib. */
    fun unpackVacuum(text: String, key: String?, iv: String?): ByteArray? {
        val b = runCatching { Base64.getMimeDecoder().decode(text.trim().replace('_', '/').replace('-', '+')) }.getOrNull() ?: return null
        val plain = if (key != null && iv != null) {
            runCatching {
                val k = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }.substring(0, 32).toByteArray()
                Cipher.getInstance("AES/CBC/PKCS5Padding").run {
                    init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), IvParameterSpec(iv.toByteArray()))
                    doFinal(b)
                }
            }.recoverCatching {
                // Ohne Polsterung verschlüsselt (Länge Vielfaches von 16) – dann bleibt zlib selbst die Prüfung
                val k = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }.substring(0, 32).toByteArray()
                Cipher.getInstance("AES/CBC/NoPadding").run { init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), IvParameterSpec(iv.toByteArray())); doFinal(b) }
            }.getOrNull() ?: return null
        } else b
        return inflate(plain)
    }

    private fun inflate(data: ByteArray): ByteArray? = runCatching {
        val inf = Inflater()
        inf.setInput(data)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (!inf.finished()) {
            val n = inf.inflate(buf)
            if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
            out.write(buf, 0, n)
        }
        inf.end()
        out.toByteArray().takeIf { it.size >= HEADER }
    }.getOrNull()

    private fun i16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) or (b[o + 1].toInt() shl 8)).toShort().toInt()

    /** Entpacktes „I“-Bild → Karte. */
    fun parseVacuum(b: ByteArray): VacuumMap? = parseVacuum(b, useSaved = true)

    /**
     * @param useSaved Nach einer abgeschlossenen Reinigung (Sauger in der Station) ist das Live-Bild leer – alle
     * Pixel 0, gemessen am V70 am 22.11.2026. Dann die im Live-Bild eingebettete gespeicherte Karte („rism“) zeigen,
     * mit Position und Spur aus dem Live-Bild, soweit vorhanden.
     */
    private fun parseVacuum(b: ByteArray, useSaved: Boolean): VacuumMap? {
        if (b.size < HEADER) return null
        val grid = i16(b, 17).coerceAtLeast(1)
        val w = i16(b, 19); val h = i16(b, 21)
        if (w <= 0 || h <= 0 || w * h > 4_000_000 || b.size < HEADER + w * h) return null
        var left = i16(b, 23); var top = i16(b, 25)
        val json = runCatching { MovaJson.json.parseToJsonElement(String(b, HEADER + w * h, b.size - HEADER - w * h)) as JsonObject }.getOrNull()
        (json?.get("origin") as? JsonArray)?.takeIf { it.size > 1 }?.let { o ->
            (o[0] as? JsonPrimitive)?.intOrNull?.let { left = it }; (o[1] as? JsonPrimitive)?.intOrNull?.let { top = it }
        }
        val version3 = json != null && listOf("saveMapId", "cover", "diff", "curtain").any { it in json }
        val frameMap = (json?.get("fsm") as? JsonPrimitive)?.intOrNull == 1
        val cells = ByteArray(w * h)
        for (i in 0 until w * h) {
            val p = b[HEADER + i].toInt() and 0xFF
            if (p == 0) continue
            val v = when {
                version3 -> {
                    val seg = p and 0x1F; val wall = (p shr 5) and 0x03
                    when {
                        seg == 0 -> 0
                        seg == 31 -> if (wall in 1..2) VacuumMap.WALL else VacuumMap.FLOOR
                        wall in 1..2 -> VacuumMap.WALL
                        else -> seg
                    }
                }
                frameMap -> when (val seg = p shr 2) {
                    63 -> VacuumMap.WALL
                    in 1..61 -> seg
                    0 -> if ((p and 0x3F) == 2) VacuumMap.WALL else VacuumMap.FLOOR
                    else -> VacuumMap.FLOOR
                }
                else -> {
                    val seg = p and 0x3F
                    when {
                        (p shr 7) != 0 && seg == 0 -> VacuumMap.WALL
                        (p shr 7) != 0 -> seg // Raumrand – gehört zum Raum
                        seg > 0 -> seg
                        else -> 0
                    }
                }
            }
            cells[i] = v.toByte()
        }
        // Räume: Mitte und Größe aus den Zellen, Name/Art aus seg_inf
        val sumX = IntArray(64); val sumY = IntArray(64); val count = IntArray(64)
        for (y in 0 until h) for (x in 0 until w) {
            val c = cells[y * w + x].toInt() and 0xFF
            if (c in VacuumMap.ROOM_IDS) { sumX[c] += x; sumY[c] += y; count[c]++ }
        }
        // Namen/Arten stehen im Live-Bild nicht immer – dann in der eingebetteten gespeicherten Karte („rism“)
        val saved = if (useSaved) (json?.get("rism") as? JsonPrimitive)?.contentOrNull?.let { unpackVacuum(it, null, null) } else null
        val robot = MovaPoint(i16(b, 5), i16(b, 7), i16(b, 9)).takeUnless { it.x == 0 && it.y == 0 }
        val tr = trace((json?.get("tr") as? JsonPrimitive)?.contentOrNull)
        if (saved != null && (1..63).none { count[it] > 0 }) {
            parseVacuum(saved, useSaved = false)?.let { s -> return s.copy(robot = robot ?: s.robot, trace = tr.ifEmpty { s.trace }) }
        }
        val info = (json?.get("seg_inf") as? JsonObject) ?: saved?.let { savedInfo(it) }
        val rooms = (1..63).filter { count[it] > 0 }.map { id ->
            val o = info?.get(id.toString()) as? JsonObject
            val name = (o?.get("name") as? JsonPrimitive)?.contentOrNull?.let { n ->
                runCatching { String(Base64.getDecoder().decode(n)) }.getOrDefault(n)
            }.orEmpty()
            MovaRoom(id, name, (o?.get("type") as? JsonPrimitive)?.intOrNull ?: 0, sumX[id].toFloat() / count[id], sumY[id].toFloat() / count[id], count[id])
        }
        val charger = MovaPoint(i16(b, 11), i16(b, 13), i16(b, 15))
        return VacuumMap(w, h, grid, left, top, cells, rooms,
            robot, charger.takeUnless { it.x == 0 && it.y == 0 }, tr)
    }

    /** „tr“: S/M/W = neuer Strich ab absoluter Position, L = relativer Schritt, l = Fortsetzung ab absoluter Position. */
    internal fun trace(tr: String?): List<List<MovaPoint>> {
        if (tr.isNullOrBlank()) return emptyList()
        val strokes = mutableListOf<MutableList<MovaPoint>>()
        var x = 0; var y = 0
        Regex("([MWSLl])(-?\\d+),(-?\\d+)").findAll(tr).forEach { m ->
            val op = m.groupValues[1]; val a = m.groupValues[2].toInt(); val b = m.groupValues[3].toInt()
            when (op) {
                "L" -> { x += a; y += b; (strokes.lastOrNull() ?: mutableListOf<MovaPoint>().also { strokes += it }).add(MovaPoint(x, y)) }
                "l" -> { x = a; y = b; (strokes.lastOrNull() ?: mutableListOf<MovaPoint>().also { strokes += it }).add(MovaPoint(x, y)) }
                else -> { x = a; y = b; strokes += mutableListOf(MovaPoint(x, y)) }
            }
        }
        return strokes.filter { it.size > 1 }
    }

    /** seg_inf der gespeicherten Karte (gleiches Format, ohne Pixelauswertung). */
    private fun savedInfo(b: ByteArray): JsonObject? {
        if (b.size < HEADER) return null
        val w = i16(b, 19); val h = i16(b, 21)
        if (w <= 0 || h <= 0 || b.size < HEADER + w * h) return null
        val json = runCatching { MovaJson.json.parseToJsonElement(String(b, HEADER + w * h, b.size - HEADER - w * h)) as JsonObject }.getOrNull()
        return json?.get("seg_inf") as? JsonObject
    }

    // --- Mäher --------------------------------------------------------------------------------

    private fun points(path: JsonElement?): List<MovaPoint> = (path as? JsonArray).orEmpty().mapNotNull { p ->
        val o = p as? JsonObject ?: return@mapNotNull null
        val x = (o["x"] as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
        val y = (o["y"] as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
        MovaPoint(x.toInt(), y.toInt())
    }

    /** {dataType: "Map", value: [[id, {path, name, area}], …]} → (id, Objekt). */
    private fun entries(e: JsonElement?): List<Pair<Int, JsonObject>> {
        val o = e as? JsonObject ?: return emptyList()
        return (o["value"] as? JsonArray).orEmpty().mapNotNull { row ->
            val a = row as? JsonArray ?: return@mapNotNull null
            val id = (a.getOrNull(0) as? JsonPrimitive)?.intOrNull ?: 0
            (a.getOrNull(1) as? JsonObject)?.let { id to it }
        }
    }

    /** MAP.0 … MAP.n zusammensetzen (bis zur Länge in MAP.info); alle Karten mit Zonen, nach Platz sortiert. */
    fun parseMowerBatch(data: Map<String, String>): List<MowerMap> {
        val chunks = data.mapNotNull { (k, v) -> Regex("^MAP\\.(\\d+)$").find(k)?.let { it.groupValues[1].toInt() to v } }.sortedBy { it.first }
        if (chunks.isEmpty()) return emptyList()
        var raw = chunks.joinToString("") { it.second }
        data["MAP.info"]?.toIntOrNull()?.takeIf { it in 1 until raw.length }?.let { raw = raw.substring(0, it) }
        val arr = runCatching { MovaJson.json.parseToJsonElement(raw.trim()) as JsonArray }.getOrNull() ?: return emptyList()
        val maps = arr.mapNotNull { e ->
            val s = (e as? JsonPrimitive)?.contentOrNull
            (if (s != null) runCatching { MovaJson.json.parseToJsonElement(s) }.getOrNull() else e) as? JsonObject
        }
        return maps.filter { entries(it["mowingAreas"]).isNotEmpty() }.sortedBy { (it["mapIndex"] as? JsonPrimitive)?.intOrNull ?: 0 }.map { m -> MowerMap(
            index = (m["mapIndex"] as? JsonPrimitive)?.intOrNull ?: 0,
            zones = entries(m["mowingAreas"]).map { (id, o) ->
                MowerZone(id, (o["name"] as? JsonPrimitive)?.contentOrNull.orEmpty(), (o["area"] as? JsonPrimitive)?.doubleOrNull ?: 0.0, points(o["path"]))
            },
            forbidden = entries(m["forbiddenAreas"]).map { points(it.second["path"]) }.filter { it.size >= 2 },
            paths = entries(m["paths"]).map { points(it.second["path"]) }.filter { it.size >= 2 },
            totalArea = (m["totalArea"] as? JsonPrimitive)?.doubleOrNull ?: 0.0,
        ) }
    }

    /** MAPL-Antwort: Zeilen [Platz, aktuell, belegt, …] → Platz der aktuellen Karte. */
    fun currentMowerMap(rows: JsonElement?): Int? = (rows as? JsonArray)?.firstNotNullOfOrNull { r ->
        val a = r as? JsonArray ?: return@firstNotNullOfOrNull null
        fun n(i: Int) = (a.getOrNull(i) as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.let { s -> if (s == "true") 1 else s.toIntOrNull() } }
        if ((n(1) ?: 0) != 0) n(0) else null
    }

    /** Position (MPOS: x, y, yaw 0–255) und Station (DOCK: {dock:{x,y,yaw}}) dazunehmen – Maßstab wird an der Karte geprüft. */
    fun withMowerPose(map: MowerMap, pos: JsonElement?, dock: JsonElement?): MowerMap {
        fun pt(o: JsonObject?): MovaPoint? {
            val x = (o?.get("x") as? JsonPrimitive)?.doubleOrNull ?: return null
            val y = (o["y"] as? JsonPrimitive)?.doubleOrNull ?: return null
            if (x == 0.0 && y == 0.0) return null
            return MovaPoint(x.toInt(), y.toInt(), ((o["yaw"] as? JsonPrimitive)?.doubleOrNull ?: 0.0).toInt())
        }
        val d = dock as? JsonObject
        return map.copy(mower = pt(pos as? JsonObject), dock = pt((d?.get("dock") as? JsonObject) ?: d))
    }
}
