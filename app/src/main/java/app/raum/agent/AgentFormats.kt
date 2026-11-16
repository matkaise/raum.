package app.raum.agent

import app.raum.domain.models.AutomationAction
import app.raum.domain.models.Condition
import app.raum.domain.models.Device
import app.raum.domain.models.RgbColor
import app.raum.domain.models.ThermostatMode
import app.raum.domain.models.Trigger
import app.raum.domain.models.UuidSerializer
import app.raum.domain.usecases.DeviceTarget
import app.raum.domain.usecases.SceneTargets
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * Was der Agent schickt und liest. Geräte werden über Zielzustände beschrieben (wie im Szeneneditor), nicht über
 * Matter-Befehle; Trigger und Bedingungen nutzen das Speicherformat der Abläufe.
 */
@Serializable
sealed interface AgentTarget {
    @Serializable @SerialName("light")
    data class Light(
        val on: Boolean,
        val brightnessPercent: Int? = null,
        val colorTemperatureKelvin: Int? = null,
        val color: RgbColor? = null,
    ) : AgentTarget

    @Serializable @SerialName("switch")
    data class Switch(val on: Boolean) : AgentTarget

    @Serializable @SerialName("thermostat")
    data class Thermostat(val targetCelsius: Double, val mode: ThermostatMode? = null) : AgentTarget

    @Serializable @SerialName("cover")
    data class Cover(val openPercent: Int, val tiltOpenPercent: Int? = null) : AgentTarget

    fun toDeviceTarget(): DeviceTarget = when (this) {
        is Light -> DeviceTarget.Light(on, brightnessPercent, colorTemperatureKelvin, color)
        is Switch -> DeviceTarget.Switch(on)
        is Thermostat -> DeviceTarget.Thermostat(targetCelsius, mode)
        is Cover -> DeviceTarget.Cover(openPercent, tiltOpenPercent)
    }

    companion object {
        fun from(t: DeviceTarget): AgentTarget = when (t) {
            is DeviceTarget.Light -> Light(t.on, t.brightnessPercent, t.colorTemperatureKelvin, t.color)
            is DeviceTarget.Switch -> Switch(t.on)
            is DeviceTarget.Thermostat -> Thermostat(t.targetCelsius, t.mode)
            is DeviceTarget.Cover -> Cover(t.openPercent, t.tiltOpenPercent)
        }
    }
}

@Serializable
data class AgentSceneDevice(
    @Serializable(with = UuidSerializer::class) val deviceId: UUID,
    val target: AgentTarget,
)

@Serializable
data class AgentSceneInput(
    @Serializable(with = UuidSerializer::class) val id: UUID? = null,
    val name: String,
    val icon: String? = null,
    val devices: List<AgentSceneDevice>,
)

@Serializable
sealed interface AgentAction {
    @Serializable @SerialName("control_device")
    data class ControlDevice(@Serializable(with = UuidSerializer::class) val deviceId: UUID, val target: AgentTarget) : AgentAction

    @Serializable @SerialName("run_scene")
    data class RunScene(@Serializable(with = UuidSerializer::class) val sceneId: UUID) : AgentAction

    @Serializable @SerialName("delay")
    data class Delay(val seconds: Int) : AgentAction

    @Serializable @SerialName("notify")
    data class Notify(val message: String) : AgentAction

    companion object {
        /** Gespeicherte Aktion → Agentenformat; null, wenn die Befehle keinen Zielzustand ergeben. */
        fun from(a: AutomationAction, device: (UUID) -> Device?): AgentAction? = when (a) {
            is AutomationAction.ControlDevice -> SceneTargets.fromCommands(a.commands, device(a.deviceId))
                ?.let { ControlDevice(a.deviceId, AgentTarget.from(it)) }
            is AutomationAction.RunScene -> RunScene(a.sceneId)
            is AutomationAction.Delay -> Delay(a.seconds)
            is AutomationAction.Notify -> Notify(a.message)
        }
    }
}

@Serializable
data class AgentAutomationInput(
    @Serializable(with = UuidSerializer::class) val id: UUID? = null,
    val name: String,
    val triggers: List<Trigger>,
    val conditions: List<Condition> = emptyList(),
    val actions: List<AgentAction>,
)

@Serializable
data class AgentDeleteInput(
    /** "scene" oder "automation" */
    val kind: String,
    @Serializable(with = UuidSerializer::class) val id: UUID,
)

object AgentJson {
    /** Streng: Tippfehler in Feldnamen sollen als Fehler zum Agenten zurück, nicht still verschwinden. */
    val strict = Json { ignoreUnknownKeys = false; encodeDefaults = false; explicitNulls = false }
    val lenient = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }
}
