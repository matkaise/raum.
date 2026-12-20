package app.raum.panelapi

import app.raum.agent.AgentClient
import app.raum.agent.AgentClientStore
import app.raum.agent.AgentHttpServer
import app.raum.agent.AgentPairing
import app.raum.agent.AgentRouter
import app.raum.agent.AgentServerPhase
import app.raum.agent.AgentServerState
import app.raum.agent.HttpRequest
import app.raum.agent.HttpResponse
import app.raum.agent.RequestLimiter
import app.raum.platform.display.DisplayMode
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/** Was die Schnittstelle über das Panel verrät. */
data class PanelSnapshot(
    val mode: DisplayMode,
    /** Fensterhelligkeit 0..1 */
    val brightness: Float,
    /** Rohwert des Helligkeitssensors (je nach Gerät Lux oder Zählimpulse); null = kein Sensor/noch kein Wert. */
    val illuminance: Float?,
    /** Jemand vor dem Panel (Näherungssensor); null = unbekannt. */
    val presence: Boolean?,
)

enum class DisplayCommand { ON, OFF, SCREENSAVER }

/** Brücke zum Panel – eigene Schnittstelle, damit der Router ohne Android testbar bleibt. */
interface PanelControl {
    fun snapshot(): PanelSnapshot
    fun display(command: DisplayCommand, client: AgentClient)
}

/**
 * Lokale Schnittstelle für Hausautomationen im Heimnetz (z. B. Home Assistant). raum. kennt dabei keinen Server –
 * das andere System fragt raum. an, nicht umgekehrt.
 *
 * - `GET /` Kopplungsseite, `POST /pair`, `GET /pair/<id>` – wie bei den KI-Assistenten
 * - `GET /api/state` Display, Helligkeit, Umgebungslicht, Anwesenheit (Bearer-Schlüssel)
 * - `POST /api/display` `{"on": true|false}` oder `{"mode": "on"|"off"|"screensaver"}` (Bearer-Schlüssel)
 *
 * Gleicher Schutz wie beim Assistenten-Server: nur Heimnetz, `Host` als IP/`localhost`/`.local`, passender `Origin`.
 * CORS gibt es bewusst nicht – fremde Webseiten können den Schlüssel-Kopf gar nicht erst mitschicken.
 */
class PanelApiRouter(
    private val clients: AgentClientStore,
    private val pairing: AgentPairing,
    private val page: () -> String,
    private val limiter: RequestLimiter,
    private val panel: PanelControl,
) {
    suspend fun handle(req: HttpRequest): HttpResponse {
        if (!limiter.allow(req.remote)) return HttpResponse(429, "text/plain")
        val host = req.header("host")
        if (host == null || !AgentRouter.isAllowedHost(host)) return HttpResponse(403, "text/plain", "Host not allowed")
        req.header("origin")?.let { origin ->
            if (!origin.equals("http://$host", ignoreCase = true)) return HttpResponse(403, "text/plain", "Origin not allowed")
        }
        return when {
            req.path == "/api/state" -> authorized(req, "GET") { stateResponse() }
            req.path == "/api/display" -> authorized(req, "POST") { client -> display(req, client) }
            req.path == "/" && req.method == "GET" -> HttpResponse(200, "text/html; charset=utf-8", page(), PAGE_HEADERS)
            req.path == "/pair" && req.method == "POST" -> startPairing()
            req.path.startsWith("/pair/") && req.method == "GET" -> pollPairing(req.path.removePrefix("/pair/"), host)
            else -> HttpResponse(404, "text/plain")
        }
    }

    private inline fun authorized(req: HttpRequest, method: String, block: (AgentClient) -> HttpResponse): HttpResponse {
        if (req.method != method) return HttpResponse(405, "text/plain", headers = mapOf("Allow" to method))
        val auth = req.header("authorization")
        val token = auth?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()
        val client = clients.authenticate(token)
        if (client == null) {
            limiter.failure(req.remote)
            return HttpResponse(401, "application/json", """{"error":"invalid_token"}""", mapOf("WWW-Authenticate" to "Bearer realm=\"raum\""))
        }
        clients.touch(client.id)
        return block(client)
    }

    private fun display(req: HttpRequest, client: AgentClient): HttpResponse {
        val command = parseCommand(req.body) ?: return HttpResponse(400, "application/json", """{"error":"expected {\"on\": true|false}"}""")
        panel.display(command, client)
        return stateResponse()
    }

    private fun stateResponse() = HttpResponse(200, "application/json", stateJson(panel.snapshot()))

    private fun startPairing(): HttpResponse {
        val r = pairing.startRequest()
            ?: return HttpResponse(409, "application/json", """{"status":"closed"}""")
        return HttpResponse(200, "application/json", buildJsonObject { put("id", r.id); put("code", r.code) }.toString())
    }

    private fun pollPairing(id: String, host: String): HttpResponse {
        val (status, grant) = pairing.poll(id) ?: return HttpResponse(404, "application/json", """{"status":"unknown"}""")
        return HttpResponse(200, "application/json", buildJsonObject {
            put("status", status.name.lowercase())
            if (grant != null) {
                put("token", grant.token)
                put("name", grant.clientName)
                put("base", "http://$host")
                // Für stabile unique_ids in Home Assistant – bleibt bei „Neu verbinden“ gleich
                clients.authenticate(grant.token)?.let { put("id", it.id.take(8)) }
            }
        }.toString())
    }

    companion object {
        private val PAGE_HEADERS = mapOf(
            "Content-Security-Policy" to "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; img-src data:; form-action 'none'; frame-ancestors 'none'; base-uri 'none'",
            "X-Frame-Options" to "DENY",
        )

        fun stateJson(s: PanelSnapshot): String = buildJsonObject {
            put("display_on", s.mode == DisplayMode.ACTIVE)
            put("display", when (s.mode) { DisplayMode.ACTIVE -> "on"; DisplayMode.SCREENSAVER -> "screensaver"; DisplayMode.OFF -> "off" })
            put("brightness", (s.brightness.coerceIn(0f, 1f) * 100).roundToInt())
            put("illuminance", s.illuminance?.let { JsonPrimitive((it * 10).roundToInt() / 10.0) } ?: JsonNull)
            put("presence", s.presence?.let(::JsonPrimitive) ?: JsonNull)
        }.toString()

        /** `{"on": bool}` oder `{"mode": "on"|"off"|"screensaver"}`; null = unbrauchbar. */
        fun parseCommand(body: String): DisplayCommand? {
            val obj = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
            (obj["on"] as? JsonPrimitive)?.booleanOrNull?.let { return if (it) DisplayCommand.ON else DisplayCommand.OFF }
            return when ((obj["mode"] as? JsonPrimitive)?.contentOrNull?.lowercase()) {
                "on" -> DisplayCommand.ON
                "off" -> DisplayCommand.OFF
                "screensaver" -> DisplayCommand.SCREENSAVER
                else -> null
            }
        }
    }
}

/**
 * Lebenszyklus der lokalen Schnittstelle: Der Port ist nur offen, wenn sie eingeschaltet ist und es etwas zu tun gibt
 * (ein verbundenes System oder ein offenes Kopplungsfenster).
 */
class PanelApiService(
    private val enabled: StateFlow<Boolean>,
    private val setEnabledPref: (Boolean) -> Unit,
    val clients: AgentClientStore,
    val pairing: AgentPairing,
    private val router: () -> PanelApiRouter,
    private val port: Int = PORT,
    private val lanAddress: () -> InetAddress? = HomeAddresses::lanAddress,
) {
    private val _state = MutableStateFlow(AgentServerState())
    val state: StateFlow<AgentServerState> = _state.asStateFlow()
    val isEnabled: StateFlow<Boolean> get() = enabled
    private val started = AtomicBoolean(false)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun start(scope: CoroutineScope) {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            combine(enabled, clients.clients, pairing.openUntil) { on, list, window -> on && (list.isNotEmpty() || window != null) }
                .distinctUntilChanged()
                .collectLatest { run -> if (run) serve(this) else _state.value = AgentServerState() }
        }
        scope.launch {
            while (true) {
                pairing.expireIfNeeded()
                if (_state.value.phase == AgentServerPhase.RUNNING) _state.value = _state.value.copy(address = address())
                delay(TICK_MS)
            }
        }
    }

    private suspend fun serve(scope: CoroutineScope) {
        while (true) {
            val server = AgentHttpServer(port, router()::handle)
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

    fun setEnabled(on: Boolean) {
        setEnabledPref(on)
        if (!on) pairing.close()
    }

    fun openPairing(defaultName: String, replaceClientId: String? = null) {
        if (!enabled.value) setEnabledPref(true)
        pairing.open(defaultName, replaceClientId)
    }

    fun closePairing() = pairing.close()

    fun disconnect(clientId: String) = clients.remove(clientId)

    /** Werksreset und Übergabe: Verbindungen weg, Schnittstelle aus. */
    fun reset() {
        setEnabledPref(false)
        pairing.close()
        clients.clearAll()
    }

    companion object {
        const val PORT = 8791
        private const val TICK_MS = 15_000L
        private const val RETRY_MS = 30_000L
    }
}
