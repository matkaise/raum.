package app.raum.mova

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.Deflater
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Erfundene Karten im Format der Geräte (keine echten Wohnungen im Repo). */
class MovaMapTest {

    private fun frame(w: Int, h: Int, pixels: ByteArray, json: String, robot: Pair<Int, Int> = 0 to 0, charger: Pair<Int, Int> = 0 to 0): ByteArray {
        val head = ByteBuffer.allocate(27).order(ByteOrder.LITTLE_ENDIAN)
        head.putShort(1).putShort(7).put(73)
            .putShort(robot.first.toShort()).putShort(robot.second.toShort()).putShort(0)
            .putShort(charger.first.toShort()).putShort(charger.second.toShort()).putShort(0)
            .putShort(50).putShort(w.toShort()).putShort(h.toShort()).putShort((-100).toShort()).putShort((-200).toShort())
        return head.array() + pixels + json.toByteArray()
    }

    private fun deflate(b: ByteArray): ByteArray {
        val d = Deflater(); d.setInput(b); d.finish()
        val out = ByteArrayOutputStream(); val buf = ByteArray(4096)
        while (!d.finished()) out.write(buf, 0, d.deflate(buf))
        return out.toByteArray()
    }

    private fun b64url(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)

    @Test
    fun `vacuum frame with segment pixels, walls and room names from the saved map`() {
        // fsm=1: Raum = Pixel >> 2, 63 = Wand; Raum 1 links, Raum 2 rechts, Wand oben
        val w = 4; val h = 3
        val px = byteArrayOf(
            (63 shl 2).toByte(), (63 shl 2).toByte(), (63 shl 2).toByte(), (63 shl 2).toByte(),
            (1 shl 2).toByte(), (1 shl 2).toByte(), (2 shl 2).toByte(), ((2 shl 2) or 3).toByte(),
            (1 shl 2).toByte(), 0, (2 shl 2).toByte(), (2 shl 2).toByte(),
        )
        val saved = frame(1, 1, byteArrayOf(0), """{"seg_inf":{"1":{"type":4},"2":{"type":1,"name":"${Base64.getEncoder().encodeToString("Stube".toByteArray())}"}}}""")
        val live = frame(w, h, px, """{"fsm":1,"rism":"${b64url(deflate(saved))}"}""", robot = 0 to 0, charger = 10 to -150)
        val m = MovaMapDecoder.parseVacuum(MovaMapDecoder.unpackVacuum(b64url(deflate(live)), null, null)!!)!!
        assertEquals(VacuumMap.WALL, m.cell(0, 0))
        assertEquals(1, m.cell(0, 1)); assertEquals(2, m.cell(3, 1)); assertEquals(0, m.cell(1, 2))
        assertEquals(listOf(1, 2), m.rooms.map { it.id })
        assertEquals(4, m.rooms[0].type)
        assertEquals("Stube", m.rooms[1].name)
        assertNull("Roboter auf 0/0 gilt als unbekannt", m.robot)
        assertEquals(MovaPoint(10, -150), m.charger)
        assertEquals(-100, m.left); assertEquals(50, m.grid)
    }

    @Test
    fun `empty live frame after cleaning shows the saved map with the live robot position`() {
        // Gespeicherte Karte (saveMapId → Pixel = Raum | Wandbits << 5): Wand an Raum 3, Raum 3, Raum 4, Rand von Raum 4
        val savedPx = byteArrayOf(((2 shl 5) or 3).toByte(), 3, 4, ((1 shl 7) or 4).toByte())
        val saved = frame(2, 2, savedPx, """{"saveMapId":5,"seg_inf":{"3":{"type":6},"4":{"type":9}}}""", charger = 27 to 382)
        // Live-Bild nach der Reinigung: alle Pixel 0, Roboter in der Station
        val live = frame(3, 3, ByteArray(9), """{"fsm":0,"completeFlag":1,"rism":"${b64url(deflate(saved))}"}""", robot = 27 to 382, charger = 27 to 382)
        val m = MovaMapDecoder.parseVacuum(MovaMapDecoder.unpackVacuum(b64url(deflate(live)), null, null)!!)!!
        assertEquals(2, m.width)
        assertEquals(VacuumMap.WALL, m.cell(0, 0))
        assertEquals(listOf(3, 4), m.rooms.map { it.id })
        assertEquals(listOf(6, 9), m.rooms.map { it.type })
        assertEquals(MovaPoint(27, 382), m.robot)
        assertEquals(MovaPoint(27, 382), m.charger)
    }

    @Test
    fun `encrypted vacuum map is opened with the key from the object name and the model iv`() {
        val plain = deflate(frame(1, 1, byteArrayOf(4), "{}"))
        val key = "abc123"; val iv = MovaMapDecoder.ivFor("mova.vacuum.r5979a")!!
        val k = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }.substring(0, 32).toByteArray()
        val enc = Cipher.getInstance("AES/CBC/PKCS5Padding").run { init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), IvParameterSpec(iv.toByteArray())); doFinal(plain) }
        val m = MovaMapDecoder.parseVacuum(MovaMapDecoder.unpackVacuum(b64url(enc), key, iv)!!)!!
        // ohne „fsm“: altes Format, Raum = Pixel & 0x3F
        assertEquals(4, m.cell(0, 0))
        assertNull(MovaMapDecoder.unpackVacuum(b64url(enc), "falsch", iv))
        assertNull(MovaMapDecoder.ivFor("mova.vacuum.r2525a"))
    }

    @Test
    fun `mower maps come from the chunked MAP keys, cut at MAP info`() {
        fun map(idx: Int, zones: String) = JsonPrimitive(
            """{"mapIndex":$idx,"totalArea":42,"mowingAreas":{"dataType":"Map","value":[$zones]},"forbiddenAreas":{"dataType":"Map","value":[[1,{"path":[{"x":0,"y":0},{"x":10,"y":0},{"x":10,"y":10}]}]]}}""",
        )
        val zoneA = """[1,{"name":"Zone1","area":20.5,"path":[{"x":0,"y":0},{"x":1000,"y":0},{"x":1000,"y":1000}]}]"""
        val zoneB = """[2,{"name":"Zone2","area":8,"path":[{"x":0,"y":0},{"x":-500,"y":0},{"x":0,"y":-500}]}]"""
        val all = JsonArray(listOf(map(0, ""), map(1, "$zoneA,$zoneB"))).toString()
        val stale = "x".repeat(30)
        val data = mapOf("MAP.0" to all.substring(0, 50), "MAP.1" to all.substring(50) + stale, "MAP.info" to all.length.toString(), "M_PATH.0" to "[]")
        val maps = MovaMapDecoder.parseMowerBatch(data)
        assertEquals("Karte ohne Zonen fällt weg", listOf(1), maps.map { it.index })
        val m = maps.single()
        assertEquals(listOf("Zone1", "Zone2"), m.zones.map { it.name })
        assertEquals(20.5, m.zones[0].area, 0.0)
        assertEquals(1, m.forbidden.size)
        assertEquals(1, MovaMapDecoder.currentMowerMap(MovaJson.json.parseToJsonElement("[[0,0,1,0],[1,1,1,0]]")))
        val posed = MovaMapDecoder.withMowerPose(m, MovaJson.json.parseToJsonElement("""{"x":0,"y":0,"yaw":0}"""), MovaJson.json.parseToJsonElement("""{"dock":{"x":149,"y":-2,"yaw":18}}"""))
        assertNull("0/0 heißt: Position unbekannt", posed.mower)
        assertNotNull(posed.dock)
    }

    @Test
    fun `trace starts new strokes on S and adds relative steps on L`() {
        val t = MovaMapDecoder.trace("S100,200L10,0L0,-5M500,500L1,1l600,600L2,2")
        assertEquals(2, t.size)
        assertEquals(listOf(MovaPoint(100, 200), MovaPoint(110, 200), MovaPoint(110, 195)), t[0])
        assertEquals(listOf(MovaPoint(500, 500), MovaPoint(501, 501), MovaPoint(600, 600), MovaPoint(602, 602)), t[1])
        assertEquals(emptyList<List<MovaPoint>>(), MovaMapDecoder.trace(null))
    }

    @Test
    fun `station problems and worn parts come from the extra properties`() {
        val d = MovaDevice("1", "mova.vacuum.r5979a", "V70", MovaKind.VACUUM, state = 13, charging = 3, extra = mapOf(
            (27 to 1) to 2, (27 to 2) to 0, (27 to 3) to 2, (27 to 4) to 2, (4 to 25) to 2, (4 to 64) to 40,
            (9 to 2) to 34, (10 to 2) to 2, (11 to 1) to 0, (16 to 1) to 10,
        ))
        assertEquals(listOf(StationProblem.CLEAN_WATER_EMPTY, StationProblem.DUST_BAG_CHECK, StationProblem.DETERGENT_LOW), d.stationProblems)
        assertEquals(listOf(WearPart.SIDE_BRUSH to 2, WearPart.FILTER to 0, WearPart.SENSOR to 10), d.partsDue)
        assertEquals(2, d.station)
        assertEquals(40, d.dryingPercent)
        assertEquals(0, d.copy(extra = emptyMap()).station)
    }
}
