package app.raum.appliances

import app.raum.R
import app.raum.diagnostics.EventLog
import app.raum.diagnostics.LogCategory
import app.raum.domain.models.ApplianceAction
import app.raum.domain.usecases.ApplianceGateway
import app.raum.domain.usecases.ApplianceOutcome
import app.raum.grohe.GroheService
import app.raum.homeconnect.HcAppliance
import app.raum.homeconnect.HcException
import app.raum.homeconnect.HcFailure
import app.raum.homeconnect.HcKeys
import app.raum.homeconnect.HcProgram
import app.raum.homeconnect.HcType
import app.raum.homeconnect.HomeConnectService
import app.raum.homeconnect.OperationState
import app.raum.homeconnect.labelRes
import app.raum.i18n.Strings
import app.raum.mova.MovaDevice
import app.raum.mova.MovaException
import app.raum.mova.MovaKind
import app.raum.mova.MovaMap
import app.raum.mova.MovaService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.time.Clock
import java.time.Duration
import java.time.LocalTime
import java.time.ZonedDateTime
import java.util.concurrent.ConcurrentHashMap

/** Art eines Haushaltsgeräts – bestimmt, was es in Szenen kann. */
enum class ApplianceKind { COFFEE, OVEN, DISHWASHER, WASHER, DRYER, WASHER_DRYER, FRIDGE, VACUUM, MOWER, WATER, OTHER;

    /** Programm mit Startzeit starten (Spülen, Waschen, Trocknen). */
    val startable: Boolean get() = this == DISHWASHER || this == WASHER || this == DRYER || this == WASHER_DRYER
    /** Zeit ist „fertig um“ statt „Start um“. */
    val finishTime: Boolean get() = this == WASHER || this == DRYER || this == WASHER_DRYER
    /** Nur ein-/ausschalten (Kaffeevollautomat, Backofen). */
    val powerOnly: Boolean get() = this == COFFEE || this == OVEN
    val robot: Boolean get() = this == VACUUM || this == MOWER
    /** In Szenen nutzbar – Kühlschrank und Wasserhahn nicht (nichts Sinnvolles bzw. nur mit Glas). */
    val sceneCapable: Boolean get() = startable || powerOnly || robot

    companion object {
        fun of(type: HcType): ApplianceKind = when (type) {
            HcType.COFFEE -> COFFEE
            HcType.OVEN -> OVEN
            HcType.DISHWASHER -> DISHWASHER
            HcType.WASHER -> WASHER
            HcType.DRYER -> DRYER
            HcType.WASHER_DRYER -> WASHER_DRYER
            HcType.FRIDGE -> FRIDGE
            HcType.OTHER -> OTHER
        }
    }
}

/** Ein Haushaltsgerät, wie es der Szeneneditor zeigt. */
data class SceneAppliance(
    val id: String,
    val name: String,
    val kind: ApplianceKind,
    val online: Boolean,
    /** Home Connect: Fernstart gerade erlaubt (null = MOVA/Grohe). */
    val remoteStart: Boolean? = null,
    val doorOpen: Boolean? = null,
    val running: Boolean = false,
    /** Home Connect: am Gerät gewähltes Programm (Schlüssel). */
    val selectedProgram: String? = null,
    /** Home Connect: Programme (Schlüssel → Name), sobald geladen. */
    val programs: List<Pair<String, String>> = emptyList(),
    /** MOVA: Karte mit Räumen bzw. Zonen, sobald geladen. */
    val map: MovaMap? = null,
)

/**
 * Haushaltsgeräte in Szenen: übersetzt [ApplianceAction]s in Befehle an [HomeConnectService] und [MovaService].
 * Nicht bereite Geräte sind kein Fehler – sie werden übersprungen oder (auf Wunsch) nachgeholt, sobald Fernstart,
 * Tür und Gerät es erlauben.
 */
class ApplianceBridge(
    private val hc: HomeConnectService,
    private val mova: MovaService,
    private val grohe: GroheService,
    private val scope: CoroutineScope,
    private val log: EventLog,
    private val strings: Strings,
    private val clock: Clock = Clock.systemDefaultZone(),
) : ApplianceGateway {

    /** Alle bekannten Haushaltsgeräte, auch die, die in Szenen nicht gehen (die Auswahl erklärt dann warum). */
    val appliances: Flow<List<SceneAppliance>> = combine(hc.state, mova.state, grohe.state) { h, m, g ->
        val hcList = if (!h.active) emptyList() else h.appliances.map { a ->
            SceneAppliance(
                id = a.haId, name = a.name, kind = ApplianceKind.of(a.type), online = a.connected,
                remoteStart = a.remoteStartAllowed, doorOpen = a.doorOpen, running = a.operation.active,
                selectedProgram = a.selectedProgram,
                programs = h.programs[a.haId].orEmpty().filter { it.name.isNotBlank() }.map { it.key to it.name },
            )
        }
        val movaList = if (!m.active) emptyList() else m.devices.map { d ->
            SceneAppliance(
                id = d.id, name = d.name, kind = if (d.kind == MovaKind.MOWER) ApplianceKind.MOWER else ApplianceKind.VACUUM,
                online = d.online, running = d.taskOpen, map = m.maps[d.id],
            )
        }
        val groheList = if (!g.active) emptyList() else g.devices.map { SceneAppliance(it.id, it.name, ApplianceKind.WATER, online = true) }
        hcList + movaList + groheList
    }

    /** Programmliste eines Home-Connect-Geräts laden (für die Auswahl im Editor). */
    suspend fun loadPrograms(id: String) {
        if (!id.startsWith(MovaDevice.PREFIX)) hc.ensurePrograms(id)
    }

    override fun name(applianceId: String): String? =
        if (applianceId.startsWith(MovaDevice.PREFIX)) mova.state.value.device(applianceId)?.name
        else hc.state.value.appliance(applianceId)?.name

    override suspend fun run(action: ApplianceAction): ApplianceOutcome =
        if (action.applianceId.startsWith(MovaDevice.PREFIX)) runMova(action) else runHc(action)

    // --- MOVA ---------------------------------------------------------------------------------

    private suspend fun runMova(action: ApplianceAction): ApplianceOutcome {
        val d = mova.state.value.device(action.applianceId) ?: return ApplianceOutcome.Skipped(strings.get(R.string.mova_fail_offline))
        if (!d.online) return ApplianceOutcome.Skipped(strings.get(R.string.mova_fail_offline))
        val result = when (action) {
            is ApplianceAction.Clean -> when {
                action.areas.isEmpty() -> mova.start(d.id)
                d.kind == MovaKind.MOWER -> mova.mowZones(d.id, action.areas)
                else -> mova.cleanRooms(d.id, action.areas)
            }
            is ApplianceAction.Dock -> mova.dock(d.id)
            is ApplianceAction.Stop -> mova.stop(d.id)
            else -> return ApplianceOutcome.Failed(strings.get(R.string.mova_fail))
        }
        return result.fold({ ApplianceOutcome.Done }, { e ->
            val me = e as? MovaException
            val text = strings.get(when (me?.kind) {
                MovaException.Kind.AUTH -> R.string.mova_fail_auth
                MovaException.Kind.OFFLINE -> R.string.mova_fail_offline
                else -> R.string.mova_fail
            })
            if (me?.kind == MovaException.Kind.OFFLINE) ApplianceOutcome.Skipped(text) else ApplianceOutcome.Failed(text)
        })
    }

    // --- Home Connect -------------------------------------------------------------------------

    private val catchUps = ConcurrentHashMap<String, Job>()

    private suspend fun runHc(action: ApplianceAction): ApplianceOutcome {
        val a = hc.state.value.appliance(action.applianceId)
        if (a == null || !a.connected) return notReady(action, HcFailure.OFFLINE)
        return when (action) {
            is ApplianceAction.Power -> {
                if (!action.on && !a.poweredOn) ApplianceOutcome.Done
                else hc.setPower(a.haId, action.on).toOutcome(action)
            }
            is ApplianceAction.Stop -> if (!a.operation.active) ApplianceOutcome.Done else hc.stop(a.haId).toOutcome(action)
            is ApplianceAction.Start -> start(a, action)
            else -> ApplianceOutcome.Failed(strings.get(R.string.hc_fail_rejected))
        }
    }

    private suspend fun start(a: HcAppliance, action: ApplianceAction.Start): ApplianceOutcome {
        if (a.operation.active) return ApplianceOutcome.Skipped(strings.get(R.string.scene_skip_running))
        val key = action.programKey ?: a.selectedProgram ?: return ApplianceOutcome.Skipped(strings.get(R.string.scene_skip_no_program))
        hc.ensurePrograms(a.haId)
        val program = hc.ensureDetail(a.haId, key)
        val options = timing(ApplianceKind.of(a.type), program, action.at, ZonedDateTime.now(clock))
        return hc.start(a.haId, key, options).toOutcome(action)
    }

    private fun Result<Unit>.toOutcome(action: ApplianceAction): ApplianceOutcome = fold({ ApplianceOutcome.Done }, { e ->
        val f = (e as? HcException)?.failure ?: HcFailure.NETWORK
        if (f in NOT_READY) notReady(action, f) else ApplianceOutcome.Failed(strings.get(f.labelRes))
    })

    private fun notReady(action: ApplianceAction, f: HcFailure): ApplianceOutcome {
        if (action is ApplianceAction.Start && action.catchUp) {
            catchUp(action)
            return ApplianceOutcome.Deferred
        }
        return ApplianceOutcome.Skipped(strings.get(f.labelRes))
    }

    /** Warten, bis das Gerät bereit ist (höchstens [ApplianceAction.CATCH_UP_HOURS] h), dann einmal starten. */
    private fun catchUp(action: ApplianceAction.Start) {
        val id = action.applianceId
        catchUps.remove(id)?.cancel()
        catchUps[id] = scope.launch {
            val ready = withTimeoutOrNull(Duration.ofHours(ApplianceAction.CATCH_UP_HOURS).toMillis()) {
                hc.state.first { s -> s.appliance(id)?.let(::readyForStart) == true }
            }
            val name = name(id)
            if (ready == null) {
                log.warning(LogCategory.SCENE, strings.get(R.string.scene_log_catch_up_expired, ApplianceAction.CATCH_UP_HOURS), name)
            } else when (val outcome = run(action.copy(catchUp = false))) {
                ApplianceOutcome.Done -> log.info(LogCategory.SCENE, strings.get(R.string.scene_log_caught_up), name)
                is ApplianceOutcome.Skipped -> log.warning(LogCategory.SCENE, outcome.reason, name)
                is ApplianceOutcome.Failed -> log.warning(LogCategory.SCENE, outcome.reason, name)
                ApplianceOutcome.Deferred -> Unit
            }
        }.also { job -> job.invokeOnCompletion { catchUps.remove(id, job) } }
    }

    companion object {
        /** Gerät ist (noch) nicht bereit – überspringen bzw. nachholen statt als Fehler melden. */
        private val NOT_READY = setOf(
            HcFailure.OFFLINE, HcFailure.REMOTE_START_OFF, HcFailure.LOCAL_CONTROL, HcFailure.NOT_READY,
            HcFailure.DOOR_OPEN, HcFailure.POWER_ON_TIMEOUT,
        )

        /** Start würde jetzt gehen (ein ausgeschaltetes Gerät schaltet der Start selbst ein). */
        fun readyForStart(a: HcAppliance): Boolean =
            a.connected && a.remoteStartAllowed && !a.localControl && a.doorOpen != true &&
                a.operation in setOf(OperationState.READY, OperationState.INACTIVE, OperationState.UNKNOWN)

        /**
         * Startzeit als Option: [at] („HH:mm“) ist beim Waschen/Trocknen das Ende („fertig um“), sonst der Beginn.
         * Liegt die Uhrzeit heute schon zurück oder ist sie zu nah (kürzer als das Programm bzw. unter einer Minute),
         * startet das Gerät sofort – also keine Option.
         */
        fun timing(kind: ApplianceKind, program: HcProgram?, at: String?, now: ZonedDateTime): Map<String, JsonPrimitive> {
            val time = at?.let { runCatching { LocalTime.parse(it) }.getOrNull() } ?: return emptyMap()
            val target = now.with(time).withSecond(0).withNano(0)
            if (!target.isAfter(now)) return emptyMap()
            val seconds = Duration.between(now, target).seconds
            return if (kind.finishTime) {
                val def = program?.option(HcKeys.FINISH_IN_RELATIVE) ?: return emptyMap()
                val min = maxOf(def.min ?: 0.0, def.default?.doubleOrNull ?: 0.0).toLong()
                if (seconds <= min + 59) emptyMap()
                else mapOf(def.key to (def.fit(JsonPrimitive(seconds)) ?: JsonPrimitive(seconds)))
            } else {
                val def = program?.option(HcKeys.START_IN_RELATIVE) ?: return emptyMap()
                val delay = seconds / 60 * 60
                if (delay < 60) emptyMap() else mapOf(def.key to (def.fit(JsonPrimitive(delay)) ?: JsonPrimitive(delay)))
            }
        }

        /** Was eine neu hinzugefügte Karte zunächst tut. */
        fun defaultAction(a: SceneAppliance): ApplianceAction? = when {
            a.kind.powerOnly -> ApplianceAction.Power(a.id, on = false)
            a.kind.startable -> ApplianceAction.Start(a.id)
            a.kind.robot -> ApplianceAction.Clean(a.id)
            else -> null
        }
    }
}
