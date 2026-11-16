package app.raum.agent

import app.raum.automation.AutomationDescriber
import app.raum.data.repository.InMemoryHomeRepository
import app.raum.diagnostics.EventLog
import app.raum.domain.models.Automation
import app.raum.domain.models.AutomationAction
import app.raum.domain.models.Capability
import app.raum.domain.models.CoverCapability
import app.raum.domain.models.Device
import app.raum.domain.models.DeviceCommand
import app.raum.domain.models.DeviceProperty
import app.raum.domain.models.LightCapability
import app.raum.domain.models.OccupancyCapability
import app.raum.domain.models.OnlineState
import app.raum.domain.models.Scene
import app.raum.domain.models.SceneAction
import app.raum.domain.models.SunEvent
import app.raum.domain.models.SwitchCapability
import app.raum.domain.models.ThermostatCapability
import app.raum.domain.models.ThermostatMode
import app.raum.domain.models.Trigger
import app.raum.i18n.XmlStrings
import app.raum.security.InMemoryKeyValueStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.util.UUID

private fun device(name: String, vararg caps: Capability) = Device(
    id = UUID.nameUUIDFromBytes(name.toByteArray()), matterNodeId = 1u, displayName = name, roomId = null,
    vendorName = null, productName = null, onlineState = OnlineState.ONLINE, favorite = false, lastSeenAt = null,
    capabilities = caps.toList(),
)

private fun ProposeOutcome.created(): ProposeOutcome.Created =
    this as? ProposeOutcome.Created ?: throw AssertionError("rejected: " + (this as ProposeOutcome.Rejected).errors)

private class Home(hasLocation: Boolean = true) {
    val light = device("Deckenleuchte", LightCapability(true, 70, 2900, 2200..6500))
    val bulb = device("Lampe ohne Dimmer", LightCapability(false))
    val plug = device("Kaffeemaschine", SwitchCapability(false))
    val thermostat = device("Thermostat", ThermostatCapability(21.0, 21.5, ThermostatMode.HEAT))
    val cover = device("Storen", CoverCapability(100, tiltOpenPercent = 50))
    val motion = device("Bewegung Flur", OccupancyCapability(false))
    val devices = listOf(light, bulb, plug, thermostat, cover, motion)

    val existingScene = Scene(UUID.randomUUID(), "Abend", "night", listOf(SceneAction(light.id, DeviceCommand.SetOn(false))))
    val usingAutomation = Automation(
        UUID.randomUUID(), "Abends", true, listOf(Trigger.TimeOfDay(20 * 60)), emptyList(), listOf(AutomationAction.RunScene(existingScene.id)),
    )
    val repo = InMemoryHomeRepository("Test", emptyList(), emptyList(), listOf(existingScene), listOf(usingAutomation))
    val strings = XmlStrings("de")
    val log = EventLog()
    val saved = mutableListOf<UUID>()
    val service = ProposalService(
        InMemoryProposalStore(), repo, devices = { devices }, hasLocation = { hasLocation }, log = log, strings = strings,
        sceneIcons = setOf("power", "movie", "night"), onAutomationSaved = { saved += it },
    )
    val clients = AgentClientStore(InMemoryKeyValueStore())
    val client: AgentClient
    val token: String
    init { clients.add("Claude").let { client = it.first; token = it.second } }
}

class ProposalValidatorTest {
    private val h = Home()

    private fun errors(input: AgentSceneInput) = (ProposalValidator.scene(input, h.service.snapshot(), setOf("power")) as Checked.Invalid).errors

    @Test
    fun sceneBecomesCommandsInEditorOrder() {
        val r = ProposalValidator.scene(
            AgentSceneInput(name = " Kino ", devices = listOf(AgentSceneDevice(h.light.id, AgentTarget.Light(true, 40, 2700)))),
            h.service.snapshot(), setOf("power"),
        ) as Checked.Ok
        assertEquals("Kino", r.value.name)
        assertEquals("power", r.value.icon)
        assertEquals(
            listOf(DeviceCommand.SetOn(true), DeviceCommand.SetColorTemperature(2700), DeviceCommand.SetBrightness(40)),
            r.value.actions.map { it.command },
        )
    }

    @Test
    fun targetMustFitDevice() {
        assertTrue(errors(AgentSceneInput(name = "X", devices = listOf(AgentSceneDevice(h.light.id, AgentTarget.Switch(true)))))
            .single().contains("use type 'light'"))
        assertTrue(errors(AgentSceneInput(name = "X", devices = listOf(AgentSceneDevice(h.light.id, AgentTarget.Light(true, colorTemperatureKelvin = 9000)))))
            .any { it.contains("2200..6500") })
        assertTrue(errors(AgentSceneInput(name = "X", devices = listOf(AgentSceneDevice(h.bulb.id, AgentTarget.Light(true, brightnessPercent = 50)))))
            .single().contains("not dimmable"))
        assertTrue(errors(AgentSceneInput(name = "X", devices = listOf(AgentSceneDevice(h.thermostat.id, AgentTarget.Thermostat(40.0)))))
            .single().contains("5.0..30.0"))
        assertTrue(errors(AgentSceneInput(name = "X", devices = listOf(AgentSceneDevice(h.thermostat.id, AgentTarget.Thermostat(20.0, ThermostatMode.COOL)))))
            .single().contains("supports modes"))
        assertTrue(errors(AgentSceneInput(name = "X", devices = listOf(AgentSceneDevice(h.motion.id, AgentTarget.Switch(true)))))
            .single().contains("cannot be controlled"))
        assertTrue(errors(AgentSceneInput(name = "X", devices = listOf(AgentSceneDevice(UUID.randomUUID(), AgentTarget.Switch(true)))))
            .single().contains("does not exist"))
        assertTrue(errors(AgentSceneInput(name = "", icon = "rocket", devices = emptyList())).size >= 3)
    }

    @Test
    fun sunNeedsLocation() {
        val noLoc = Home(hasLocation = false)
        val r = ProposalValidator.automation(
            AgentAutomationInput(name = "Abends", triggers = listOf(Trigger.Sun(SunEvent.SUNSET)), actions = listOf(AgentAction.ControlDevice(noLoc.light.id, AgentTarget.Light(true)))),
            noLoc.service.snapshot(),
        )
        assertTrue((r as Checked.Invalid).errors.single().contains("location"))
    }

    @Test
    fun warnings() = runBlocking {
        val loop = h.service.proposeAutomation(
            h.client,
            AgentAutomationInput(
                name = "Pingpong", triggers = listOf(Trigger.DeviceStateChanged(h.light.id, DeviceProperty.POWER, true)),
                actions = listOf(AgentAction.ControlDevice(h.light.id, AgentTarget.Light(false))),
            ),
        ).created()
        assertEquals(listOf(ProposalWarning.LOOP), loop.warnings)

        val night = h.service.proposeAutomation(
            h.client,
            AgentAutomationInput(
                name = "Nachts auf", triggers = listOf(Trigger.TimeOfDay(23 * 60)),
                actions = listOf(
                    AgentAction.ControlDevice(h.cover.id, AgentTarget.Cover(100)),
                    AgentAction.ControlDevice(h.thermostat.id, AgentTarget.Thermostat(18.0, ThermostatMode.OFF)),
                ),
            ),
        ).created()
        assertEquals(setOf(ProposalWarning.COVERS_AT_NIGHT, ProposalWarning.CLIMATE), night.warnings.toSet())

        val change = h.service.proposeScene(
            h.client, AgentSceneInput(id = h.existingScene.id, name = "Abend", devices = listOf(AgentSceneDevice(h.light.id, AgentTarget.Light(true)))),
        ).created()
        assertEquals(listOf(ProposalWarning.USED_BY_AUTOMATIONS), change.warnings)
    }
}

class ProposalServiceTest {
    private val h = Home()

    @Test
    fun nothingChangesBeforeApproval() = runBlocking {
        val p = (h.service.proposeScene(h.client, AgentSceneInput(name = "Kino", icon = "movie", devices = listOf(AgentSceneDevice(h.light.id, AgentTarget.Light(true, 30)))))
           .created()).proposal
        assertEquals(1, h.repo.scenes.value.size)
        assertEquals(1, h.service.proposals.value.size)

        assertEquals(ApproveResult.APPLIED, h.service.approve(p.id))
        val scene = h.repo.scenes.value.first { it.name == "Kino" }
        assertEquals("movie", scene.icon)
        assertTrue(h.service.proposals.value.isEmpty())
        assertTrue(h.log.recent.value.first().message.contains("Claude"))
    }

    @Test
    fun newAutomationIsActiveAfterApproval() = runBlocking {
        val p = (h.service.proposeAutomation(
            h.client,
            AgentAutomationInput(name = "Licht bei Bewegung", triggers = listOf(Trigger.DeviceStateChanged(h.motion.id, DeviceProperty.OCCUPIED, true)),
                actions = listOf(AgentAction.ControlDevice(h.light.id, AgentTarget.Light(true, 60)), AgentAction.Delay(60))),
        ).created()).proposal
        assertEquals(ApproveResult.APPLIED, h.service.approve(p.id))
        val a = h.repo.automations.value.first { it.name == "Licht bei Bewegung" }
        assertTrue(a.enabled)
        assertEquals(listOf(a.id), h.saved)
    }

    @Test
    fun updateKeepsEnabledStateOfExisting() = runBlocking {
        h.repo.setAutomationEnabled(h.usingAutomation.id, false)
        val p = (h.service.proposeAutomation(
            h.client,
            AgentAutomationInput(id = h.usingAutomation.id, name = "Abends", triggers = listOf(Trigger.TimeOfDay(21 * 60)),
                actions = listOf(AgentAction.RunScene(h.existingScene.id))),
        ).created()).proposal
        assertTrue(p.isUpdate)
        assertEquals(ApproveResult.APPLIED, h.service.approve(p.id))
        val a = h.repo.automations.value.single()
        assertFalse(a.enabled)
        assertEquals(Trigger.TimeOfDay(21 * 60), a.triggers.single())
    }

    @Test
    fun staleUpdateNeedsConfirmation() = runBlocking {
        val p = (h.service.proposeScene(
            h.client, AgentSceneInput(id = h.existingScene.id, name = "Abend", devices = listOf(AgentSceneDevice(h.light.id, AgentTarget.Light(true, 20)))),
        ).created()).proposal
        h.repo.upsertScene(h.existingScene.copy(name = "Abend (von Hand)"))
        assertEquals(ApproveResult.STALE, h.service.approve(p.id))
        assertEquals("Abend (von Hand)", h.repo.scenes.value.single().name)
        assertEquals(ApproveResult.APPLIED, h.service.approve(p.id, force = true))
        assertEquals("Abend", h.repo.scenes.value.single().name)
    }

    @Test
    fun deleteProposal() = runBlocking {
        val o = h.service.proposeDelete(h.client, AgentDeleteInput("scene", h.existingScene.id)).created()
        assertTrue(ProposalWarning.DELETES in o.warnings)
        assertEquals(1, h.repo.scenes.value.size)
        assertEquals(ApproveResult.APPLIED, h.service.approve(o.proposal.id))
        assertTrue(h.repo.scenes.value.isEmpty())
    }

    @Test
    fun newProposalForSameTargetReplacesOld() = runBlocking {
        val input = AgentSceneInput(id = h.existingScene.id, name = "Abend", devices = listOf(AgentSceneDevice(h.light.id, AgentTarget.Light(true))))
        h.service.proposeScene(h.client, input)
        h.service.proposeScene(h.client, input.copy(name = "Abend 2"))
        assertEquals("Abend 2", h.service.proposals.value.single().scene!!.name)
    }

    @Test
    fun missingDeviceBlocksApproval() = runBlocking {
        val devices = h.devices.toMutableList()
        val service = ProposalService(InMemoryProposalStore(), h.repo, { devices }, { true }, h.log, h.strings, setOf("power"))
        val p = (service.proposeScene(h.client, AgentSceneInput(name = "Kaffee", devices = listOf(AgentSceneDevice(h.plug.id, AgentTarget.Switch(true)))))
           .created()).proposal
        devices.remove(h.plug)
        assertEquals(ApproveResult.MISSING_REFERENCES, service.approve(p.id))
    }

    @Test
    fun withdrawAndDisconnect() = runBlocking {
        val p = (h.service.proposeScene(h.client, AgentSceneInput(name = "A", devices = listOf(AgentSceneDevice(h.plug.id, AgentTarget.Switch(true)))))
           .created()).proposal
        assertFalse(h.service.withdraw("someone-else", p.id))
        assertTrue(h.service.withdraw(h.client.id, p.id))
        h.service.proposeScene(h.client, AgentSceneInput(name = "B", devices = listOf(AgentSceneDevice(h.plug.id, AgentTarget.Switch(true)))))
        h.service.removeForClient(h.client.id)
        assertTrue(h.service.proposals.value.isEmpty())
    }
}

/** Ende-zu-Ende über Router und MCP, ohne Sockets. */
class McpRouterTest {
    private val h = Home()
    private val pairing = AgentPairing(h.clients)
    private val tools = AgentTools(
        h.service,
        describer = { AutomationDescriber(h.devices.associateBy { it.id }, h.repo.scenes.value.associate { it.id to it.name }, h.strings) },
        runScene = { emptyList() },
    )
    private val router = AgentRouter(h.clients, pairing, McpEndpoint(tools, "test", AgentTools.INSTRUCTIONS), page = { "<html></html>" }, limiter = RequestLimiter())
    private val remote = InetAddress.getByName("192.168.1.20")
    private var nextId = 1

    private fun post(body: String, token: String? = h.token, origin: String? = null, host: String = "192.168.1.40:8790") = runBlocking {
        val headers = buildMap {
            put("host", host); put("content-type", "application/json")
            token?.let { put("authorization", "Bearer $it") }
            origin?.let { put("origin", it) }
        }
        router.handle(HttpRequest("POST", "/mcp", headers, body, remote))
    }

    private fun rpc(method: String, params: String = "{}"): JsonObject {
        val r = post("""{"jsonrpc":"2.0","id":${nextId++},"method":"$method","params":$params}""")
        assertEquals(200, r.status)
        return Json.parseToJsonElement(r.body).jsonObject
    }

    private fun call(name: String, args: String): JsonObject = rpc("tools/call", """{"name":"$name","arguments":$args}""")["result"]!!.jsonObject

    @Test
    fun authAndOriginChecks() {
        assertEquals(401, post("{}", token = null).status)
        assertEquals(401, post("{}", token = "raum_wrong").status)
        assertEquals(403, post("{}", origin = "http://evil.example").status)
        assertEquals(403, post("{}", host = "evil.example:8790").status)
        // eigene Kopplungsseite schickt den passenden Origin
        assertEquals(200, post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""", origin = "http://192.168.1.40:8790").status)
    }

    @Test
    fun getOnMcpIsNotAllowed() = runBlocking {
        val r = router.handle(HttpRequest("GET", "/mcp", mapOf("host" to "localhost:8790", "authorization" to "Bearer ${h.token}"), "", remote))
        assertEquals(405, r.status)
    }

    @Test
    fun initializeAndNotifications() {
        val init = rpc("initialize", """{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"t","version":"1"}}""")
        assertEquals("2025-06-18", init["result"]!!.jsonObject["protocolVersion"]!!.jsonPrimitive.content)
        val unknown = rpc("initialize", """{"protocolVersion":"1999-01-01"}""")
        assertEquals(McpEndpoint.SUPPORTED_VERSIONS.first(), unknown["result"]!!.jsonObject["protocolVersion"]!!.jsonPrimitive.content)
        assertEquals(202, post("""{"jsonrpc":"2.0","method":"notifications/initialized"}""").status)
        assertNotNull(rpc("nope")["error"])
    }

    @Test
    fun toolListHidesRunSceneUnlessAllowed() {
        fun names() = rpc("tools/list")["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertFalse("run_scene" in names())
        assertTrue("propose_scene" in names())
        h.clients.setMayRunScenes(h.client.id, true)
        assertTrue("run_scene" in names())
    }

    @Test
    fun proposeSceneOverMcp() {
        val devices = call("list_devices", "{}")["structuredContent"]!!.jsonObject["devices"]!!.jsonArray
        assertEquals("light", devices.first { it.jsonObject["name"]!!.jsonPrimitive.content == "Deckenleuchte" }.jsonObject["targetType"]!!.jsonPrimitive.content)

        val ok = call("propose_scene", """{"name":"Kino","icon":"movie","devices":[{"deviceId":"${h.light.id}","target":{"type":"light","on":true,"brightnessPercent":25}}]}""")
        assertFalse(ok["isError"]!!.jsonPrimitive.boolean)
        assertEquals("pending_approval", ok["structuredContent"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals(1, h.service.proposals.value.size)
        assertNull(h.repo.scenes.value.firstOrNull { it.name == "Kino" })

        // Tippfehler im Feldnamen kommt als Fehler zurück statt still verloren zu gehen
        val typo = call("propose_scene", """{"name":"Kino","devices":[{"deviceId":"${h.light.id}","target":{"type":"light","on":true,"brightness":25}}]}""")
        assertTrue(typo["isError"]!!.jsonPrimitive.boolean)

        val wrong = call("propose_scene", """{"name":"Kino","devices":[{"deviceId":"${h.light.id}","target":{"type":"switch","on":true}}]}""")
        assertTrue(wrong["isError"]!!.jsonPrimitive.boolean)

        val mine = call("list_proposals", "{}")["structuredContent"]!!.jsonObject["proposals"]!!.jsonArray
        assertEquals(1, mine.size)
    }

    @Test
    fun proposeAutomationOverMcp() {
        val r = call(
            "propose_automation",
            """{"name":"Flur","triggers":[{"type":"device_state","deviceId":"${h.motion.id}","property":"OCCUPIED","value":true}],
               "conditions":[{"type":"time_window","fromMinute":1320,"toMinute":360}],
               "actions":[{"type":"control_device","deviceId":"${h.light.id}","target":{"type":"light","on":true,"brightnessPercent":10}},{"type":"delay","seconds":120},
                          {"type":"control_device","deviceId":"${h.light.id}","target":{"type":"light","on":false}}]}""",
        )
        assertFalse(r.toString(), r["isError"]!!.jsonPrimitive.boolean)
        val listed = call("list_automations", "{}")["structuredContent"]!!.jsonObject["automations"]!!.jsonArray
        assertEquals(1, listed.size) // Vorschlag ist noch nicht übernommen
    }
}
