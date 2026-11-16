package app.raum.mova

import app.raum.diagnostics.EventLog
import app.raum.homeconnect.HcHttp
import app.raum.homeconnect.HcLineStream
import app.raum.homeconnect.HcResponse
import app.raum.i18n.XmlStrings
import app.raum.security.InMemorySecretStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class MovaTest {

    private val list = """
        {"code":0,"success":true,"data":{"page":{"records":[
          {"did":"-111","model":"mova.vacuum.r5979a","customName":"","deviceInfo":{"displayName":"MOVA V70 Ultra Complete"},
           "bindDomain":"10000.mt.eu.iot.mova-tech.com:19973","online":true,"battery":80},
          {"did":"222","model":"mova.mower.g2405a","customName":"Rasenmäher","bindDomain":"10000.mt.eu.iot.mova-tech.com:19973","online":false},
          {"did":"333","model":"mova.airpurifier.x1","customName":"Luft"}
        ]}}}
    """.trimIndent()

    @Test
    fun `device list keeps vacuums and mowers with names and host`() {
        val d = MovaJson.devices(list)
        assertEquals(listOf("mova:-111", "mova:222"), d.map { it.id })
        assertEquals("MOVA V70 Ultra Complete", d[0].name)
        assertEquals(MovaKind.VACUUM, d[0].kind)
        assertEquals("10000", d[0].hostPrefix)
        assertEquals(80, d[0].battery)
        assertEquals("Rasenmäher", d[1].name)
        assertEquals(MovaKind.MOWER, d[1].kind)
        assertFalse(d[1].online)
    }

    @Test
    fun `properties answer is applied, failed entries skipped`() {
        val body = """{"code":0,"data":{"result":[
            {"siid":2,"piid":1,"value":1,"code":0},{"siid":3,"piid":1,"value":71,"code":0},{"siid":3,"piid":2,"value":2,"code":0},
            {"siid":4,"piid":3,"value":12,"code":0},{"siid":4,"piid":2,"value":18,"code":0},{"siid":4,"piid":4,"value":2,"code":0},
            {"siid":4,"piid":23,"code":-4003}]}}"""
        val d = MovaJson.apply(MovaJson.devices(list)[0], MovaJson.properties(body))
        assertEquals(MovaActivity.WORKING, d.activity)
        assertEquals(71, d.battery)
        assertEquals(12, d.cleanedArea)
        assertEquals(SuctionLevel.STRONG, d.suctionLevel)
        assertNull(d.cleaningModeRaw)
        assertTrue(d.taskOpen)
    }

    @Test
    fun `activity follows state and charging codes of both kinds`() {
        assertEquals(MovaActivity.DOCKED, vacuumActivity(13, 3))
        assertEquals(MovaActivity.CHARGING, vacuumActivity(2, 1))
        assertEquals(MovaActivity.IDLE, vacuumActivity(2, 2))
        assertEquals(MovaActivity.STATION, vacuumActivity(8, 3))
        assertEquals(MovaActivity.RETURNING, vacuumActivity(10, 5))
        assertEquals(MovaActivity.PAUSED, vacuumActivity(3, 2))
        assertEquals(MovaActivity.WORKING, mowerActivity(1, 0))
        assertEquals(MovaActivity.PAUSED, mowerActivity(75, 0))
        assertEquals(MovaActivity.DOCKED, mowerActivity(2, 3))
        assertEquals(MovaActivity.DOCKED, mowerActivity(16, 1))
        assertEquals(MovaActivity.CHARGING, mowerActivity(6, 1))
        assertEquals(MovaActivity.ERROR, mowerActivity(4, 0))
    }

    @Test
    fun `cleaning mode keeps the station bytes and swaps for lifting mops`() {
        // Einfache Form älterer Geräte
        assertEquals(CleaningMode.MOP, decodeCleaningMode(1))
        assertEquals(2, encodeCleaningMode(1, CleaningMode.SWEEP_AND_MOP))
        // Waschstation: Zusatzbytes bleiben, 0 und 2 vertauscht
        val raw = 0x020200 or 2
        assertEquals(CleaningMode.SWEEP, decodeCleaningMode(raw))
        val both = encodeCleaningMode(raw, CleaningMode.SWEEP_AND_MOP)
        assertEquals(0x020200, both)
        assertEquals(CleaningMode.SWEEP_AND_MOP, decodeCleaningMode(both))
        assertEquals(0x020201, encodeCleaningMode(raw, CleaningMode.MOP))
    }

    @Test
    fun `commands match the cloud format`() {
        val d = MovaJson.devices(list)[0]
        val body = MovaJson.json.parseToJsonElement(MovaJson.commandBody(d.did, 7, "action", MovaJson.action(d.did, MovaAction.VACUUM_DOCK))).jsonObject
        assertEquals("-111", body["did"]!!.jsonPrimitive.content)
        val data = body["data"]!!.jsonObject
        assertEquals("action", data["method"]!!.jsonPrimitive.content)
        val p = data["params"] as JsonObject
        assertEquals("3", p["siid"]!!.jsonPrimitive.content)
        assertEquals("1", p["aiid"]!!.jsonPrimitive.content)
        assertEquals(0, p["in"]!!.jsonArray.size)
        assertEquals("dreame-iot-com-10000/device/sendCommand", MovaProtocol.commandPath(d.hostPrefix))
        val props = MovaJson.getProperties(d.did, MovaProps.forKind(MovaKind.MOWER))
        assertEquals(4, props.size)
    }

    private class FakeHttp : HcHttp {
        val replies = ArrayDeque<HcResponse>()
        val calls = mutableListOf<Triple<String, Map<String, String>, String?>>()
        override fun request(method: String, url: String, headers: Map<String, String>, body: String?, contentType: String?): HcResponse {
            calls += Triple(url, headers, body)
            return replies.removeFirst()
        }
        override fun openStream(url: String, headers: Map<String, String>, readTimeoutMs: Int): HcLineStream = error("unused")
    }

    @Test
    fun `sign in hashes the password, keeps only the refresh token and refreshes`() = runTest {
        val http = FakeHttp()
        var now = Instant.parse("2026-11-13T10:00:00Z")
        val clock = object : Clock() {
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId?) = this
            override fun instant() = now
        }
        val store = InMemorySecretStore()
        val auth = MovaAuth(store, http, clock)
        http.replies += HcResponse(200, """{"access_token":"a1","refresh_token":"r1","expires_in":7200,"uid":"u","region":"eu","tenant_id":"000002"}""", null)
        auth.signIn("ich@example.org", "geheim", MovaRegion.EU)
        val (url, headers, body) = http.calls.last()
        assertEquals("https://eu.iot.mova-tech.com:13267/dreame-auth/oauth/token", url)
        assertEquals("000002", headers["Tenant-Id"])
        assertTrue(body!!.contains("username=ich%40example.org"))
        assertTrue(body.contains("password=" + MovaProtocol.md5("geheim" + MovaProtocol.SALT)))
        assertFalse("Passwort nie im Klartext", body.contains("geheim"))
        assertFalse("Passwort nie gespeichert", String(store.get("mova_session")!!).contains("geheim"))
        assertEquals("a1", auth.accessToken())

        now = now.plusSeconds(7200)
        http.replies += HcResponse(200, """{"access_token":"a2","refresh_token":"r2","expires_in":7200}""", null)
        assertEquals("a2", auth.accessToken())
        assertTrue(http.calls.last().third!!.contains("refresh_token=r1"))

        now = now.plusSeconds(7200)
        http.replies += HcResponse(401, """{"error":"invalid_grant","error_description":"Invalid refresh token"}""", null)
        val e = runCatching { auth.accessToken() }.exceptionOrNull() as MovaException
        assertEquals(MovaException.Kind.AUTH, e.kind)
        assertTrue(auth.needsReauth)
    }

    private class MemSettings : MovaSettings {
        override val mode = MutableStateFlow(MovaMode.CLOUD)
        override fun setMode(mode: MovaMode) { this.mode.value = mode }
        override fun clearAll() {}
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `service lists, refreshes and sends commands to the right robot`() = runTest {
        val backend = object : MovaBackend {
            val sent = mutableListOf<String>()
            override suspend fun devices() = MovaJson.devices(list)
            override suspend fun refresh(device: MovaDevice) = device.copy(state = if (device.kind == MovaKind.VACUUM) 13 else 1, charging = 3, battery = 90)
            override suspend fun start(device: MovaDevice) { sent += "start ${device.did}" }
            override suspend fun pause(device: MovaDevice) { sent += "pause ${device.did}" }
            override suspend fun dock(device: MovaDevice) { sent += "dock ${device.did}" }
            override suspend fun stop(device: MovaDevice) { sent += "stop ${device.did}" }
            override suspend fun setSuction(device: MovaDevice, level: SuctionLevel) { sent += "suction ${level.code}" }
            override suspend fun setCleaningMode(device: MovaDevice, mode: CleaningMode) { sent += "mode ${mode.code}" }
        }
        val store = InMemorySecretStore().apply { put("mova_session", """{"refresh":"r","region":"eu"}""".toByteArray()) }
        val s = MovaService(MemSettings(), MovaAuth(store, FakeHttp()), backend, EventLog(), XmlStrings("de"))
        s.start(backgroundScope)
        runCurrent()
        val st = s.state.value
        assertTrue(st.active)
        assertEquals(2, st.devices.size)
        assertEquals(MovaActivity.DOCKED, st.device("mova:-111")!!.activity)
        assertTrue(s.start("mova:-111").isSuccess)
        assertTrue(s.setSuction("mova:-111", SuctionLevel.TURBO).isSuccess)
        assertEquals(3, s.state.value.device("mova:-111")!!.suction)
        // Offline-Mäher: Befehl gar nicht erst schicken
        assertEquals(MovaException.Kind.OFFLINE, (s.dock("mova:222").exceptionOrNull() as MovaException).kind)
        assertEquals(listOf("start -111", "suction 3"), backend.sent)
    }
}
