package app.raum.agent

import app.raum.R
import app.raum.diagnostics.EventLog
import app.raum.diagnostics.LogCategory
import app.raum.diagnostics.LogLevel
import app.raum.domain.models.Device
import app.raum.domain.repositories.HomeRepository
import app.raum.i18n.Strings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.util.UUID

sealed interface ProposeOutcome {
    data class Created(val proposal: Proposal, val warnings: List<ProposalWarning>) : ProposeOutcome
    data class Rejected(val errors: List<String>) : ProposeOutcome
}

enum class ApproveResult {
    APPLIED,
    /** Das Original wurde seit dem Vorschlag geändert – nur mit ausdrücklicher Bestätigung übernehmen. */
    STALE,
    /** Ein Gerät oder eine Szene, auf die der Vorschlag verweist, gibt es nicht mehr. */
    MISSING_REFERENCES,
    /** Vorschlag (oder beim Löschen das Ziel) gibt es nicht mehr. */
    GONE,
}

/**
 * Vorschläge der KI-Assistenten: anlegen (geprüft), am Panel übernehmen oder ablehnen. Übernehmen geht denselben Weg
 * wie die Editoren (Repository, Protokoll); vorher ändert ein Vorschlag nichts.
 */
class ProposalService(
    private val store: ProposalStore,
    private val repository: HomeRepository,
    private val devices: () -> List<Device>,
    private val hasLocation: () -> Boolean,
    private val log: EventLog,
    private val strings: Strings,
    private val sceneIcons: Set<String>,
    /** Nach dem Speichern eines Ablaufs (Engine: Pause aufheben). */
    private val onAutomationSaved: (UUID) -> Unit = {},
    private val clock: Clock = Clock.systemUTC(),
) {
    private val _proposals = MutableStateFlow<List<Proposal>>(emptyList())
    val proposals: StateFlow<List<Proposal>> = _proposals.asStateFlow()
    private val mutex = Mutex()

    suspend fun load() = mutex.withLock { refresh() }

    private suspend fun refresh() { _proposals.value = store.all() }

    fun snapshot() = HomeSnapshot(
        devices = devices(),
        rooms = repository.rooms.value,
        scenes = repository.scenes.value,
        automations = repository.automations.value,
        hasLocation = hasLocation(),
    )

    fun forClient(clientId: String) = _proposals.value.filter { it.clientId == clientId }

    suspend fun proposeScene(client: AgentClient, input: AgentSceneInput): ProposeOutcome {
        val home = snapshot()
        return when (val c = ProposalValidator.scene(input, home, sceneIcons)) {
            is Checked.Invalid -> ProposeOutcome.Rejected(c.errors)
            is Checked.Ok -> {
                val existing = home.scene(c.value.id)
                create(client, ProposalKind.SCENE_UPSERT, c.value.id, existing != null, existing?.let(ProposalCodec::hash), home) {
                    it.copy(scene = c.value)
                }
            }
        }
    }

    suspend fun proposeAutomation(client: AgentClient, input: AgentAutomationInput): ProposeOutcome {
        val home = snapshot()
        return when (val c = ProposalValidator.automation(input, home)) {
            is Checked.Invalid -> ProposeOutcome.Rejected(c.errors)
            is Checked.Ok -> {
                val existing = home.automation(c.value.id)
                create(client, ProposalKind.AUTOMATION_UPSERT, c.value.id, existing != null, existing?.let(ProposalCodec::hash), home) {
                    it.copy(automation = c.value)
                }
            }
        }
    }

    suspend fun proposeDelete(client: AgentClient, input: AgentDeleteInput): ProposeOutcome {
        val home = snapshot()
        return when (input.kind) {
            "scene" -> home.scene(input.id)?.let {
                create(client, ProposalKind.SCENE_DELETE, it.id, true, ProposalCodec.hash(it), home) { p -> p }
            } ?: ProposeOutcome.Rejected(listOf("scene ${input.id} does not exist (use list_scenes)"))
            "automation" -> home.automation(input.id)?.let {
                create(client, ProposalKind.AUTOMATION_DELETE, it.id, true, ProposalCodec.hash(it), home) { p -> p }
            } ?: ProposeOutcome.Rejected(listOf("automation ${input.id} does not exist (use list_automations)"))
            else -> ProposeOutcome.Rejected(listOf("kind must be 'scene' or 'automation'"))
        }
    }

    private suspend fun create(
        client: AgentClient,
        kind: ProposalKind,
        targetId: UUID,
        isUpdate: Boolean,
        baseHash: String?,
        home: HomeSnapshot,
        fill: (Proposal) -> Proposal,
    ): ProposeOutcome = mutex.withLock {
        // Ein neuer Vorschlag für dasselbe Ziel ersetzt den alten desselben Assistenten (Nachbessern)
        val replaced = _proposals.value.firstOrNull { it.clientId == client.id && it.targetId == targetId }
        if (replaced == null && _proposals.value.count { it.clientId == client.id } >= MAX_PENDING_PER_CLIENT) {
            return ProposeOutcome.Rejected(listOf("Too many open proposals ($MAX_PENDING_PER_CLIENT). Ask the user to review them on the panel, or withdraw some."))
        }
        replaced?.let { store.delete(it.id) }
        val p = fill(Proposal(UUID.randomUUID(), client.id, client.name, kind, targetId, isUpdate, baseHash = baseHash, createdAt = clock.instant()))
        store.put(p)
        refresh()
        ProposeOutcome.Created(p, ProposalValidator.warnings(p, home))
    }

    suspend fun withdraw(clientId: String, id: UUID): Boolean = mutex.withLock {
        val p = _proposals.value.firstOrNull { it.id == id && it.clientId == clientId } ?: return false
        store.delete(p.id); refresh(); true
    }

    fun isStale(p: Proposal, home: HomeSnapshot = snapshot()): Boolean {
        if (!p.isUpdate) return false
        val current = if (p.isScene) home.scene(p.targetId)?.let(ProposalCodec::hash) else home.automation(p.targetId)?.let(ProposalCodec::hash)
        return current != p.baseHash
    }

    /** Am Panel „Übernehmen“. [force] = trotz zwischenzeitlicher Änderung am Original. */
    suspend fun approve(id: UUID, force: Boolean = false): ApproveResult = mutex.withLock {
        val p = _proposals.value.firstOrNull { it.id == id } ?: return ApproveResult.GONE
        val home = snapshot()
        val targetExists = if (p.isScene) home.scene(p.targetId) != null else home.automation(p.targetId) != null
        if (p.isUpdate && !targetExists) { store.delete(p.id); refresh(); return ApproveResult.GONE }
        if (!force && isStale(p, home)) return ApproveResult.STALE
        if (ProposalValidator.missingReferences(p, home)) return ApproveResult.MISSING_REFERENCES
        val name: String
        when (p.kind) {
            ProposalKind.SCENE_UPSERT -> { val s = p.scene!!; repository.upsertScene(s); name = s.name }
            ProposalKind.AUTOMATION_UPSERT -> {
                val a = p.automation!!.let { a -> home.automation(a.id)?.let { a.copy(enabled = it.enabled) } ?: a }
                repository.upsertAutomation(a); onAutomationSaved(a.id); name = a.name
            }
            ProposalKind.SCENE_DELETE -> { name = home.scene(p.targetId)!!.name; repository.deleteScene(p.targetId) }
            ProposalKind.AUTOMATION_DELETE -> { name = home.automation(p.targetId)!!.name; repository.deleteAutomation(p.targetId) }
        }
        store.delete(p.id)
        refresh()
        log.record(
            if (p.isScene) LogCategory.SCENE else LogCategory.AUTOMATION, LogLevel.INFO,
            strings.get(if (p.isDelete) R.string.agent_log_deleted else R.string.agent_log_applied, p.clientName, name),
            automationId = if (!p.isScene && !p.isDelete) p.targetId else null,
        )
        ApproveResult.APPLIED
    }

    /** Am Panel „Ablehnen“. */
    suspend fun reject(id: UUID) = mutex.withLock { store.delete(id); refresh() }

    /** Assistent getrennt – seine offenen Vorschläge verschwinden mit. */
    suspend fun removeForClient(clientId: String) = mutex.withLock { store.deleteForClient(clientId); refresh() }

    suspend fun clearAll() = mutex.withLock { store.clear(); refresh() }

    companion object {
        const val MAX_PENDING_PER_CLIENT = 20
    }
}
