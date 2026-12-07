package app.raum.data.database

import androidx.room.ColumnInfo
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation

// UUIDs werden als Text, Matter-Node-IDs (ULong) als Long (gleiche Bitbreite) gespeichert.

@Entity(tableName = "home")
data class HomeEntity(
    @PrimaryKey val id: String,
    val name: String,
    val createdAtEpochMs: Long,
)

@Entity(tableName = "rooms")
data class RoomEntity(
    @PrimaryKey val id: String,
    val name: String,
    val icon: String,
    val sortOrder: Int,
)

@Entity(
    tableName = "devices",
    foreignKeys = [
        ForeignKey(
            entity = RoomEntity::class,
            parentColumns = ["id"],
            childColumns = ["roomId"],
            onDelete = ForeignKey.SET_NULL,
        ),
    ],
    indices = [Index("roomId"), Index(value = ["matterNodeId", "endpointId"], unique = true)],
)
data class DeviceEntity(
    @PrimaryKey val id: String,
    val matterNodeId: Long,
    val displayName: String,
    val roomId: String?,
    val vendorName: String?,
    val productName: String?,
    val favorite: Boolean,
    /** Weiterer Kanal des Nodes (Endpunkt); null = Hauptkanal. */
    val endpointId: Int? = null,
    /** Schaltaktor/Zwischenstecker als Licht behandeln (Lichtschalter-Relais). */
    @androidx.room.ColumnInfo(defaultValue = "0")
    val switchAsLight: Boolean = false,
)

@Entity(tableName = "scenes")
data class SceneEntity(
    @PrimaryKey val id: String,
    val name: String,
    val icon: String,
    val sortOrder: Int,
    /** [app.raum.domain.models.ApplianceAction]s als JSON-Liste (Haushaltsgeräte haben keine Zeile in `devices`). */
    @androidx.room.ColumnInfo(defaultValue = "[]")
    val appliancesJson: String = "[]",
    /** Verzögerung je Gerät in Sekunden als JSON-Objekt (Geräte-ID → Sekunden), siehe [app.raum.domain.models.Scene.delays]. */
    @androidx.room.ColumnInfo(defaultValue = "{}")
    val delaysJson: String = "{}",
)

@Entity(
    tableName = "scene_actions",
    foreignKeys = [
        ForeignKey(
            entity = SceneEntity::class,
            parentColumns = ["id"],
            childColumns = ["sceneId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = DeviceEntity::class,
            parentColumns = ["id"],
            childColumns = ["deviceId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("sceneId"), Index("deviceId")],
)
data class SceneActionEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0,
    val sceneId: String,
    /** Reihenfolge innerhalb der Szene – relevant, z. B. Farbe vor Helligkeit. */
    val position: Int,
    val deviceId: String,
    /** [app.raum.domain.models.DeviceCommand] als JSON (stabile SerialNames). */
    val commandJson: String,
)

data class SceneWithActions(
    @Embedded val scene: SceneEntity,
    @Relation(parentColumn = "id", entityColumn = "sceneId")
    val actions: List<SceneActionEntity>,
)

@Entity(tableName = "automations")
data class AutomationEntity(
    @PrimaryKey val id: String,
    val name: String,
    val enabled: Boolean,
    /** JSON-Listen von Trigger / Condition / AutomationAction (stabile SerialNames). */
    @ColumnInfo(defaultValue = "[]") val triggersJson: String,
    @ColumnInfo(defaultValue = "[]") val conditionsJson: String,
    @ColumnInfo(defaultValue = "[]") val actionsJson: String,
)

/** Persistentes Ereignisprotokoll (LOG-001, LOG-002, AUT-007). Keine Schlüssel/Zugangsdaten (LOG-003). */
@Entity(
    tableName = "event_log",
    indices = [Index("timestampMs"), Index("category"), Index("deviceId"), Index("automationId")],
)
data class EventLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestampMs: Long,
    val category: String,
    val level: String,
    val message: String,
    val deviceId: String? = null,
    val deviceName: String? = null,
    val automationId: String? = null,
)

/**
 * Messwert für den Sensorverlauf (Diagramme im Gerätedetail). Bewusst ohne Fremdschlüssel:
 * Verläufe verwaister Geräte räumt [app.raum.history.SensorHistory] beim Aufräumen weg.
 * Zweistellige Zustände (offen, belegt, erreichbar) als 1/0 bei jedem Wechsel.
 */
@Entity(tableName = "sensor_samples", indices = [Index(value = ["deviceId", "metric", "timestampMs"])])
data class SensorSampleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val deviceId: String,
    val metric: String,
    val timestampMs: Long,
    val value: Double,
)

/**
 * Offener Vorschlag eines KI-Assistenten (siehe [app.raum.agent.ProposalService]). [payload] ist eine Szene bzw. ein
 * Ablauf im Sicherungsformat; bei Löschvorschlägen leer.
 */
@Entity(tableName = "agent_proposals")
data class AgentProposalEntity(
    @PrimaryKey val id: String,
    val clientId: String,
    val clientName: String,
    val kind: String,
    val targetId: String,
    val isUpdate: Boolean,
    val payload: String,
    val baseHash: String?,
    val createdAtMs: Long,
)
