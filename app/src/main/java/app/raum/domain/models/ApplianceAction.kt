package app.raum.domain.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Aktion eines Haushaltsgeräts in einer Szene: Home Connect (Kaffeevollautomat, Backofen, Geschirrspüler,
 * Waschmaschine, Trockner) oder MOVA (Saug- und Mähroboter). Anders als [DeviceCommand] kein Matter-Befehl, sondern
 * ein Auftrag an den jeweiligen Cloud-Dienst; das Gerät wird über seine Kennung angesprochen
 * (Home Connect: haId, MOVA: „mova:…“).
 *
 * Serialisierbar, weil Szenen sie speichern und sichern. Die [SerialName]s sind Teil des Speicherformats.
 */
@Serializable
sealed interface ApplianceAction {
    val applianceId: String

    /**
     * Programm starten. [programKey] null = das am Gerät gewählte Programm (Waschmaschine: Wäsche liegt drin, das
     * Programm wählt man am Gerät). [at] „HH:mm“: Waschen/Trocknen fertig um, sonst Start um; ist die Uhrzeit beim
     * Ausführen schon vorbei oder zu nah, startet das Gerät sofort.
     */
    @Serializable @SerialName("start")
    data class Start(
        override val applianceId: String,
        val programKey: String? = null,
        val at: String? = null,
        /** Nicht bereit (Fernstart aus, Tür offen …): nachholen, sobald es geht (bis [CATCH_UP_HOURS] h), statt überspringen. */
        val catchUp: Boolean = false,
    ) : ApplianceAction

    /** Laufendes Programm abbrechen. */
    @Serializable @SerialName("stop")
    data class Stop(override val applianceId: String) : ApplianceAction

    /** Ein- oder ausschalten (Kaffeevollautomat spült dabei). */
    @Serializable @SerialName("power")
    data class Power(override val applianceId: String, val on: Boolean) : ApplianceAction

    /** Roboter: Räume (Sauger) bzw. Zonen (Mäher) reinigen; leer = alles. */
    @Serializable @SerialName("clean")
    data class Clean(override val applianceId: String, val areas: List<Int> = emptyList()) : ApplianceAction

    /** Roboter: zurück zur Station. */
    @Serializable @SerialName("dock")
    data class Dock(override val applianceId: String) : ApplianceAction

    companion object {
        const val CATCH_UP_HOURS = 2L
    }
}
