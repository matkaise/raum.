package app.raum.domain

import app.raum.data.database.SceneWithActions
import app.raum.data.database.toDomain
import app.raum.data.database.toEntities
import app.raum.data.repository.InMemoryHomeRepository
import app.raum.diagnostics.EventLog
import app.raum.domain.models.ApplianceAction
import app.raum.domain.models.DeviceCommand
import app.raum.domain.models.Scene
import app.raum.domain.models.SceneAction
import app.raum.domain.usecases.ApplianceGateway
import app.raum.domain.usecases.ApplianceOutcome
import app.raum.domain.usecases.DeviceService
import app.raum.domain.usecases.SceneRunner
import app.raum.domain.usecases.UiMessageBus
import app.raum.matter.controller.mock.MockHomeSeed
import app.raum.matter.controller.mock.MockMatterController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class SceneDelayTest {

    private class Recorder : ApplianceGateway {
        val ran = mutableListOf<String>()
        override fun name(applianceId: String) = applianceId
        override suspend fun run(action: ApplianceAction): ApplianceOutcome { synchronized(ran) { ran += action.applianceId }; return ApplianceOutcome.Done }
    }

    private fun TestScope.runner(gateway: ApplianceGateway, scope: CoroutineScope?): SceneRunner {
        val controller = MockMatterController(scope = backgroundScope, latencyMs = 0L..0L, failureRate = 0.0, simulationTickMs = null)
        val repo = InMemoryHomeRepository("Test", MockHomeSeed.rooms, MockHomeSeed.deviceMetadata, MockHomeSeed.scenes, MockHomeSeed.automations)
        val strings = app.raum.i18n.XmlStrings("de")
        val messages = UiMessageBus()
        val log = EventLog()
        val devices = DeviceService(controller, repo, messages, log, backgroundScope, strings)
        runCurrent()
        return SceneRunner(devices, messages, log, strings, gateway, scope)
    }

    /** „Haus verlassen“: Storen sofort, Licht nach 2 min, Sauger nach 10 min. */
    private val leave = Scene(
        UUID.randomUUID(), "Haus verlassen", "night", emptyList(),
        listOf(ApplianceAction.Stop("storen"), ApplianceAction.Power("licht", false), ApplianceAction.Clean("sauger")),
        mapOf("licht" to 120, "sauger" to 600),
    )

    @Test
    fun `steps are grouped by delay, earliest first`() {
        val steps = SceneRunner.steps(leave)
        assertEquals(listOf(0, 120, 600), steps.map { it.delaySeconds })
        assertEquals(listOf("storen"), steps[0].appliances.map { it.applianceId })
        assertEquals(listOf("sauger"), steps[2].appliances.map { it.applianceId })
    }

    @Test
    fun `delayed steps run in the background, in order`() = runTest {
        val rec = Recorder()
        val r = runner(rec, backgroundScope)
        val result = r.run(leave, notify = false)
        assertTrue(result.pending)
        assertEquals(listOf("storen"), rec.ran)
        assertEquals(listOf(true, false, false), r.pending.value.getValue(leave.id).steps.map { it.done })

        advanceTimeBy(119_000); runCurrent()
        assertEquals(listOf("storen"), rec.ran)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(listOf("storen", "licht"), rec.ran)
        advanceTimeBy(480_000); runCurrent()
        assertEquals(listOf("storen", "licht", "sauger"), rec.ran)
        assertTrue(r.pending.value.isEmpty())
    }

    @Test
    fun `cancel drops what is still pending`() = runTest {
        val rec = Recorder()
        val r = runner(rec, backgroundScope)
        r.run(leave, notify = false)
        advanceTimeBy(121_000); runCurrent()
        r.cancel(leave.id, notify = false)
        advanceTimeBy(3_600_000); runCurrent()
        assertEquals(listOf("storen", "licht"), rec.ran)
        assertTrue(r.pending.value.isEmpty())
    }

    @Test
    fun `run now skips the waiting`() = runTest {
        val rec = Recorder()
        val r = runner(rec, backgroundScope)
        r.run(leave, notify = false)
        r.runNow(leave.id)
        runCurrent()
        assertEquals(listOf("storen", "licht", "sauger"), rec.ran)
        assertTrue(r.pending.value.isEmpty())
    }

    @Test
    fun `running again replaces the pending run`() = runTest {
        val rec = Recorder()
        val r = runner(rec, backgroundScope)
        r.run(leave, notify = false)
        advanceTimeBy(60_000); runCurrent()
        r.run(leave, notify = false)
        advanceTimeBy(70_000); runCurrent()
        // Der erste Lauf hätte „licht“ nach 120 s geschaltet – ersetzt, also erst 120 s nach dem zweiten Start
        assertEquals(listOf("storen", "storen"), rec.ran)
        advanceTimeBy(51_000); runCurrent()
        assertEquals(listOf("storen", "storen", "licht"), rec.ran)
    }

    @Test
    fun `without a scope run waits for everything`() = runTest {
        val rec = Recorder()
        val r = runner(rec, null)
        val result = r.run(leave, notify = false)
        assertEquals(false, result.pending)
        assertEquals(listOf("storen", "licht", "sauger"), rec.ran)
    }

    @Test
    fun `delays are stored, unknown devices and zero delays are dropped`() {
        val lamp = UUID.randomUUID()
        val scene = Scene(
            UUID.randomUUID(), "x", "night", listOf(SceneAction(lamp, DeviceCommand.SetOn(false))), listOf(ApplianceAction.Clean("sauger")),
            mapOf(lamp.toString() to 120, "sauger" to 0, "weg" to 30, "sauger2" to 99_999),
        )
        val (entity, actions) = scene.toEntities(0)
        assertEquals(mapOf(lamp.toString() to 120), SceneWithActions(entity, actions).toDomain().delays)
    }
}
