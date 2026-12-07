package app.raum.appliances

import app.raum.data.backup.BackupMapper
import app.raum.data.backup.SettingsDto
import app.raum.data.database.CommandJson
import app.raum.data.database.SceneWithActions
import app.raum.data.database.toDomain
import app.raum.data.database.toEntities
import app.raum.data.repository.InMemoryHomeRepository
import app.raum.diagnostics.EventLog
import app.raum.domain.models.ApplianceAction
import app.raum.domain.models.Home
import app.raum.domain.models.Scene
import app.raum.domain.usecases.ApplianceGateway
import app.raum.domain.usecases.ApplianceOutcome
import app.raum.domain.usecases.DeviceService
import app.raum.domain.usecases.SceneRunner
import app.raum.domain.usecases.UiMessageBus
import app.raum.homeconnect.HcKeys
import app.raum.homeconnect.HcOptionDef
import app.raum.homeconnect.HcProgram
import app.raum.matter.controller.mock.MockHomeSeed
import app.raum.matter.controller.mock.MockMatterController
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class ApplianceSceneTest {

    private val now = ZonedDateTime.of(2026, 12, 7, 10, 0, 0, 0, ZoneId.of("Europe/Zurich"))

    private fun program(vararg options: HcOptionDef) = HcProgram("P.Eco50", "Eco 50°", options.toList(), detailed = true)
    // Wäsche: frühestes Ende = Programmdauer (Standardwert 2 h)
    private val finish = HcOptionDef(HcKeys.FINISH_IN_RELATIVE, "Fertig in", "Int", "seconds", 60.0, 86_340.0, 60.0, default = JsonPrimitive(7_200))
    private val startIn = HcOptionDef(HcKeys.START_IN_RELATIVE, "Start in", "Int", "seconds", 0.0, 86_340.0, 60.0)

    @Test
    fun `laundry finishes at the chosen time`() {
        val opts = ApplianceBridge.timing(ApplianceKind.WASHER, program(finish), "17:30", now)
        assertEquals(mapOf(HcKeys.FINISH_IN_RELATIVE to JsonPrimitive(27_000L)), opts)
    }

    @Test
    fun `laundry starts right away when the time is shorter than the programme`() {
        assertTrue(ApplianceBridge.timing(ApplianceKind.WASHER, program(finish), "11:30", now).isEmpty())
    }

    @Test
    fun `dishwasher starts at the chosen time`() {
        val opts = ApplianceBridge.timing(ApplianceKind.DISHWASHER, program(startIn), "13:00", now)
        assertEquals(mapOf(HcKeys.START_IN_RELATIVE to JsonPrimitive(10_800L)), opts)
    }

    @Test
    fun `past time, no time or no option means right away`() {
        assertTrue(ApplianceBridge.timing(ApplianceKind.DISHWASHER, program(startIn), "09:00", now).isEmpty())
        assertTrue(ApplianceBridge.timing(ApplianceKind.DISHWASHER, program(startIn), null, now).isEmpty())
        assertTrue(ApplianceBridge.timing(ApplianceKind.DISHWASHER, program(), "13:00", now).isEmpty())
        assertTrue(ApplianceBridge.timing(ApplianceKind.DISHWASHER, program(startIn), "kaputt", now).isEmpty())
    }

    @Test
    fun `new cards get a sensible first action`() {
        assertEquals(ApplianceAction.Power("c", on = false), ApplianceBridge.defaultAction(SceneAppliance("c", "Kaffee", ApplianceKind.COFFEE, true)))
        assertEquals(ApplianceAction.Start("d"), ApplianceBridge.defaultAction(SceneAppliance("d", "Spüler", ApplianceKind.DISHWASHER, true)))
        assertEquals(ApplianceAction.Clean("mova:1"), ApplianceBridge.defaultAction(SceneAppliance("mova:1", "Sauger", ApplianceKind.VACUUM, true)))
        assertEquals(null, ApplianceBridge.defaultAction(SceneAppliance("grohe:1", "Blue", ApplianceKind.WATER, true)))
    }

    // --- Speichern ----------------------------------------------------------------------------

    private val appliances = listOf(
        ApplianceAction.Clean("mova:abc", listOf(2, 5)),
        ApplianceAction.Start("SIEMENS-SN1", "Dishcare.Dishwasher.Program.Eco50", at = "06:30", catchUp = true),
        ApplianceAction.Power("SIEMENS-TI9", on = false),
        ApplianceAction.Stop("BOSCH-WAT"),
        ApplianceAction.Dock("mova:def"),
    )

    @Test
    fun `stored format is stable`() {
        assertEquals(
            """{"type":"start","applianceId":"x","at":"06:30"}""",
            CommandJson.encodeToString(ApplianceAction.serializer(), ApplianceAction.Start("x", at = "06:30")),
        )
    }

    @Test
    fun `scenes keep their appliances in the database`() {
        val scene = Scene(UUID.randomUUID(), "Ich gehe", "away", emptyList(), appliances)
        val (entity, actions) = scene.toEntities(0)
        assertEquals(scene, SceneWithActions(entity, actions).toDomain())
    }

    @Test
    fun `unknown appliance actions from a newer version are skipped, not the whole scene`() {
        val scene = Scene(UUID.randomUUID(), "Ich gehe", "away", emptyList(), appliances.take(1))
        val (entity, actions) = scene.toEntities(0)
        val newer = entity.copy(appliancesJson = entity.appliancesJson.removeSuffix("]") + "," + """{"type":"brew","applianceId":"x"}""" + "]")
        assertEquals(appliances.take(1), SceneWithActions(newer, actions).toDomain().appliances)
    }

    @Test
    fun `backups keep the appliances`() {
        val home = Home(UUID.randomUUID(), "Test", Instant.parse("2026-01-01T00:00:00Z"))
        val scene = MockHomeSeed.scenes.first().let { it.copy(appliances = appliances) }
        val doc = BackupMapper.toDocument(home, MockHomeSeed.rooms, MockHomeSeed.deviceMetadata, listOf(scene), emptyList(), SettingsDto(), "1.0", 7)
        val plan = BackupMapper.plan(doc, currentDbSchema = 7, knownNodeIds = MockHomeSeed.devices.map { it.nodeId }.toSet())
        assertEquals(appliances, plan.scenes.single().appliances)
    }

    // --- Ausführen ----------------------------------------------------------------------------

    private class FakeGateway(val outcomes: Map<String, ApplianceOutcome>) : ApplianceGateway {
        val ran = mutableListOf<ApplianceAction>()
        override fun name(applianceId: String) = applianceId.uppercase()
        override suspend fun run(action: ApplianceAction): ApplianceOutcome { synchronized(ran) { ran += action }; return outcomes.getValue(action.applianceId) }
    }

    @Test
    fun `not ready appliances are notes, failures are failures`() = runTest {
        val controller = MockMatterController(scope = backgroundScope, latencyMs = 0L..0L, failureRate = 0.0, simulationTickMs = null)
        val repo = InMemoryHomeRepository("Test", MockHomeSeed.rooms, MockHomeSeed.deviceMetadata, MockHomeSeed.scenes, MockHomeSeed.automations)
        val strings = app.raum.i18n.XmlStrings("de")
        val messages = UiMessageBus()
        val log = EventLog()
        val devices = DeviceService(controller, repo, messages, log, backgroundScope, strings)
        runCurrent()
        val gateway = FakeGateway(mapOf(
            "a" to ApplianceOutcome.Done,
            "b" to ApplianceOutcome.Skipped("Fernstart ist am Gerät nicht erlaubt"),
            "c" to ApplianceOutcome.Deferred,
            "d" to ApplianceOutcome.Failed("Vom Gerät abgelehnt"),
        ))
        val runner = SceneRunner(devices, messages, log, strings, gateway)
        val scene = Scene(UUID.randomUUID(), "Ich gehe", "away", emptyList(), listOf("a", "b", "c", "d").map { ApplianceAction.Power(it, false) })

        val result = runner.run(scene, notify = false)

        assertEquals(4, gateway.ran.size)
        assertEquals(listOf("D"), result.failedDevices)
        assertEquals(3, result.succeeded)
        assertEquals(2, result.notes.size)
        assertTrue(result.notes.any { "B übersprungen" in it })
        assertTrue(result.notes.any { it.startsWith("C ") })
        assertFalse(result.isComplete)
    }

    @Test
    fun `a scene with only appliances is not empty`() {
        assertFalse(Scene(UUID.randomUUID(), "x", "away", emptyList(), appliances).isEmpty)
        assertTrue(Scene(UUID.randomUUID(), "x", "away", emptyList()).isEmpty)
    }
}
