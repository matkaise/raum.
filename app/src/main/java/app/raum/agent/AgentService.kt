package app.raum.agent

import app.raum.platform.network.HomeAddresses
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

enum class AgentServerPhase { OFF, RUNNING, PORT_BUSY, NO_NETWORK }

/** @param address z. B. `http://192.168.1.40:8790` – zum Öffnen im Browser am Rechner */
data class AgentServerState(val phase: AgentServerPhase = AgentServerPhase.OFF, val address: String? = null)

/**
 * Lebenszyklus des Assistenten-Servers: Er läuft nur, wenn KI-Assistenten eingeschaltet sind und es etwas zu tun gibt
 * (mindestens ein gekoppelter Assistent oder ein offenes Kopplungsfenster). Sonst ist der Port zu.
 */
class AgentService(
    private val enabled: StateFlow<Boolean>,
    private val setEnabledPref: (Boolean) -> Unit,
    val clients: AgentClientStore,
    val pairing: AgentPairing,
    val proposals: ProposalService,
    private val router: (onActivity: (AgentClient) -> Unit) -> AgentRouter,
    private val port: Int = PORT,
    private val lanAddress: () -> InetAddress? = HomeAddresses::lanAddress,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val _state = MutableStateFlow(AgentServerState())
    val state: StateFlow<AgentServerState> = _state.asStateFlow()

    private val lastActivity = HashMap<String, Instant>()
    private val _active = MutableStateFlow<Set<String>>(emptySet())
    /** Assistenten mit einer Anfrage in den letzten [ACTIVE_FOR] – für „KI-Assistent aktiv“. */
    val active: StateFlow<Set<String>> = _active.asStateFlow()

    val isEnabled: StateFlow<Boolean> get() = enabled
    private val started = AtomicBoolean(false)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun start(scope: CoroutineScope) {
        if (!started.compareAndSet(false, true)) return
        scope.launch { proposals.load() }
        scope.launch {
            combine(enabled, clients.clients, pairing.openUntil) { on, list, window -> on && (list.isNotEmpty() || window != null) }
                .distinctUntilChanged()
                .collectLatest { run -> if (run) serve(this) else _state.value = AgentServerState() }
        }
        // Fenster schließen, Aktivität abklingen lassen, Adresse aktuell halten
        scope.launch {
            while (true) {
                pairing.expireIfNeeded()
                refreshActive()
                if (_state.value.phase == AgentServerPhase.RUNNING) _state.value = _state.value.copy(address = address())
                delay(TICK_MS)
            }
        }
    }

    private suspend fun serve(scope: CoroutineScope) {
        while (true) {
            val server = AgentHttpServer(port, router(::onActivity)::handle)
            if (!server.bind()) {
                _state.value = AgentServerState(AgentServerPhase.PORT_BUSY)
                delay(RETRY_MS)
                continue
            }
            val addr = address()
            _state.value = AgentServerState(if (addr == null) AgentServerPhase.NO_NETWORK else AgentServerPhase.RUNNING, addr)
            try {
                server.serve(scope)
            } finally {
                server.close()
            }
        }
    }

    private fun address(): String? = lanAddress()?.let { "http://${HomeAddresses.urlHost(it)}:$port" }

    private fun onActivity(client: AgentClient) {
        synchronized(lastActivity) { lastActivity[client.id] = clock.instant() }
        refreshActive()
    }

    private fun refreshActive() {
        val cutoff = clock.instant().minus(ACTIVE_FOR)
        val ids = synchronized(lastActivity) {
            lastActivity.entries.removeIf { it.value.isBefore(cutoff) }
            lastActivity.keys.toSet()
        }
        val known = clients.clients.value.map { it.id }.toSet()
        _active.value = ids intersect known
    }

    fun setEnabled(on: Boolean) {
        setEnabledPref(on)
        if (!on) pairing.close()
    }

    fun openPairing(defaultName: String, replaceClientId: String? = null) {
        if (!enabled.value) setEnabledPref(true)
        pairing.open(defaultName, replaceClientId)
    }

    fun closePairing() = pairing.close()

    /** Trennen: Schlüssel ungültig, offene Vorschläge weg. */
    suspend fun disconnect(clientId: String) {
        clients.remove(clientId)
        proposals.removeForClient(clientId)
        synchronized(lastActivity) { lastActivity.remove(clientId) }
        refreshActive()
    }

    /** Werksreset und Übergabe: alles, was mit KI-Assistenten zu tun hat, ist danach weg und aus. */
    suspend fun reset() {
        setEnabledPref(false)
        pairing.close()
        clients.clearAll()
        proposals.clearAll()
        synchronized(lastActivity) { lastActivity.clear() }
        _active.value = emptySet()
    }

    companion object {
        const val PORT = 8790
        val ACTIVE_FOR: Duration = Duration.ofMinutes(2)
        private const val TICK_MS = 15_000L
        private const val RETRY_MS = 30_000L
    }
}
