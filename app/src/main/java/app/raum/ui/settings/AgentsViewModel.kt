package app.raum.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.raum.R
import app.raum.agent.AgentClient
import app.raum.agent.AgentServerState
import app.raum.agent.AgentService
import app.raum.agent.Proposal
import app.raum.i18n.Strings
import app.raum.security.AdminPinStore
import app.raum.security.AdminPinStore.VerifyResult
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.time.Instant

/** Einstellungen → KI-Assistenten. */
class AgentsViewModel(
    private val agents: AgentService,
    private val pins: AdminPinStore,
    private val strings: Strings,
) : ViewModel() {
    val enabled: StateFlow<Boolean> = agents.isEnabled
    val server: StateFlow<AgentServerState> = agents.state
    val clients: StateFlow<List<AgentClient>> = agents.clients.clients
    val active: StateFlow<Set<String>> = agents.active
    val windowOpenUntil: StateFlow<Instant?> = agents.pairing.openUntil
    val proposals: StateFlow<List<Proposal>> = agents.proposals.proposals
    val port: Int get() = AgentService.PORT

    val pinRequired: Boolean get() = pins.isSet
    fun verifyPin(pin: String): VerifyResult = pins.verify(pin)

    fun setEnabled(on: Boolean) = agents.setEnabled(on)
    fun openPairing(replaceClientId: String? = null) = agents.openPairing(strings.get(R.string.agents_default_name), replaceClientId)
    fun closePairing() = agents.closePairing()
    fun setMayRunScenes(client: AgentClient, allowed: Boolean) = agents.clients.setMayRunScenes(client.id, allowed)
    fun disconnect(client: AgentClient) { viewModelScope.launch { agents.disconnect(client.id) } }
}
