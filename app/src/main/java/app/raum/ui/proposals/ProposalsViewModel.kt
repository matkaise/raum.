package app.raum.ui.proposals

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.raum.R
import app.raum.agent.AgentService
import app.raum.agent.ApproveResult
import app.raum.agent.Proposal
import app.raum.agent.ProposalKind
import app.raum.agent.ProposalValidator
import app.raum.agent.ProposalWarning
import app.raum.automation.AutomationDescriber
import app.raum.automation.engine.AutomationEngine
import app.raum.data.preferences.SettingsStore
import app.raum.domain.models.Automation
import app.raum.domain.models.AutomationAction
import app.raum.domain.models.Scene
import app.raum.domain.repositories.HomeRepository
import app.raum.domain.usecases.DeviceService
import app.raum.domain.usecases.SceneRunner
import app.raum.domain.usecases.UiMessageBus
import app.raum.i18n.Strings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.UUID

/** Ein Vorschlag, fertig für die Anzeige: Klartext vorher/nachher und Warnungen. */
data class ProposalItem(
    val proposal: Proposal,
    @StringRes val kindRes: Int,
    val name: String,
    /** Neuer Stand (leer beim Löschen). */
    val after: List<String>,
    /** Bisheriger Stand bei Änderung und Löschen. */
    val before: List<String>?,
    val warnings: List<ProposalWarning>,
    val stale: Boolean,
    val missing: Boolean,
) {
    val id: UUID get() = proposal.id
    val clientName: String get() = proposal.clientName
    val createdAt: Instant get() = proposal.createdAt
    val canTry: Boolean get() = !proposal.isDelete && !missing
}

/** Vorschläge der KI-Assistenten prüfen: übernehmen, ausprobieren, ablehnen. */
class ProposalsViewModel(
    private val agents: AgentService,
    deviceService: DeviceService,
    repository: HomeRepository,
    private val settings: SettingsStore,
    private val strings: Strings,
    private val sceneRunner: SceneRunner,
    private val engine: AutomationEngine,
    private val messages: UiMessageBus,
) : ViewModel() {

    val items: StateFlow<List<ProposalItem>> = combine(
        agents.proposals.proposals, deviceService.devices, repository.scenes, repository.automations,
    ) { proposals, _, _, _ ->
        val home = agents.proposals.snapshot()
        val describer = AutomationDescriber(
            home.devices.associateBy { it.id }, home.scenes.associate { it.id to it.name }, strings, settings.temperatureUnit.value,
        )
        proposals.sortedByDescending { it.createdAt }.map { p -> item(p, describer, home) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Vorschlag, dessen Original inzwischen geändert wurde – wartet auf „Trotzdem übernehmen“. */
    private val _stale = MutableStateFlow<ProposalItem?>(null)
    val stale: StateFlow<ProposalItem?> = _stale.asStateFlow()

    private fun sceneLines(s: Scene, d: AutomationDescriber) =
        s.actions.groupBy { it.deviceId }.map { (id, a) -> d.action(AutomationAction.ControlDevice(id, a.map { it.command })) }

    private fun automationLines(a: Automation, d: AutomationDescriber) = listOf(d.sentence(a))

    private fun item(p: Proposal, d: AutomationDescriber, home: app.raum.agent.HomeSnapshot): ProposalItem {
        val oldScene = if (p.isScene) home.scene(p.targetId) else null
        val oldAutomation = if (!p.isScene) home.automation(p.targetId) else null
        val (kind, name, after) = when (p.kind) {
            ProposalKind.SCENE_UPSERT -> Triple(if (p.isUpdate) R.string.proposal_change_scene else R.string.proposal_new_scene, p.scene!!.name, sceneLines(p.scene, d))
            ProposalKind.AUTOMATION_UPSERT -> Triple(
                if (p.isUpdate) R.string.proposal_change_automation else R.string.proposal_new_automation, p.automation!!.name, automationLines(p.automation, d),
            )
            ProposalKind.SCENE_DELETE -> Triple(R.string.proposal_delete_scene, oldScene?.name.orEmpty(), emptyList())
            ProposalKind.AUTOMATION_DELETE -> Triple(R.string.proposal_delete_automation, oldAutomation?.name.orEmpty(), emptyList())
        }
        val before = when {
            !p.isUpdate -> null
            oldScene != null -> sceneLines(oldScene, d)
            oldAutomation != null -> automationLines(oldAutomation, d)
            else -> null
        }
        return ProposalItem(
            proposal = p, kindRes = kind, name = name, after = after, before = before,
            warnings = ProposalValidator.warnings(p, home),
            stale = agents.proposals.isStale(p, home),
            missing = ProposalValidator.missingReferences(p, home),
        )
    }

    fun apply(item: ProposalItem, force: Boolean = false) {
        viewModelScope.launch {
            when (agents.proposals.approve(item.id, force)) {
                ApproveResult.APPLIED -> { _stale.value = null; messages.info(strings.get(R.string.proposal_applied, item.name)) }
                ApproveResult.STALE -> _stale.value = item
                ApproveResult.MISSING_REFERENCES -> messages.error(strings.get(R.string.proposal_missing))
                ApproveResult.GONE -> messages.error(strings.get(R.string.proposal_gone))
            }
        }
    }

    fun dismissStale() { _stale.value = null }

    fun reject(item: ProposalItem) {
        viewModelScope.launch {
            agents.proposals.reject(item.id)
            messages.info(strings.get(R.string.proposal_rejected))
        }
    }

    /** Wie „Ausprobieren“ im Editor: einmal ausführen, ohne zu speichern (Bedingungen werden ignoriert). */
    fun tryOut(item: ProposalItem) {
        val p = item.proposal
        p.scene?.let { s -> viewModelScope.launch { sceneRunner.run(s) } }
        p.automation?.let { a ->
            engine.runNow(a)
            messages.info(strings.get(R.string.msg_actions_running))
        }
    }
}
