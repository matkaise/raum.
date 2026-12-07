package app.raum.agent

import app.raum.automation.conditions.DeviceReadings
import app.raum.domain.models.Automation
import app.raum.domain.models.AutomationAction
import app.raum.domain.models.AutomationLimits
import app.raum.domain.models.Condition
import app.raum.domain.models.CoverCapability
import app.raum.domain.models.Device
import app.raum.domain.models.DeviceCommand
import app.raum.domain.models.LightCapability
import app.raum.domain.models.Scene
import app.raum.domain.models.SceneAction
import app.raum.domain.models.SunEvent
import app.raum.domain.models.SwitchCapability
import app.raum.domain.models.ThermostatCapability
import app.raum.domain.models.ThermostatMode
import app.raum.domain.models.Trigger
import app.raum.domain.models.find
import app.raum.domain.usecases.SceneTargets
import java.util.UUID

/** Ergebnis einer Prüfung: entweder ein fertiges Objekt oder Fehler in Worten für den Agenten. */
sealed interface Checked<out T> {
    data class Ok<T>(val value: T) : Checked<T>
    data class Invalid(val errors: List<String>) : Checked<Nothing>
}

/** Hinweise, die am Panel hervorgehoben werden – kein Grund zur Ablehnung, aber zum genauen Hinsehen. */
enum class ProposalWarning {
    /** Der Ablauf schaltet ein Gerät, auf das er selbst reagiert – kann sich immer wieder auslösen. */
    LOOP,
    /** Heizung/Klima wird ausgeschaltet oder der Modus gewechselt. */
    CLIMATE,
    /** Rollläden öffnen nachts. */
    COVERS_AT_NIGHT,
    /** Die Szene wird von aktiven Abläufen benutzt – die Änderung wirkt sofort dort mit. */
    USED_BY_AUTOMATIONS,
    /** Löscht etwas. */
    DELETES,
}

/**
 * Prüft Vorschläge so streng wie die Editoren und etwas strenger: Geräte müssen existieren und den Zielzustand
 * können, Werte müssen im Bereich des Geräts liegen. Fehlertexte sind englisch und konkret, damit der Agent nachbessert.
 */
object ProposalValidator {
    const val MAX_NAME = 40
    const val MAX_SCENE_DEVICES = 50
    const val MAX_TRIGGERS = 10
    const val MAX_CONDITIONS = 10
    const val MAX_ACTIONS = 50
    const val MAX_NOTIFY = 200
    const val MAX_SUN_OFFSET = 240
    const val DEFAULT_SCENE_ICON = "power"

    fun scene(input: AgentSceneInput, home: HomeSnapshot, icons: Set<String>): Checked<Scene> {
        val errors = mutableListOf<String>()
        val existing = input.id?.let { id -> home.scene(id) ?: run { errors += "Scene ${input.id} does not exist (omit id to create a new scene)"; null } }
        val name = checkName(input.name, errors)
        val icon = input.icon?.let { if (it in icons) it else { errors += "Unknown icon '$it'. Allowed: ${icons.joinToString()}"; null } }
        if (input.devices.isEmpty()) errors += "A scene needs at least one device"
        if (input.devices.size > MAX_SCENE_DEVICES) errors += "At most $MAX_SCENE_DEVICES devices per scene"
        input.devices.groupBy { it.deviceId }.filter { it.value.size > 1 }.keys.forEach { errors += "Device $it is listed more than once" }
        val actions = input.devices.flatMap { d ->
            val device = home.device(d.deviceId)
            if (device == null) { errors += unknownDevice(d.deviceId); emptyList() }
            else {
                val e = checkTarget(device, d.target)
                errors += e
                if (e.isEmpty()) SceneTargets.toCommands(d.target.toDeviceTarget()).map { SceneAction(device.id, it) } else emptyList()
            }
        }
        if (errors.isNotEmpty()) return Checked.Invalid(errors)
        // Haushaltsgeräte und Verzögerungen kann der Agent nicht setzen – beim Ändern bleiben die vorhandenen erhalten
        val scene = Scene(existing?.id ?: UUID.randomUUID(), name, icon ?: existing?.icon ?: DEFAULT_SCENE_ICON, actions, existing?.appliances.orEmpty(), existing?.delays.orEmpty())
        return Checked.Ok(scene.copy(delays = scene.cleanDelays()))
    }

    fun automation(input: AgentAutomationInput, home: HomeSnapshot): Checked<Automation> {
        val errors = mutableListOf<String>()
        val existing = input.id?.let { id -> home.automation(id) ?: run { errors += "Automation ${input.id} does not exist (omit id to create a new one)"; null } }
        val name = checkName(input.name, errors)
        if (input.triggers.isEmpty()) errors += "An automation needs at least one trigger"
        if (input.triggers.size > MAX_TRIGGERS) errors += "At most $MAX_TRIGGERS triggers"
        if (input.conditions.size > MAX_CONDITIONS) errors += "At most $MAX_CONDITIONS conditions"
        if (input.actions.isEmpty()) errors += "An automation needs at least one action"
        if (input.actions.size > MAX_ACTIONS) errors += "At most $MAX_ACTIONS actions"
        input.triggers.forEachIndexed { i, t -> checkTrigger(t, home)?.let { errors += "triggers[$i]: $it" } }
        input.conditions.forEachIndexed { i, c -> checkCondition(c, home)?.let { errors += "conditions[$i]: $it" } }
        val actions = input.actions.mapIndexedNotNull { i, a ->
            when (a) {
                is AgentAction.ControlDevice -> {
                    val device = home.device(a.deviceId)
                    when {
                        device == null -> { errors += "actions[$i]: ${unknownDevice(a.deviceId)}"; null }
                        else -> {
                            val e = checkTarget(device, a.target)
                            e.forEach { errors += "actions[$i]: $it" }
                            if (e.isEmpty()) AutomationAction.ControlDevice(device.id, SceneTargets.toCommands(a.target.toDeviceTarget())) else null
                        }
                    }
                }
                is AgentAction.RunScene ->
                    if (home.scene(a.sceneId) == null) { errors += "actions[$i]: scene ${a.sceneId} does not exist (use list_scenes)"; null }
                    else AutomationAction.RunScene(a.sceneId)
                is AgentAction.Delay ->
                    if (a.seconds !in 1..AutomationLimits.MAX_DELAY_SECONDS) { errors += "actions[$i]: delay must be 1..${AutomationLimits.MAX_DELAY_SECONDS} seconds"; null }
                    else AutomationAction.Delay(a.seconds)
                is AgentAction.Notify -> {
                    val m = a.message.trim()
                    if (m.isEmpty() || m.length > MAX_NOTIFY) { errors += "actions[$i]: message must be 1..$MAX_NOTIFY characters"; null }
                    else AutomationAction.Notify(m)
                }
            }
        }
        if (errors.isNotEmpty()) return Checked.Invalid(errors)
        // Neu: aktiv, sobald am Panel bestätigt. Änderung: der bisherige Ein/Aus-Zustand bleibt.
        return Checked.Ok(Automation(existing?.id ?: UUID.randomUUID(), name, existing?.enabled ?: true, input.triggers, input.conditions, actions))
    }

    private fun checkName(raw: String, errors: MutableList<String>): String {
        val n = raw.trim()
        if (n.isEmpty()) errors += "name must not be empty"
        if (n.length > MAX_NAME) errors += "name must be at most $MAX_NAME characters"
        return n
    }

    private fun unknownDevice(id: UUID) = "device $id does not exist (use list_devices)"

    /** Fehler, wenn das Gerät den Zielzustand nicht kann; leer = passt. */
    fun checkTarget(device: Device, target: AgentTarget): List<String> {
        val caps = device.capabilities
        val name = "'${device.displayName}' (${device.id})"
        val expected = targetType(device)
        val wrongType = "$name does not accept type '${typeName(target)}'" + (expected?.let { " – use type '$it'" } ?: " – it cannot be controlled")
        val e = mutableListOf<String>()
        when (target) {
            is AgentTarget.Light -> {
                val l = caps.find<LightCapability>() ?: return listOf(wrongType)
                target.brightnessPercent?.let {
                    if (!l.isDimmable) e += "$name is not dimmable – omit brightnessPercent"
                    else if (it !in 1..100) e += "brightnessPercent must be 1..100 (use on=false to switch off)"
                }
                target.colorTemperatureKelvin?.let { k ->
                    if (!l.supportsColorTemperature) e += "$name has no color temperature – omit colorTemperatureKelvin"
                    else l.colorTemperatureRange?.let { r -> if (k !in r) e += "colorTemperatureKelvin for $name must be ${r.first}..${r.last}" }
                    if (k !in 1000..10000) e += "colorTemperatureKelvin must be 1000..10000"
                }
                target.color?.let { c ->
                    if (!l.supportsColor) e += "$name has no color – omit color"
                    if (listOf(c.red, c.green, c.blue).any { it !in 0..255 }) e += "color components must be 0..255"
                }
                if (target.color != null && target.colorTemperatureKelvin != null) e += "use either color or colorTemperatureKelvin, not both"
            }
            is AgentTarget.Switch ->
                if (caps.find<SwitchCapability>() == null || caps.find<LightCapability>() != null) return listOf(wrongType)
            is AgentTarget.Thermostat -> {
                val t = caps.find<ThermostatCapability>() ?: return listOf(wrongType)
                if (!target.targetCelsius.isFinite() || target.targetCelsius < t.minTargetCelsius || target.targetCelsius > t.maxTargetCelsius) {
                    e += "targetCelsius for $name must be ${t.minTargetCelsius}..${t.maxTargetCelsius}"
                }
                target.mode?.let { if (it !in t.supportedModes) e += "$name supports modes ${t.supportedModes.joinToString()} only" }
            }
            is AgentTarget.Cover -> {
                val c = caps.find<CoverCapability>() ?: return listOf(wrongType)
                if (target.openPercent !in 0..100) e += "openPercent must be 0..100"
                target.tiltOpenPercent?.let {
                    if (!c.hasTilt) e += "$name has no tiltable slats – omit tiltOpenPercent"
                    else if (it !in 0..100) e += "tiltOpenPercent must be 0..100"
                }
            }
        }
        return e
    }

    /** Typ des Zielzustands, den das Gerät versteht; null = nicht steuerbar (z. B. Sensor). */
    fun targetType(device: Device): String? = SceneTargets.defaultFor(device)?.let { typeName(AgentTarget.from(it)) }

    private fun typeName(t: AgentTarget) = when (t) {
        is AgentTarget.Light -> "light"; is AgentTarget.Switch -> "switch"
        is AgentTarget.Thermostat -> "thermostat"; is AgentTarget.Cover -> "cover"
    }

    private fun checkWeekdays(w: Set<Int>): String? = if (w.any { it !in 1..7 }) "weekdays must be 1 (Monday) .. 7 (Sunday)" else null
    private fun checkMinute(m: Int, field: String): String? = if (m !in 0..1439) "$field must be 0..1439 (minutes after midnight)" else null

    private fun checkTrigger(t: Trigger, home: HomeSnapshot): String? = when (t) {
        is Trigger.TimeOfDay -> checkMinute(t.minuteOfDay, "minuteOfDay") ?: checkWeekdays(t.weekdays)
        is Trigger.Sun -> when {
            !home.hasLocation -> "sun triggers need a location – the panel has none set; use a time trigger instead"
            t.offsetMinutes !in -MAX_SUN_OFFSET..MAX_SUN_OFFSET -> "offsetMinutes must be -$MAX_SUN_OFFSET..$MAX_SUN_OFFSET"
            else -> checkWeekdays(t.weekdays)
        }
        is Trigger.DeviceStateChanged -> withDevice(home, t.deviceId) { d ->
            if (!DeviceReadings.supports(d, t.property)) "'${d.displayName}' has no property ${t.property}" else null
        }
        is Trigger.SensorThreshold -> withDevice(home, t.deviceId) { d ->
            when {
                !DeviceReadings.supports(d, t.metric) -> "'${d.displayName}' does not measure ${t.metric}"
                !t.threshold.isFinite() -> "threshold must be a number"
                else -> null
            }
        }
        is Trigger.Connectivity -> if (home.device(t.deviceId) == null) unknownDevice(t.deviceId) else null
        Trigger.SystemStart -> null
    }

    private fun checkCondition(c: Condition, home: HomeSnapshot): String? = when (c) {
        is Condition.TimeWindow -> checkMinute(c.fromMinute, "fromMinute") ?: checkMinute(c.toMinute, "toMinute")
            ?: if (c.fromMinute == c.toMinute) "fromMinute and toMinute must differ" else null
        is Condition.OnWeekdays -> if (c.weekdays.isEmpty()) "weekdays must not be empty" else checkWeekdays(c.weekdays)
        is Condition.DeviceStateIs -> withDevice(home, c.deviceId) { d ->
            if (!DeviceReadings.supports(d, c.property)) "'${d.displayName}' has no property ${c.property}" else null
        }
        is Condition.SensorValue -> withDevice(home, c.deviceId) { d ->
            when {
                !DeviceReadings.supports(d, c.metric) -> "'${d.displayName}' does not measure ${c.metric}"
                !c.threshold.isFinite() -> "threshold must be a number"
                else -> null
            }
        }
    }

    /** Fehler für ein unbekanntes Gerät, sonst das Ergebnis von [check] (null = in Ordnung). */
    private inline fun withDevice(home: HomeSnapshot, id: UUID, check: (Device) -> String?): String? =
        home.device(id)?.let(check) ?: if (home.device(id) == null) unknownDevice(id) else null

    /** Verweise eines gespeicherten Vorschlags gegen den aktuellen Stand – Geräte/Szenen können inzwischen weg sein. */
    fun missingReferences(p: Proposal, home: HomeSnapshot): Boolean {
        p.scene?.let { s -> return s.actions.any { home.device(it.deviceId) == null } }
        p.automation?.let { a ->
            val devices = a.triggers.mapNotNull { t ->
                when (t) {
                    is Trigger.DeviceStateChanged -> t.deviceId; is Trigger.SensorThreshold -> t.deviceId
                    is Trigger.Connectivity -> t.deviceId; else -> null
                }
            } + a.conditions.mapNotNull { c ->
                when (c) { is Condition.DeviceStateIs -> c.deviceId; is Condition.SensorValue -> c.deviceId; else -> null }
            } + a.actions.mapNotNull { (it as? AutomationAction.ControlDevice)?.deviceId }
            val scenes = a.actions.mapNotNull { (it as? AutomationAction.RunScene)?.sceneId }
            return devices.any { home.device(it) == null } || scenes.any { home.scene(it) == null }
        }
        return false
    }

    fun warnings(p: Proposal, home: HomeSnapshot): List<ProposalWarning> = buildList {
        if (p.isDelete) add(ProposalWarning.DELETES)
        val usedBy = home.automations.any { a -> a.enabled && a.actions.any { it is AutomationAction.RunScene && it.sceneId == p.targetId } }
        if (p.isScene && p.isUpdate && usedBy) add(ProposalWarning.USED_BY_AUTOMATIONS)
        val commands: List<Pair<UUID, DeviceCommand>> = p.scene?.actions?.map { it.deviceId to it.command }
            ?: p.automation?.actions?.flatMap { a -> commandsOf(a, home) }.orEmpty()
        if (commands.any { (_, c) -> c is DeviceCommand.SetThermostatMode || (c is DeviceCommand.SetTargetTemperature && c.mode == ThermostatMode.OFF) }) {
            add(ProposalWarning.CLIMATE)
        }
        p.automation?.let { a ->
            val watched = a.triggers.mapNotNull { t ->
                when (t) { is Trigger.DeviceStateChanged -> t.deviceId; is Trigger.SensorThreshold -> t.deviceId; else -> null }
            }.toSet()
            if (commands.any { it.first in watched }) add(ProposalWarning.LOOP)
            val opensCovers = commands.any { (_, c) -> c == DeviceCommand.OpenCover || (c is DeviceCommand.SetCoverPosition && c.openPercent > 0) }
            val atNight = a.triggers.any { t ->
                (t is Trigger.TimeOfDay && (t.minuteOfDay < NIGHT_END || t.minuteOfDay >= NIGHT_START)) ||
                    (t is Trigger.Sun && t.event == SunEvent.SUNSET && t.offsetMinutes >= 0)
            }
            if (opensCovers && atNight) add(ProposalWarning.COVERS_AT_NIGHT)
        }
    }

    /** Befehle einer Aktion – bei „Szene ausführen“ die der Szene. */
    private fun commandsOf(a: AutomationAction, home: HomeSnapshot): List<Pair<UUID, DeviceCommand>> = when (a) {
        is AutomationAction.ControlDevice -> a.commands.map { a.deviceId to it }
        is AutomationAction.RunScene -> home.scene(a.sceneId)?.actions?.map { it.deviceId to it.command }.orEmpty()
        else -> emptyList()
    }

    private const val NIGHT_START = 22 * 60
    private const val NIGHT_END = 6 * 60
}
