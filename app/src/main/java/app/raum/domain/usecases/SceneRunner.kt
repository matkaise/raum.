package app.raum.domain.usecases

import app.raum.i18n.Strings
import app.raum.R
import app.raum.diagnostics.EventLog
import app.raum.diagnostics.LogCategory
import app.raum.domain.models.Scene
import app.raum.matter.controller.CommandResult
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

data class SceneRunResult(
    val scene: Scene,
    val succeeded: Int,
    val failedDevices: List<String>,
    /** Hinweise zu Haushaltsgeräten, die übersprungen oder auf später verschoben wurden. */
    val notes: List<String> = emptyList(),
) {
    val isComplete: Boolean get() = failedDevices.isEmpty()
}

/**
 * Führt eine Szene aus (SCN-003). Aktionen pro Gerät laufen der Reihe nach
 * (Reihenfolge ist relevant, z. B. Farbe vor Helligkeit), Geräte untereinander parallel.
 * Haushaltsgeräte folgen danach (untereinander parallel): Licht und Rollläden sollen nicht auf die Cloud warten.
 * Ein nicht bereites Haushaltsgerät ist kein Fehler – es wird übersprungen (oder nachgeholt) und als Hinweis gemeldet.
 * Teilfehler werden gesammelt gemeldet (SCN-006).
 */
class SceneRunner(
    private val deviceService: DeviceService,
    private val messages: UiMessageBus,
    private val log: EventLog,
    private val strings: Strings,
    private val appliances: ApplianceGateway? = null,
) {
    /** @param notify false = keine Snackbar (z. B. aus Automationen); protokolliert wird immer. */
    suspend fun run(scene: Scene, notify: Boolean = true): SceneRunResult = coroutineScope {
        val byDevice = scene.actions.groupBy { it.deviceId }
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
        val applianceResults = scene.appliances.map { action ->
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
        val failed = all.filterNot { it.second }.map { it.first }
        val result = SceneRunResult(scene, all.size - failed.size, failed, notes.toList())
        notes.forEach { log.warning(LogCategory.SCENE, "${scene.name}: $it") }
        if (result.isComplete) {
            log.info(LogCategory.SCENE, strings.get(R.string.log_scene_done, scene.name, result.succeeded))
            if (notify) {
                val done = strings.get(R.string.msg_scene_done, scene.name)
                messages.info(if (notes.isEmpty()) done else (listOf(done) + notes).joinToString(" · "))
            }
        } else {
            log.error(LogCategory.SCENE, strings.get(R.string.log_scene_partial, scene.name, failed.joinToString()))
            if (notify) messages.error(strings.get(R.string.msg_scene_partial, scene.name, failed.size, failed.joinToString()))
        }
        result
    }
}
