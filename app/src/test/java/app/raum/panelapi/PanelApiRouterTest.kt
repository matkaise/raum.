package app.raum.panelapi

import app.raum.agent.AgentClient
import app.raum.agent.AgentClientStore
import app.raum.agent.AgentPairing
import app.raum.agent.HttpRequest
import app.raum.agent.RequestLimiter
import app.raum.platform.display.DisplayMode
import app.raum.security.InMemoryKeyValueStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class PanelApiRouterTest {
    private val clients = AgentClientStore(InMemoryKeyValueStore())
    private val pairing = AgentPairing(clients)

    private class FakePanel : PanelControl {
        var snapshot = PanelSnapshot(DisplayMode.ACTIVE, 0.62f, 12345.67f, null)
        val commands = mutableListOf<Pair<DisplayCommand, String>>()
        override fun snapshot() = snapshot
        override fun display(command: DisplayCommand, client: AgentClient) {
            commands += command to client.name
            snapshot = snapshot.copy(mode = if (command == DisplayCommand.ON) DisplayMode.ACTIVE else DisplayMode.OFF)
        }
    }

    private val panel = FakePanel()
    private val router = PanelApiRouter(clients, pairing, page = { "<html>" }, limiter = RequestLimiter(), panel = panel)
    private val lan = InetAddress.getByName("192.168.1.50")

    private fun req(method: String, path: String, token: String? = null, body: String = "", host: String = "192.168.1.224:8791") =
        HttpRequest(method, path, buildMap {
            put("host", host)
            token?.let { put("authorization", "Bearer $it") }
        }, body, lan)

    private fun json(body: String) = Json.parseToJsonElement(body).jsonObject

    @Test
    fun stateNeedsKey() = runBlocking {
        assertEquals(401, router.handle(req("GET", "/api/state")).status)
        assertEquals(401, router.handle(req("GET", "/api/state", token = "raum_wrong")).status)
    }

    @Test
    fun stateReportsDisplayAndSensors() = runBlocking {
        val (_, token) = clients.add("Home Assistant")
        val r = router.handle(req("GET", "/api/state", token))
        assertEquals(200, r.status)
        val j = json(r.body)
        assertTrue(j["display_on"]!!.jsonPrimitive.boolean)
        assertEquals("on", j["display"]!!.jsonPrimitive.content)
        assertEquals(62, j["brightness"]!!.jsonPrimitive.int)
        assertEquals("12345.7", j["illuminance"]!!.jsonPrimitive.content)
        assertEquals("null", j["presence"].toString())
        // „zuletzt aktiv“ wird gemerkt
        assertTrue(clients.clients.value.single().lastSeenAtMs != null)
    }

    @Test
    fun switchDisplay() = runBlocking {
        val (_, token) = clients.add("Home Assistant")
        val off = router.handle(req("POST", "/api/display", token, """{"on": false}"""))
        assertEquals(200, off.status)
        assertEquals("off", json(off.body)["display"]!!.jsonPrimitive.content)
        router.handle(req("POST", "/api/display", token, """{"mode":"on"}"""))
        assertEquals(listOf(DisplayCommand.OFF to "Home Assistant", DisplayCommand.ON to "Home Assistant"), panel.commands)
    }

    @Test
    fun rejectsBadRequests() = runBlocking {
        val (_, token) = clients.add("Home Assistant")
        assertEquals(400, router.handle(req("POST", "/api/display", token, "nope")).status)
        assertEquals(400, router.handle(req("POST", "/api/display", token, """{"on":"maybe"}""")).status)
        assertEquals(405, router.handle(req("GET", "/api/display", token)).status)
        assertEquals(405, router.handle(req("POST", "/api/state", token)).status)
        // Schutz gegen DNS-Rebinding
        assertEquals(403, router.handle(req("GET", "/api/state", token, host = "evil.example.com")).status)
        // Ohne Schlüssel kein Befehl
        assertEquals(401, router.handle(req("POST", "/api/display", body = """{"on":false}""")).status)
        assertTrue(panel.commands.isEmpty())
    }

    @Test
    fun pairingHandsOutBaseAddressAndStableId() = runBlocking {
        assertEquals(409, router.handle(req("POST", "/pair")).status)
        pairing.open("Home Assistant")
        val start = json(router.handle(req("POST", "/pair")).body)
        val id = start["id"]!!.jsonPrimitive.content
        assertTrue(pairing.approve())
        val grant = json(router.handle(req("GET", "/pair/$id")).body)
        assertEquals("approved", grant["status"]!!.jsonPrimitive.content)
        assertEquals("http://192.168.1.224:8791", grant["base"]!!.jsonPrimitive.content)
        val token = grant["token"]!!.jsonPrimitive.content
        assertEquals(clients.authenticate(token)!!.id.take(8), grant["id"]!!.jsonPrimitive.content)
        assertEquals(200, router.handle(req("GET", "/api/state", token)).status)
    }

    @Test
    fun parseCommandVariants() {
        assertEquals(DisplayCommand.ON, PanelApiRouter.parseCommand("""{"on":true}"""))
        assertEquals(DisplayCommand.OFF, PanelApiRouter.parseCommand("""{"on":false}"""))
        assertEquals(DisplayCommand.SCREENSAVER, PanelApiRouter.parseCommand("""{"mode":"Screensaver"}"""))
        assertNull(PanelApiRouter.parseCommand("""{"mode":"dim"}"""))
        assertNull(PanelApiRouter.parseCommand("[]"))
        assertNull(PanelApiRouter.parseCommand(""))
    }
}
