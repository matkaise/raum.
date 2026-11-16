package app.raum.agent

import app.raum.automation.AutomationDescriber
import app.raum.automation.conditions.DeviceReadings
import app.raum.domain.models.AutomationAction
import app.raum.domain.models.Condition
import app.raum.domain.models.CoverCapability
import app.raum.domain.models.Device
import app.raum.domain.models.DeviceProperty
import app.raum.domain.models.LightCapability
import app.raum.domain.models.Scene
import app.raum.domain.models.SensorMetric
import app.raum.domain.models.ThermostatCapability
import app.raum.domain.models.Trigger
import app.raum.domain.models.find
import app.raum.domain.usecases.SceneTargets
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.UUID

/**
 * Werkzeuge für KI-Assistenten. Lesen ist frei; alles Ändernde wird nur als Vorschlag abgelegt und wartet auf die
 * Bestätigung am Panel. Einstellungen, PIN, Sicherung, Matter, Bridge und Zugangsdaten gibt es hier bewusst nicht.
 */
class AgentTools(
    private val proposals: ProposalService,
    private val describer: () -> AutomationDescriber,
    /** Szene sofort ausführen; Ergebnis: Namen der Geräte, die nicht reagiert haben. */
    private val runScene: suspend (Scene) -> List<String>,
) : McpToolbox {

    override fun definitions(client: AgentClient): List<JsonObject> =
        DEFINITIONS.filter { client.mayRunScenes || it["name"] != JsonPrimitive("run_scene") }

    override suspend fun call(client: AgentClient, name: String, arguments: JsonObject): ToolResult? = try {
        when (name) {
            "list_rooms" -> ToolResult(listRooms())
            "list_devices" -> ToolResult(listDevices((arguments["roomId"] as? JsonPrimitive)?.contentOrNull))
            "list_scenes" -> ToolResult(listScenes())
            "list_automations" -> ToolResult(listAutomations())
            "list_proposals" -> ToolResult(listProposals(client))
            "propose_scene" -> outcome(proposals.proposeScene(client, AgentJson.strict.decodeFromJsonElement<AgentSceneInput>(arguments)))
            "propose_automation" -> outcome(proposals.proposeAutomation(client, AgentJson.strict.decodeFromJsonElement<AgentAutomationInput>(arguments)))
            "propose_delete" -> outcome(proposals.proposeDelete(client, AgentJson.strict.decodeFromJsonElement<AgentDeleteInput>(arguments)))
            "withdraw_proposal" -> withdraw(client, arguments)
            "run_scene" -> if (client.mayRunScenes) runScene(arguments) else null
            else -> null
        }
    } catch (e: SerializationException) {
        error(listOf("Invalid arguments: ${e.message?.lineSequence()?.firstOrNull()?.take(300)}"))
    } catch (e: IllegalArgumentException) {
        error(listOf("Invalid arguments: ${e.message?.take(300)}"))
    }

    private fun error(errors: List<String>) = ToolResult(
        buildJsonObject { put("status", "invalid"); put("errors", JsonArray(errors.map(::JsonPrimitive))) }, isError = true,
    )

    private fun listRooms(): JsonObject {
        val home = proposals.snapshot()
        return buildJsonObject {
            putJsonArray("rooms") { home.rooms.sortedBy { it.sortOrder }.forEach { r -> add(buildJsonObject { put("id", r.id.toString()); put("name", r.name) }) } }
        }
    }

    private fun listDevices(roomId: String?): JsonObject {
        val home = proposals.snapshot()
        val rooms = home.rooms.associateBy { it.id }
        val list = home.devices.filter { roomId == null || it.roomId?.toString() == roomId }
        return buildJsonObject { putJsonArray("devices") { list.forEach { add(device(it, rooms[it.roomId]?.name)) } } }
    }

    private fun device(d: Device, room: String?): JsonObject = buildJsonObject {
        put("id", d.id.toString())
        put("name", d.displayName)
        put("room", room)
        put("roomId", d.roomId?.toString())
        put("category", d.category.name.lowercase())
        put("online", d.isOnline)
        put("targetType", ProposalValidator.targetType(d))
        SceneTargets.capture(d)?.let { put("currentState", AgentJson.lenient.encodeToJsonElement(AgentTarget.from(it))) }
        putJsonObject("supports") {
            d.capabilities.find<LightCapability>()?.let { l ->
                put("brightness", l.isDimmable)
                put("color", l.supportsColor)
                if (l.supportsColorTemperature) {
                    val r = l.colorTemperatureRange
                    if (r != null) putJsonArray("colorTemperatureKelvin") { add(JsonPrimitive(r.first)); add(JsonPrimitive(r.last)) }
                    else put("colorTemperatureKelvin", true)
                }
            }
            d.capabilities.find<ThermostatCapability>()?.let { t ->
                put("minCelsius", t.minTargetCelsius); put("maxCelsius", t.maxTargetCelsius)
                putJsonArray("modes") { t.supportedModes.forEach { add(JsonPrimitive(it.name)) } }
            }
            d.capabilities.find<CoverCapability>()?.let { put("tilt", it.hasTilt) }
        }
        putJsonArray("triggerProperties") { DeviceProperty.entries.filter { DeviceReadings.supports(d, it) }.forEach { add(JsonPrimitive(it.name)) } }
        putJsonArray("metrics") { SensorMetric.entries.filter { DeviceReadings.supports(d, it) }.forEach { add(JsonPrimitive(it.name)) } }
        putJsonObject("readings") {
            DeviceProperty.entries.forEach { p -> DeviceReadings.property(d, p)?.let { put(p.name, it) } }
            SensorMetric.entries.forEach { m -> DeviceReadings.metric(d, m)?.let { put(m.name, it) } }
        }
    }

    private fun sceneJson(s: Scene, home: HomeSnapshot): JsonObject = buildJsonObject {
        put("id", s.id.toString()); put("name", s.name); put("icon", s.icon)
        putJsonArray("devices") {
            s.actions.groupBy { it.deviceId }.forEach { (deviceId, actions) ->
                val target = SceneTargets.fromCommands(actions.map { it.command }, home.device(deviceId)) ?: return@forEach
                add(buildJsonObject {
                    put("deviceId", deviceId.toString())
                    put("deviceName", home.device(deviceId)?.displayName)
                    put("target", AgentJson.lenient.encodeToJsonElement(AgentTarget.from(target)))
                })
            }
        }
    }

    private fun listScenes(): JsonObject {
        val home = proposals.snapshot()
        return buildJsonObject { putJsonArray("scenes") { home.scenes.forEach { add(sceneJson(it, home)) } } }
    }

    private fun listAutomations(): JsonObject {
        val home = proposals.snapshot()
        val d = describer()
        return buildJsonObject {
            putJsonArray("automations") {
                home.automations.forEach { a ->
                    add(buildJsonObject {
                        put("id", a.id.toString()); put("name", a.name); put("enabled", a.enabled)
                        put("description", d.sentence(a))
                        put("triggers", AgentJson.lenient.encodeToJsonElement<List<Trigger>>(a.triggers))
                        put("conditions", AgentJson.lenient.encodeToJsonElement<List<Condition>>(a.conditions))
                        put("actions", AgentJson.lenient.encodeToJsonElement<List<AgentAction>>(a.actions.mapNotNull { x -> AgentAction.from(x, home::device) }))
                    })
                }
            }
        }
    }

    private fun summary(p: Proposal, home: HomeSnapshot): String {
        val d = describer()
        return when (p.kind) {
            ProposalKind.SCENE_UPSERT -> p.scene!!.let { s ->
                "${s.name}: " + s.actions.groupBy { it.deviceId }.map { (id, a) -> d.action(AutomationAction.ControlDevice(id, a.map { it.command })) }.joinToString(", ")
            }
            ProposalKind.AUTOMATION_UPSERT -> "${p.automation!!.name}: ${d.sentence(p.automation)}"
            ProposalKind.SCENE_DELETE -> "delete scene '${home.scene(p.targetId)?.name ?: p.targetId}'"
            ProposalKind.AUTOMATION_DELETE -> "delete automation '${home.automation(p.targetId)?.name ?: p.targetId}'"
        }
    }

    private fun listProposals(client: AgentClient): JsonObject {
        val home = proposals.snapshot()
        return buildJsonObject {
            putJsonArray("proposals") {
                proposals.forClient(client.id).forEach { p ->
                    add(buildJsonObject {
                        put("proposalId", p.id.toString()); put("kind", p.kind.name.lowercase()); put("targetId", p.targetId.toString())
                        put("update", p.isUpdate); put("summary", summary(p, home)); put("status", "pending_approval")
                    })
                }
            }
            put("note", "Applied or rejected proposals disappear from this list.")
        }
    }

    private fun outcome(o: ProposeOutcome): ToolResult = when (o) {
        is ProposeOutcome.Rejected -> error(o.errors)
        is ProposeOutcome.Created -> {
            val home = proposals.snapshot()
            ToolResult(buildJsonObject {
                put("status", "pending_approval")
                put("proposalId", o.proposal.id.toString())
                put("targetId", o.proposal.targetId.toString())
                put("summary", summary(o.proposal, home))
                putJsonArray("warnings") { o.warnings.forEach { add(JsonPrimitive(it.name)) } }
                put("message", "Saved as a proposal. Nothing has changed yet: the user must review and confirm it on the raum. panel. Tell the user to check the panel.")
            })
        }
    }

    private suspend fun withdraw(client: AgentClient, args: JsonObject): ToolResult {
        val id = (args["proposalId"] as? JsonPrimitive)?.contentOrNull?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            ?: return error(listOf("proposalId must be a UUID from list_proposals"))
        return if (proposals.withdraw(client.id, id)) ToolResult(buildJsonObject { put("status", "withdrawn") })
        else error(listOf("No open proposal $id from this assistant (already applied, rejected or withdrawn?)"))
    }

    private suspend fun runScene(args: JsonObject): ToolResult {
        val id = (args["sceneId"] as? JsonPrimitive)?.contentOrNull?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            ?: return error(listOf("sceneId must be a UUID from list_scenes"))
        val scene = proposals.snapshot().scene(id) ?: return error(listOf("scene $id does not exist (use list_scenes)"))
        val failed = runScene(scene)
        return ToolResult(buildJsonObject {
            put("status", if (failed.isEmpty()) "done" else "partial")
            putJsonArray("failedDevices") { failed.forEach { add(JsonPrimitive(it)) } }
        })
    }

    companion object {
        const val INSTRUCTIONS = """raum. is a local smart home panel. You can read rooms, devices, scenes and automations, and PROPOSE new or changed scenes and automations.
Nothing you propose takes effect until the user confirms it on the panel. After proposing, tell the user to review it on the panel.
Workflow: call list_devices (and list_scenes/list_automations) first and use the exact ids. Describe devices by target state (type light/switch/thermostat/cover) as given in each device's targetType and supports.
If a proposal is rejected with errors, fix them and propose again; a new proposal for the same scene/automation replaces your earlier one.
Times are minutes after midnight in the panel's local time; weekdays are 1 (Monday) .. 7 (Sunday), empty = every day."""

        private val TARGET_SCHEMA = """
        {"description":"Target state of a device. Use the type from the device's targetType.","oneOf":[
          {"type":"object","properties":{"type":{"const":"light"},"on":{"type":"boolean"},
            "brightnessPercent":{"type":"integer","minimum":1,"maximum":100},
            "colorTemperatureKelvin":{"type":"integer","description":"only if supports.colorTemperatureKelvin; within that range"},
            "color":{"type":"object","properties":{"red":{"type":"integer"},"green":{"type":"integer"},"blue":{"type":"integer"}},"required":["red","green","blue"]}},
            "required":["type","on"],"additionalProperties":false},
          {"type":"object","properties":{"type":{"const":"switch"},"on":{"type":"boolean"}},"required":["type","on"],"additionalProperties":false},
          {"type":"object","properties":{"type":{"const":"thermostat"},"targetCelsius":{"type":"number"},
            "mode":{"enum":["OFF","HEAT","COOL","AUTO"]}},"required":["type","targetCelsius"],"additionalProperties":false},
          {"type":"object","properties":{"type":{"const":"cover"},"openPercent":{"type":"integer","minimum":0,"maximum":100,"description":"100 = fully open"},
            "tiltOpenPercent":{"type":"integer","minimum":0,"maximum":100}},"required":["type","openPercent"],"additionalProperties":false}
        ]}"""

        private const val WEEKDAYS = """{"type":"array","items":{"type":"integer","minimum":1,"maximum":7},"description":"1 = Monday .. 7 = Sunday; empty = every day"}"""
        private const val UUID_S = """{"type":"string","format":"uuid"}"""

        private val TRIGGER_SCHEMA = """
        {"oneOf":[
          {"type":"object","description":"At a time of day","properties":{"type":{"const":"time"},"minuteOfDay":{"type":"integer","minimum":0,"maximum":1439},"weekdays":$WEEKDAYS},"required":["type","minuteOfDay"]},
          {"type":"object","description":"At sunrise/sunset (needs a location on the panel)","properties":{"type":{"const":"sun"},"event":{"enum":["SUNRISE","SUNSET"]},"offsetMinutes":{"type":"integer"},"weekdays":$WEEKDAYS},"required":["type","event"]},
          {"type":"object","description":"Device property changes to value (edge triggered)","properties":{"type":{"const":"device_state"},"deviceId":$UUID_S,"property":{"enum":["POWER","CONTACT_OPEN","OCCUPIED"]},"value":{"type":"boolean"}},"required":["type","deviceId","property","value"]},
          {"type":"object","description":"Sensor value crosses a threshold","properties":{"type":{"const":"sensor_threshold"},"deviceId":$UUID_S,"metric":{"enum":["TEMPERATURE","HUMIDITY"]},"comparison":{"enum":["ABOVE","BELOW"]},"threshold":{"type":"number"}},"required":["type","deviceId","metric","comparison","threshold"]},
          {"type":"object","description":"Device becomes reachable/unreachable","properties":{"type":{"const":"connectivity"},"deviceId":$UUID_S,"online":{"type":"boolean"}},"required":["type","deviceId","online"]},
          {"type":"object","description":"When the panel starts","properties":{"type":{"const":"system_start"}},"required":["type"]}
        ]}"""

        private val CONDITION_SCHEMA = """
        {"oneOf":[
          {"type":"object","description":"Between two times (may cross midnight)","properties":{"type":{"const":"time_window"},"fromMinute":{"type":"integer"},"toMinute":{"type":"integer"}},"required":["type","fromMinute","toMinute"]},
          {"type":"object","properties":{"type":{"const":"weekdays"},"weekdays":$WEEKDAYS},"required":["type","weekdays"]},
          {"type":"object","properties":{"type":{"const":"device_state"},"deviceId":$UUID_S,"property":{"enum":["POWER","CONTACT_OPEN","OCCUPIED"]},"value":{"type":"boolean"}},"required":["type","deviceId","property","value"]},
          {"type":"object","properties":{"type":{"const":"sensor_value"},"deviceId":$UUID_S,"metric":{"enum":["TEMPERATURE","HUMIDITY"]},"comparison":{"enum":["ABOVE","BELOW"]},"threshold":{"type":"number"}},"required":["type","deviceId","metric","comparison","threshold"]}
        ]}"""

        private val ACTION_SCHEMA = """
        {"oneOf":[
          {"type":"object","properties":{"type":{"const":"control_device"},"deviceId":$UUID_S,"target":$TARGET_SCHEMA},"required":["type","deviceId","target"]},
          {"type":"object","properties":{"type":{"const":"run_scene"},"sceneId":$UUID_S},"required":["type","sceneId"]},
          {"type":"object","properties":{"type":{"const":"delay"},"seconds":{"type":"integer","minimum":1,"maximum":86400}},"required":["type","seconds"]},
          {"type":"object","description":"Notification on the panel","properties":{"type":{"const":"notify"},"message":{"type":"string","maxLength":200}},"required":["type","message"]}
        ]}"""

        private fun tool(name: String, title: String, description: String, schema: String, readOnly: Boolean): JsonObject =
            buildJsonObject {
                put("name", name)
                put("title", title)
                put("description", description)
                put("inputSchema", AgentJson.lenient.parseToJsonElement(schema).jsonObject)
                putJsonObject("annotations") {
                    put("readOnlyHint", readOnly)
                    put("destructiveHint", false)
                    put("openWorldHint", false)
                }
            }

        private const val EMPTY = """{"type":"object","properties":{},"additionalProperties":false}"""

        val DEFINITIONS: List<JsonObject> = listOf(
            tool("list_rooms", "List rooms", "Rooms of the home with their ids.", EMPTY, true),
            tool("list_devices", "List devices",
                "Devices with id, room, targetType (how to control it in scenes/automations: light, switch, thermostat, cover; null = sensor only), supported ranges, current state, triggerProperties and metrics usable in triggers/conditions.",
                """{"type":"object","properties":{"roomId":{"type":"string","format":"uuid","description":"optional: only this room"}},"additionalProperties":false}""", true),
            tool("list_scenes", "List scenes", "Scenes with the target state of each device.", EMPTY, true),
            tool("list_automations", "List automations", "Automations (\"Abläufe\") with triggers, conditions, actions and a plain-language description.", EMPTY, true),
            tool("list_proposals", "List my proposals", "Your proposals that still wait for the user's confirmation on the panel.", EMPTY, true),
            tool("propose_scene", "Propose a scene",
                "Propose a new scene, or a change to an existing one (pass its id; the device list replaces the old one). Takes effect only after the user confirms on the panel.",
                """{"type":"object","properties":{
                    "id":{"type":"string","format":"uuid","description":"existing scene to change; omit for a new scene"},
                    "name":{"type":"string","maxLength":40},
                    "icon":{"enum":["power","movie","night","sunrise","away","home","relax","dinner","work","reading","tv","party"]},
                    "devices":{"type":"array","minItems":1,"maxItems":50,"items":{"type":"object","properties":{"deviceId":$UUID_S,"target":$TARGET_SCHEMA},"required":["deviceId","target"],"additionalProperties":false}}
                  },"required":["name","devices"],"additionalProperties":false}""", false),
            tool("propose_automation", "Propose an automation",
                "Propose a new automation (\"Ablauf\"), or a change to an existing one (pass its id; replaces triggers, conditions and actions). Any trigger fires it (OR); all conditions must hold (AND); actions run in order. Takes effect only after the user confirms on the panel.",
                """{"type":"object","properties":{
                    "id":{"type":"string","format":"uuid","description":"existing automation to change; omit for a new one"},
                    "name":{"type":"string","maxLength":40},
                    "triggers":{"type":"array","minItems":1,"maxItems":10,"items":$TRIGGER_SCHEMA},
                    "conditions":{"type":"array","maxItems":10,"items":$CONDITION_SCHEMA},
                    "actions":{"type":"array","minItems":1,"maxItems":50,"items":$ACTION_SCHEMA}
                  },"required":["name","triggers","actions"],"additionalProperties":false}""", false),
            tool("propose_delete", "Propose deleting",
                "Propose deleting a scene or an automation. Takes effect only after the user confirms on the panel.",
                """{"type":"object","properties":{"kind":{"enum":["scene","automation"]},"id":$UUID_S},"required":["kind","id"],"additionalProperties":false}""", false),
            tool("withdraw_proposal", "Withdraw a proposal", "Withdraw one of your open proposals.",
                """{"type":"object","properties":{"proposalId":$UUID_S},"required":["proposalId"],"additionalProperties":false}""", false),
            tool("run_scene", "Run a scene", "Run an existing scene right now (the user allowed this assistant to run scenes).",
                """{"type":"object","properties":{"sceneId":$UUID_S},"required":["sceneId"],"additionalProperties":false}""", false),
        )
    }
}

