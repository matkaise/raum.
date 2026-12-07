package app.raum.agent

import app.raum.data.backup.AutomationDto
import app.raum.data.backup.SceneActionDto
import app.raum.data.backup.SceneDto
import app.raum.domain.models.Automation
import app.raum.domain.models.Device
import app.raum.domain.models.Room
import app.raum.domain.models.Scene
import app.raum.domain.models.SceneAction
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.UUID

enum class ProposalKind { SCENE_UPSERT, AUTOMATION_UPSERT, SCENE_DELETE, AUTOMATION_DELETE }

/**
 * Vorschlag eines KI-Assistenten. Er ändert nichts, bis er am Panel übernommen wird.
 * @param targetId Szene/Ablauf, den der Vorschlag anlegt, ändert oder löscht
 * @param isUpdate ändert bzw. löscht etwas Bestehendes (sonst: neu)
 * @param baseHash Stand des Bestehenden beim Vorschlag – hat es sich seither geändert, wird nicht blind übernommen
 */
data class Proposal(
    val id: UUID,
    val clientId: String,
    val clientName: String,
    val kind: ProposalKind,
    val targetId: UUID,
    val isUpdate: Boolean,
    val scene: Scene? = null,
    val automation: Automation? = null,
    val baseHash: String? = null,
    val createdAt: Instant,
) {
    val isDelete: Boolean get() = kind == ProposalKind.SCENE_DELETE || kind == ProposalKind.AUTOMATION_DELETE
    val isScene: Boolean get() = kind == ProposalKind.SCENE_UPSERT || kind == ProposalKind.SCENE_DELETE
}

/** Momentaufnahme des Zuhauses für Prüfung und Werkzeuge. */
data class HomeSnapshot(
    val devices: List<Device>,
    val rooms: List<Room>,
    val scenes: List<Scene>,
    val automations: List<Automation>,
    val hasLocation: Boolean,
) {
    fun device(id: UUID) = devices.firstOrNull { it.id == id }
    fun scene(id: UUID) = scenes.firstOrNull { it.id == id }
    fun automation(id: UUID) = automations.firstOrNull { it.id == id }
}

/** Ablage der offenen Vorschläge (Room; in Tests im Speicher). */
interface ProposalStore {
    suspend fun all(): List<Proposal>
    suspend fun put(p: Proposal)
    suspend fun delete(id: UUID)
    suspend fun deleteForClient(clientId: String)
    suspend fun clear()
}

class InMemoryProposalStore : ProposalStore {
    private val map = linkedMapOf<UUID, Proposal>()
    override suspend fun all() = synchronized(map) { map.values.sortedBy { it.createdAt } }
    override suspend fun put(p: Proposal) { synchronized(map) { map[p.id] = p } }
    override suspend fun delete(id: UUID) { synchronized(map) { map.remove(id) } }
    override suspend fun deleteForClient(clientId: String) { synchronized(map) { map.values.removeAll { it.clientId == clientId } } }
    override suspend fun clear() { synchronized(map) { map.clear() } }
}

/** Speicherformat: dieselben DTOs wie die Sicherung. */
object ProposalCodec {
    private val json = AgentJson.lenient

    fun sceneDto(s: Scene) = SceneDto(s.id.toString(), s.name, s.icon, s.actions.map { SceneActionDto(it.deviceId.toString(), it.command) }, s.appliances, s.cleanDelays())
    fun automationDto(a: Automation) = AutomationDto(a.id.toString(), a.name, a.enabled, a.triggers, a.conditions, a.actions)

    fun encodeScene(s: Scene): String = json.encodeToString(SceneDto.serializer(), sceneDto(s))
    fun encodeAutomation(a: Automation): String = json.encodeToString(AutomationDto.serializer(), automationDto(a))

    fun decodeScene(payload: String): Scene? = runCatching {
        val d = json.decodeFromString(SceneDto.serializer(), payload)
        Scene(UUID.fromString(d.id), d.name, d.icon, d.actions.map { SceneAction(UUID.fromString(it.deviceId), it.command) }, d.appliances, d.delays)
    }.getOrNull()

    fun decodeAutomation(payload: String): Automation? = runCatching {
        val d = json.decodeFromString(AutomationDto.serializer(), payload)
        Automation(UUID.fromString(d.id), d.name, d.enabled, d.triggers, d.conditions, d.actions)
    }.getOrNull()

    private fun sha(s: String) = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(s.toByteArray()))
    fun hash(s: Scene): String = sha(encodeScene(s))
    // „aktiv“ gehört nicht zum Inhalt – Ein-/Ausschalten macht einen Vorschlag nicht veraltet
    fun hash(a: Automation): String = sha(encodeAutomation(a.copy(enabled = true)))
}
