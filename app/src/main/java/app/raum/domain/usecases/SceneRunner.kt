package app.raum.domain.usecases

import app.raum.i18n.Strings
import app.raum.R
import app.raum.diagnostics.EventLog
import app.raum.diagnostics.LogCategory
import app.raum.domain.models.ApplianceAction
import app.raum.domain.models.Scene
import app.raum.matter.controller.CommandResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Clock
import java.time.Instant
import java.util.UUID

data class SceneRunResult(
    val scene: Scene,
    val succeeded: Int,
    val failedDevices: List<String>,
    /** Hinweise zu Haushaltsgeräten, die übersprungen oder auf später verschoben wurden. */
    val notes: List<String> = emptyList(),
    /** Verzögerte Schritte laufen noch im Hintergrund – das Ergebnis gilt nur für die sofortigen. */
    val pending: Boolean = false,
) {
    val isComplete: Boolean get() = failedDevices.isEmpty()
}

/** Ein Schritt der Szene: alle Geräte mit derselben Verzögerung. */
data class SceneStep(
    val delaySeconds: Int,
    val deviceIds: List<UUID>,
    val appliances: List<ApplianceAction>,
    val done: Boolean = false,
)

/** Szene mit noch ausstehenden, verzögerten Schritten. */
data class PendingScene(
    val sceneId: UUID,
    val name: String,
    val icon: String,
    val startedAt: Instant,
    val steps: List<SceneStep>,
) {
    val next: SceneStep? get() = steps.firstOrNull { !it.done }
    fun dueAt(step: SceneStep): Instant = startedAt.plusSeconds(step.delaySeconds.toLong())
    val endsAt: Instant get() = startedAt.plusSeconds((steps.maxOfOrNull { it.delaySeconds } ?: 0).toLong())
}

/**
 * Führt eine Szene aus (SCN-003). Aktionen pro Gerät laufen der Reihe nach
 * (Reihenfolge ist relevant, z. B. Farbe vor Helligkeit), Geräte untereinander parallel.
 * Haushaltsgeräte folgen danach (untereinander parallel): Licht und Rollläden sollen nicht auf die Cloud warten.
 * Ein nicht bereites Haushaltsgerät ist kein Fehler – es wird übersprungen (oder nachgeholt) und als Hinweis gemeldet.
 * Teilfehler werden gesammelt gemeldet (SCN-006).
 *
 * Verzögerte Geräte ([Scene.delays]) laufen in Schritten nach dem Start. [run] kehrt nach den sofortigen zurück; der
 * Rest läuft in [scope] weiter (auch wenn das Panel schläft oder die Seite wechselt), steht in [pending] und lässt
 * sich abbrechen ([cancel]) oder vorziehen ([runNow]). Ohne [scope] (Tests) wartet [run] selbst bis zum Ende.
 */
class SceneRunner(
    private val deviceService: DeviceService,
    private val messages: UiMessageBus,
    private val log: EventLog,
    private val strings: Strings,
    private val appliances: ApplianceGateway? = null,
    private val scope: CoroutineScope? = null,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val _pending = MutableStateFlow<Map<UUID, PendingScene>>(emptyMap())
    val pending: StateFlow<Map<UUID, PendingScene>> = _pending.asStateFlow()

    private val jobs = mutableMapOf<UUID, Job>()
    private val skipWait = mutableMapOf<UUID, MutableStateFlow<Boolean>>()

    /** Ergebnisse über alle Schritte eines Laufs. */
    private class Tally {
        var succeeded = 0
        val failed = mutableListOf<String>()
        val notes = mutableListOf<String>()
    }

    /** @param notify false = keine Snackbar (z. B. aus Automationen); protokolliert wird immer. */
    suspend fun run(scene: Scene, notify: Boolean = true): SceneRunResult {
        cancelJob(scene.id)
        val all = steps(scene)
        val now = all.filter { it.delaySeconds == 0 }
        val later = all.filter { it.delaySeconds > 0 }
        val tally = Tally()
        now.forEach { execute(scene, it, tally) }
        if (later.isEmpty()) return finish(scene, tally, notify)

        val s = scope
        if (s == null) {
            var elapsed = 0
            for (step in later) {
                delay((step.delaySeconds - elapsed) * 1000L)
                elapsed = step.delaySeconds
                execute(scene, step, tally)
            }
            return finish(scene, tally, notify)
        }

        val skip = MutableStateFlow(false)
        val run = PendingScene(scene.id, scene.name, scene.icon, clock.instant(), now.map { it.copy(done = true) } + later)
        _pending.update { it + (scene.id to run) }
        log.info(LogCategory.SCENE, strings.get(R.string.log_scene_started_pending, scene.name, later.last().delaySeconds))
        if (notify) messages.info(strings.get(R.string.msg_scene_started_pending, scene.name))
        val job = s.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            var elapsed = 0
            try {
                for (step in later) {
                    withTimeoutOrNull((step.delaySeconds - elapsed) * 1000L) { skip.first { it } }
                    elapsed = step.delaySeconds
                    execute(scene, step, tally)
                    _pending.update { m ->
                        val p = m[scene.id] ?: return@update m
                        m + (scene.id to p.copy(steps = p.steps.map { if (it.delaySeconds == step.delaySeconds) it.copy(done = true) else it }))
                    }
                }
                finish(scene, tally, notify)
            } finally {
                synchronized(jobs) {
                    if (jobs[scene.id] === coroutineContext[Job]) { jobs.remove(scene.id); skipWait.remove(scene.id); _pending.update { it - scene.id } }
                }
            }
        }
        synchronized(jobs) { jobs[scene.id] = job; skipWait[scene.id] = skip }
        job.start()
        return SceneRunResult(scene, tally.succeeded, tally.failed.toList(), tally.notes.toList(), pending = true)
    }

    /** Ausstehende Schritte verwerfen – erledigte bleiben, wie sie sind. */
    fun cancel(sceneId: UUID, notify: Boolean = true) {
        val p = _pending.value[sceneId] ?: return
        cancelJob(sceneId)
        val open = p.steps.filterNot { it.done }.sumOf { it.deviceIds.size + it.appliances.size }
        log.info(LogCategory.SCENE, strings.get(R.string.log_scene_cancelled, p.name, open))
        if (notify) messages.info(strings.get(R.string.msg_scene_cancelled, p.name))
    }

    /** Nicht mehr warten: alle ausstehenden Schritte sofort ausführen. */
    fun runNow(sceneId: UUID) {
        synchronized(jobs) { skipWait[sceneId] }?.value = true
    }

    private fun cancelJob(sceneId: UUID) {
        val job = synchronized(jobs) {
            skipWait.remove(sceneId)
            jobs.remove(sceneId)
        }
        job?.cancel()
        _pending.update { it - sceneId }
    }

    /** Ein Schritt: Geräte parallel, danach Haushaltsgeräte parallel. */
    private suspend fun execute(scene: Scene, step: SceneStep, tally: Tally) = coroutineScope {
        val byDevice = scene.actions.filter { it.deviceId in step.deviceIds }.groupBy { it.deviceId }
        val results = byDevice.map { (deviceId, actions) ->
            async {
                val name = deviceService.device(deviceId)?.displayName ?: strings.get(R.string.device_unknown)
                var ok = true
                for (action in actions) {
                    val device = deviceService.device(deviceId)
                    val result = if (device == null) null else deviceService.send(device, action.command, notify = false)
                    if (result !is CommandResult.Success) { ok = false; break }
                }
                name to ok
            }
        }.awaitAll()

        val notes = mutableListOf<String>()
        val applianceResults = step.appliances.map { action ->
            async {
                val name = appliances?.name(action.applianceId) ?: strings.get(R.string.device_unknown)
                val outcome = appliances?.run(action) ?: ApplianceOutcome.Failed(strings.get(R.string.scene_appliance_unavailable))
                when (outcome) {
                    ApplianceOutcome.Done -> name to true
                    is ApplianceOutcome.Skipped -> { synchronized(notes) { notes += strings.get(R.string.scene_note_skipped, name, outcome.reason) }; name to true }
                    ApplianceOutcome.Deferred -> { synchronized(notes) { notes += strings.get(R.string.scene_note_deferred, name) }; name to true }
                    is ApplianceOutcome.Failed -> {
                        log.warning(LogCategory.SCENE, strings.get(R.string.scene_note_failed, name, outcome.reason))
                        name to false
                    }
                }
            }
        }.awaitAll()

        val all = results + applianceResults
        synchronized(tally) {
            tally.succeeded += all.count { it.second }
            tally.failed += all.filterNot { it.second }.map { it.first }
            tally.notes += notes
        }
    }

    private fun finish(scene: Scene, tally: Tally, notify: Boolean): SceneRunResult {
        val result = SceneRunResult(scene, tally.succeeded, tally.failed.toList(), tally.notes.toList())
        result.notes.forEach { log.warning(LogCategory.SCENE, "${scene.name}: $it") }
        if (result.isComplete) {
            log.info(LogCategory.SCENE, strings.get(R.string.log_scene_done, scene.name, result.succeeded))
            if (notify) {
                val done = strings.get(R.string.msg_scene_done, scene.name)
                messages.info(if (result.notes.isEmpty()) done else (listOf(done) + result.notes).joinToString(" · "))
            }
        } else {
            val failed = result.failedDevices
            log.error(LogCategory.SCENE, strings.get(R.string.log_scene_partial, scene.name, failed.joinToString()))
            if (notify) messages.error(strings.get(R.string.msg_scene_partial, scene.name, failed.size, failed.joinToString()))
        }
        return result
    }

    companion object {
        /** Geräte und Haushaltsgeräte nach Verzögerung gruppiert, früheste zuerst; Reihenfolge innerhalb bleibt. */
        fun steps(scene: Scene): List<SceneStep> {
            val devices = scene.actions.map { it.deviceId }.distinct()
            val delays = (devices.map { scene.delayOf(it).coerceIn(0, Scene.MAX_DELAY_SECONDS) } +
                scene.appliances.map { scene.delayOf(it).coerceIn(0, Scene.MAX_DELAY_SECONDS) }).distinct().sorted()
            return delays.map { d ->
                SceneStep(
                    d,
                    devices.filter { scene.delayOf(it).coerceIn(0, Scene.MAX_DELAY_SECONDS) == d },
                    scene.appliances.filter { scene.delayOf(it).coerceIn(0, Scene.MAX_DELAY_SECONDS) == d },
                )
            }.ifEmpty { listOf(SceneStep(0, emptyList(), emptyList())) }
        }
    }
}
