package app.raum.grohe

import app.raum.diagnostics.EventLog
import app.raum.homeconnect.HcHttp
import app.raum.homeconnect.HcLineStream
import app.raum.homeconnect.HcResponse
import app.raum.i18n.XmlStrings
import app.raum.security.InMemorySecretStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import app.raum.platform.network.NetworkSignals
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class GroheTest {

    private val dashboard = """
        {"locations":[{"id":11,"rooms":[{"id":22,"appliances":[
          {"appliance_id":"sense-1","type":101,"name":"Sense"},
          {"appliance_id":"blue-1","type":104,"name":"Küche Blue",
           "status":[{"type":"connection","value":1}],
           "state":{"co2_empty":false,"filter_empty":false,"cleaning_needed":true},
           "data_latest":{"measurement":{"remaining_filter":75,"remaining_filter_liters":1500,"remaining_co2":8,"remaining_co2_liters":4.5,"timestamp":"2026-11-11T10:00:00Z"}}}
        ]}]}]}
    """.trimIndent()

    @Test
    fun `dashboard yields only Grohe Blue appliances with levels and warnings`() {
        val list = GroheJson.dashboard(dashboard)
        assertEquals(1, list.size)
        val d = list.single()
        assertEquals("grohe:blue-1", d.id)
        assertEquals("11", d.locationId); assertEquals("22", d.roomId)
        assertEquals(75.0, d.filterPercent!!, 0.0)
        assertEquals(4.5, d.co2Liters!!, 0.0)
        assertTrue(d.cleaningNeeded)
        assertTrue("CO₂ unter 10 % gilt als knapp", d.co2Low)
        assertFalse(d.filterLow)
    }

    @Test
    fun `tap command matches the Grohe app`() {
        val body = GroheJson.commandBody("blue-1", WaterType.SPARKLING.code, 250)
        assertTrue(body.contains("\"tap_type\":3"))
        assertTrue(body.contains("\"tap_amount\":250"))
        assertTrue(body.contains("\"appliance_id\":\"blue-1\""))
        assertTrue(body.contains("\"get_current_measurement\":false"))
        assertTrue(validAmount(50)); assertTrue(validAmount(2000))
        assertFalse(validAmount(0)); assertFalse(validAmount(275)); assertFalse(validAmount(2050))
    }

    private class FakeHttp : HcHttp {
        val replies = ArrayDeque<HcResponse>()
        val requests = mutableListOf<Triple<String, String, Map<String, String>>>()
        val bodies = mutableListOf<String?>()
        override fun request(method: String, url: String, headers: Map<String, String>, body: String?, contentType: String?): HcResponse {
            requests += Triple(method, url, headers); bodies += body
            return replies.removeFirst()
        }
        override fun openStream(url: String, headers: Map<String, String>, readTimeoutMs: Int): HcLineStream = error("unused")
    }

    @Test
    fun `login redirect is redeemed with session cookies and tokens refresh`() = runTest {
        val http = FakeHttp()
        var now = Instant.parse("2026-11-11T10:00:00Z")
        val clock = object : Clock() {
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId?) = this
            override fun instant() = now
        }
        val auth = GroheAuth(InMemorySecretStore(), http, clock)
        http.replies += HcResponse(200, """{"access_token":"a1","expires_in":3600,"refresh_token":"r1","refresh_expires_in":15552000}""", null)
        auth.completeLogin("ondus://idp2-apigw.cloud.grohe.com/v3/iot/oidc/token?code=x", "AUTH_SESSION=1")
        assertEquals("https://idp2-apigw.cloud.grohe.com/v3/iot/oidc/token?code=x", http.requests.last().second)
        assertEquals("AUTH_SESSION=1", http.requests.last().third["Cookie"])
        assertEquals("a1", auth.accessToken())

        now = now.plusSeconds(3600)
        http.replies += HcResponse(200, """{"access_token":"a2","expires_in":3600,"refresh_token":"r2"}""", null)
        assertEquals("a2", auth.accessToken())
        assertTrue(http.bodies.last()!!.contains("\"refresh_token\":\"r1\""))

        now = now.plusSeconds(3600)
        http.replies += HcResponse(401, "{}", null)
        assertEquals(GroheException.Kind.AUTH, (runCatching { auth.accessToken() }.exceptionOrNull() as GroheException).kind)
        assertTrue(auth.needsReauth)
    }

    private class MemSettings : GroheSettings {
        override val mode = MutableStateFlow(GroheMode.CLOUD)
        override fun setMode(mode: GroheMode) { this.mode.value = mode }
        override fun clearAll() {}
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `dispense validates the amount and sends the tap command`() = runTest {
        val demo = object : GroheBackend {
            val poured = mutableListOf<Pair<WaterType, Int>>()
            override suspend fun devices() = GroheJson.dashboard(dashboard)
            override suspend fun dispense(device: GroheDevice, type: WaterType, ml: Int) { poured += type to ml }
            override suspend fun requestMeasurement(device: GroheDevice) {}
        }
        // Angemeldet: gespeicherte Tokens, damit der Dienst das Backend benutzt
        val store = InMemorySecretStore().apply { put("grohe_tokens", """{"access":"a","refresh":"r","expiresAtMs":${Long.MAX_VALUE}}""".toByteArray()) }
        val s = GroheService(MemSettings(), GroheAuth(store, FakeHttp()), demo, EventLog(), XmlStrings("de"))
        s.start(backgroundScope)
        runCurrent()
        assertEquals(1, s.state.value.devices.size)
        assertTrue(s.dispense("grohe:blue-1", WaterType.STILL, 275).isFailure)
        assertTrue(s.dispense("grohe:blue-1", WaterType.SPARKLING, 250).isSuccess)
        assertEquals(listOf(WaterType.SPARKLING to 250), demo.poured)
        assertTrue("Füll-Animation läuft", "grohe:blue-1" in s.state.value.pouring)
    }

    private class FakeSignals : NetworkSignals {
        override val lan = MutableStateFlow(false)
        override val internet = MutableStateFlow(false)
        override val clockTrusted = MutableStateFlow(true)
        override val wake: StateFlow<Int> get() = wakeFlow
        val wakeFlow = MutableStateFlow(0)
        fun up() { lan.value = true; internet.value = true; wakeFlow.update { it + 1 } }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `after a reboot polling waits for the network and retries failures quickly`() = runTest {
        val backend = object : GroheBackend {
            var calls = 0
            var failing = true
            override suspend fun devices(): List<GroheDevice> {
                calls++
                if (failing) throw java.net.UnknownHostException("idp2-apigw.cloud.grohe.com")
                return GroheJson.dashboard(dashboard)
            }
            override suspend fun dispense(device: GroheDevice, type: WaterType, ml: Int) {}
            override suspend fun requestMeasurement(device: GroheDevice) {}
        }
        val store = InMemorySecretStore().apply { put("grohe_tokens", """{"access":"a","refresh":"r","expiresAtMs":${Long.MAX_VALUE}}""".toByteArray()) }
        val net = FakeSignals()
        val s = GroheService(MemSettings(), GroheAuth(store, FakeHttp()), backend, EventLog(), XmlStrings("de"), network = net)
        s.start(backgroundScope)
        runCurrent()
        assertEquals("ohne Netz keine Anfrage", 0, backend.calls)

        net.up(); runCurrent()
        assertEquals(1, backend.calls)
        assertTrue(s.state.value.error != null)

        // nicht erst nach 10 min, sondern nach 15 s erneut
        advanceTimeBy(15_001); runCurrent()
        assertEquals(2, backend.calls)

        // Netz kommt zurück → sofort, ohne die nächsten 30 s abzuwarten
        backend.failing = false
        net.wakeFlow.update { it + 1 }; runCurrent()
        assertEquals(3, backend.calls)
        assertEquals(1, s.state.value.devices.size)
        assertEquals(null, s.state.value.error)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `an expired sign-in keeps retrying rarely instead of giving up for good`() = runTest {
        val http = FakeHttp()
        // Token abgelaufen; Refresh scheitert erst (400), eine halbe Stunde später klappt er wieder
        val store = InMemorySecretStore().apply { put("grohe_tokens", """{"access":"old","refresh":"r","expiresAtMs":0}""".toByteArray()) }
        val auth = GroheAuth(store, http)
        http.replies += HcResponse(400, "{}", null)
        http.replies += HcResponse(200, """{"access_token":"new","refresh_token":"r2","expires_in":3600}""", null)
        http.replies += HcResponse(200, dashboard, null)
        val s = GroheService(MemSettings(), auth, GroheCloudBackend(auth, http), EventLog(), XmlStrings("de"))
        s.start(backgroundScope)
        // Anfragen laufen auf Dispatchers.IO – auf den Zustand warten; die Wartezeit dazwischen überspringt runTest
        s.state.first { it.needsReauth }
        val recovered = s.state.first { !it.needsReauth && it.devices.isNotEmpty() }
        assertEquals(1, recovered.devices.size)
        assertTrue("erst nach der halben Stunde erneut", currentTime >= 30 * 60_000L)
    }
}
