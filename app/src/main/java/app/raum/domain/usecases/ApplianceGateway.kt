package app.raum.domain.usecases

import app.raum.domain.models.ApplianceAction

/**
 * Haushaltsgeräte für Szenen (Home Connect, MOVA). Die Domäne kennt nur diese Schnittstelle; umgesetzt wird sie
 * neben den Cloud-Diensten ([app.raum.appliances.ApplianceBridge]).
 */
interface ApplianceGateway {
    /** Anzeigename; null, wenn das Gerät gerade unbekannt ist (Dienst aus, abgemeldet, entfernt). */
    fun name(applianceId: String): String?

    suspend fun run(action: ApplianceAction): ApplianceOutcome
}

/** Ergebnis einer Haushaltsaktion in einer Szene. */
sealed interface ApplianceOutcome {
    data object Done : ApplianceOutcome

    /** Gerät nicht bereit (Fernstart aus, Tür offen, läuft schon …) – Szene gilt trotzdem als ausgeführt. */
    data class Skipped(val reason: String) : ApplianceOutcome

    /** Nicht bereit, wird nachgeholt, sobald es geht ([ApplianceAction.Start.catchUp]). */
    data object Deferred : ApplianceOutcome

    data class Failed(val reason: String) : ApplianceOutcome
}
