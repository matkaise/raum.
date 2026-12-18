package app.raum.energy

import android.content.Context
import app.raum.R
import app.raum.diagnostics.EventLog
import app.raum.diagnostics.LogCategory
import app.raum.i18n.Strings
import app.raum.platform.network.NetworkSignals
import app.raum.platform.network.awaitLan
import app.raum.platform.network.pause
import app.raum.thread.LocalHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.URI
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Adresse eines lokalen Dienstes, zerlegt aus der eingegebenen URL. */
data class LocalEndpoint(val host: String, val port: Int, val path: String) {
    companion object {
        /** Nur http:// zu Adressen im Heimnetz; „192.168.1.196:5678/x“ ohne Schema ist auch recht. */
        fun parse(text: String): LocalEndpoint? {
            val t = text.trim().let { if ("://" in it) it else "http://$it" }
            val u = runCatching { URI(t) }.getOrNull() ?: return null
            if (u.scheme?.lowercase() != "http") return null
            val host = u.host ?: return null
            val port = if (u.port > 0) u.port else 80
            val path = (u.rawPath ?: "").ifBlank { "/" }
            return LocalEndpoint(host, port, path)
        }
    }
}

interface EnergySettings {
    val wallboxUrl: StateFlow<String>
    val meterUrl: StateFlow<String>
    val carName: StateFlow<String>
    fun setWallboxUrl(url: String)
    fun setMeterUrl(url: String)
    fun setCarName(name: String)
    fun clearAll()
}

class EnergyPrefs(context: Context) : EnergySettings {
    private val prefs = context.getSharedPreferences("raum_energy", Context.MODE_PRIVATE)
    private val _wallbox = MutableStateFlow(prefs.getString("wallbox_url", "") ?: "")
    private val _meter = MutableStateFlow(prefs.getString("meter_url", "") ?: "")
    private val _car = MutableStateFlow(prefs.getString("car_name", "") ?: "")
    override val wallboxUrl: StateFlow<String> = _wallbox.asStateFlow()
    override val meterUrl: StateFlow<String> = _meter.asStateFlow()
    override val carName: StateFlow<String> = _car.asStateFlow()
    override fun setWallboxUrl(url: String) { prefs.edit().putString("wallbox_url", url.trim()).apply(); _wallbox.value = url.trim() }
    override fun setMeterUrl(url: String) { prefs.edit().putString("meter_url", url.trim()).apply(); _meter.value = url.trim() }
    override fun setCarName(name: String) { prefs.edit().putString("car_name", name.trim()).apply(); _car.value = name.trim() }
    override fun clearAll() { prefs.edit().clear().apply(); _wallbox.value = ""; _meter.value = ""; _car.value = "" }
}

/** Transport, austauschbar für Tests. */
interface EnergyTransport {
    suspend fun get(endpoint: LocalEndpoint, query: String, timeoutMs: Int, maxBytes: Int): String
    suspend fun post(endpoint: LocalEndpoint, path: String, headers: Map<String, String>): Int
}

class LocalEnergyTransport : EnergyTransport {
    private fun address(host: String): InetAddress {
        val a = InetAddress.getByName(host)
        if (!LocalHttp.isLocal(a)) throw java.io.IOException("$host is not a local address")
        return a
    }

    override suspend fun get(endpoint: LocalEndpoint, query: String, timeoutMs: Int, maxBytes: Int): String = withContext(Dispatchers.IO) {
        val r = LocalHttp.request(address(endpoint.host), endpoint.port, "GET", endpoint.path + query, "application/json", timeoutMs = timeoutMs, maxBytes = maxBytes)
        if (r.status !in 200..299) throw java.io.IOException("HTTP ${r.status}")
        r.body
    }

    override suspend fun post(endpoint: LocalEndpoint, path: String, headers: Map<String, String>): Int = withContext(Dispatchers.IO) {
        LocalHttp.request(address(endpoint.host), endpoint.port, "POST", path, "application/json", headers = headers, body = ByteArray(0), timeoutMs = 8000).status
    }
}

data class EnergyState(
    val wallboxConfigured: Boolean = false,
    val meterConfigured: Boolean = false,
    val carName: String = "",
    val wallbox: WallboxReply? = null,
    val wallboxError: Boolean = false,
    val wallboxUpdatedAt: Instant? = null,
    /** Läuft gerade ein Befehl? */
    val busy: ChargeAction? = null,
    /** Letzter Befehl schlug fehl (für einen Hinweis) */
    val failed: ChargeAction? = null,
    val meter: Map<EnergyRange, MeterSeries> = emptyMap(),
    val meterLoading: Set<EnergyRange> = emptySet(),
    val meterError: Boolean = false,
    /** Wallbox-Verbrauch aus demselben Sammler (/api/wallbox), gleiche Zeiträume wie die Wohnung */
    val carMeter: Map<EnergyRange, MeterSeries> = emptyMap(),
    val solar: Map<SolarRange, SolarSeries> = emptyMap(),
    val solarLoading: Set<SolarRange> = emptySet(),
    val solarError: Boolean = false,
    val chargeStats: Map<ChargeStatsRange, ChargeStats> = emptyMap(),
    val chargeStatsError: Boolean = false,
    val syncing: Boolean = false,
) {
    val active: Boolean get() = wallboxConfigured || meterConfigured
}

/**
 * Wallbox/Auto und Stromverbrauch. Die Wallbox wird laufend abgefragt (während des Ladens alle 15 s, sonst jede Minute),
 * damit auch die Übersicht weiß, ob das Auto lädt. Den Verbrauch holt die Seite selbst, wenn sie offen ist.
 * Befehle immer mit notify=false – das Panel soll keine Telegram-Nachrichten auslösen.
 */
class EnergyService(
    val settings: EnergySettings,
    private val transport: EnergyTransport,
    private val log: EventLog,
    private val strings: Strings,
    private val network: NetworkSignals = NetworkSignals.AlwaysUp,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    private val _state = MutableStateFlow(EnergyState())
    val state: StateFlow<EnergyState> = _state.asStateFlow()
    private val nudge = MutableStateFlow(0)
    private val fetchedAt = mutableMapOf<Any, Instant>()
    private val loading = mutableSetOf<Any>()
    private var scope: CoroutineScope? = null

    private fun wallbox(): LocalEndpoint? = LocalEndpoint.parse(settings.wallboxUrl.value).takeIf { settings.wallboxUrl.value.isNotBlank() }
    private fun meter(): LocalEndpoint? = LocalEndpoint.parse(settings.meterUrl.value).takeIf { settings.meterUrl.value.isNotBlank() }

    fun start(scope: CoroutineScope) {
        if (this.scope != null) return
        this.scope = scope
        scope.launch { settings.carName.collect { n -> _state.update { it.copy(carName = n) } } }
        scope.launch {
            settings.meterUrl.collect { url ->
                fetchedAt.clear()
                _state.update { it.copy(meterConfigured = url.isNotBlank(), meter = emptyMap(), meterError = false, carMeter = emptyMap(), solar = emptyMap(), solarError = false, chargeStats = emptyMap(), chargeStatsError = false) }
            }
        }
        scope.launch {
            settings.wallboxUrl.map { it.isNotBlank() }.distinctUntilChanged().collectLatest { on ->
                _state.update { it.copy(wallboxConfigured = on, wallbox = null, wallboxError = false) }
                if (!on) return@collectLatest
                network.awaitLan()
                nudge.collectLatest {
                    while (true) {
                        refreshWallbox()
                        val charging = _state.value.wallbox?.wallbox?.charging == true
                        network.pause(if (charging) CHARGING_POLL_MS else IDLE_POLL_MS)
                    }
                }
            }
        }
    }

    /** Zurücksetzen: Adressen gehören zum Netz der bisherigen Bewohner. */
    fun clearAll() { settings.clearAll(); fetchedAt.clear(); loading.clear(); _state.update { EnergyState() } }

    /** Sofort neu abfragen (Seite geöffnet). */
    fun refresh() { nudge.value++ }

    private suspend fun refreshWallbox() {
        val ep = wallbox() ?: run { _state.update { it.copy(wallboxError = true) }; return }
        try {
            val reply = EnergyJson.decodeFromString(WallboxReply.serializer(), transport.get(ep, "?action=status&notify=false", 8000, 64 * 1024))
            _state.update { it.copy(wallbox = reply, wallboxError = false, wallboxUpdatedAt = clock.instant()) }
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            _state.update { it.copy(wallboxError = true) }
        }
    }

    /** Laden starten/stoppen, Akkustand setzen. */
    fun command(action: ChargeAction, soc: Int? = null) {
        val s = scope ?: return
        val ep = wallbox() ?: return
        if (_state.value.busy != null) return
        _state.update { it.copy(busy = action, failed = null) }
        s.launch {
            val query = buildString {
                append("?action=").append(action.query).append("&notify=false")
                if (action == ChargeAction.SET_SOC && soc != null) append("&soc=").append(soc.coerceIn(0, 100))
            }
            var problem: String? = null
            try {
                val reply = EnergyJson.decodeFromString(WallboxReply.serializer(), transport.get(ep, query, COMMAND_TIMEOUT_MS, 64 * 1024))
                _state.update { it.copy(wallbox = reply, wallboxError = false, wallboxUpdatedAt = clock.instant()) }
                if (!reply.ok) problem = reply.message ?: "ok=false"
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                problem = e.message ?: e.javaClass.simpleName
            }
            // Keine oder keine klare Antwort: erst nachsehen, ob die Wallbox trotzdem geschaltet hat
            if (problem != null && (action == ChargeAction.START || action == ChargeAction.STOP)) {
                delay(VERIFY_DELAY_MS)
                refreshWallbox()
                val charging = _state.value.wallbox?.wallbox?.charging
                if ((action == ChargeAction.START && charging == true) || (action == ChargeAction.STOP && charging == false)) problem = null
            }
            // Wallbox und Auto brauchen einige Sekunden, bis wirklich geladen wird (bzw. aufgehört hat) – so lange bleibt
            // der Knopf gesperrt und das Panel fragt alle 3 s nach
            val target = when (action) { ChargeAction.START -> true; ChargeAction.STOP -> false; else -> null }
            val waiting = problem == null && target != null && _state.value.wallbox?.wallbox?.charging != target
            _state.update { it.copy(busy = if (waiting) action else null, failed = if (problem != null) action else null) }
            if (problem != null) log.warning(LogCategory.SYSTEM, strings.get(R.string.energy_log_failed, problem))
            else when (action) {
                ChargeAction.START -> log.info(LogCategory.SYSTEM, strings.get(R.string.energy_log_start))
                ChargeAction.STOP -> log.info(LogCategory.SYSTEM, strings.get(R.string.energy_log_stop))
                else -> Unit
            }
            if (waiting) {
                var reached = false
                var waited = 0L
                while (!reached && waited < SWITCH_TIMEOUT_MS) {
                    delay(SWITCH_POLL_MS); waited += SWITCH_POLL_MS
                    refreshWallbox()
                    reached = _state.value.wallbox?.wallbox?.charging == target
                }
                _state.update { it.copy(busy = null, failed = if (reached) null else action) }
                if (!reached) log.warning(LogCategory.SYSTEM, strings.get(R.string.energy_log_failed, "no switch after ${SWITCH_TIMEOUT_MS / 1000} s"))
            }
            refresh()
        }
    }

    /** Weitere Auswertung desselben Sammlers: „…/api/dashboard“ → „…/api/<name>“. */
    private fun sibling(ep: LocalEndpoint, name: String): LocalEndpoint {
        val base = if ("/api/" in ep.path) ep.path.substringBefore("/api/") else ep.path.trimEnd('/')
        return ep.copy(path = "$base/api/$name")
    }

    /**
     * Einmal laden, wenn nichts da oder älter als [maxAgeMs]; [key] verhindert doppelte Abfragen.
     * [block] meldet, ob es geklappt hat – sonst gilt nichts als frisch und das nächste Mal wird es wieder versucht.
     */
    private fun fetchOnce(key: Any, maxAgeMs: Long, force: Boolean, onStart: () -> Unit = {}, block: suspend () -> Boolean) {
        val s = scope ?: return
        val age = fetchedAt[key]?.let { java.time.Duration.between(it, clock.instant()).toMillis() }
        if (!force && age != null && age < maxAgeMs) return
        if (!loading.add(key)) return
        onStart()
        s.launch {
            try { if (block()) fetchedAt[key] = clock.instant() } finally { loading.remove(key) }
        }
    }

    /** Verbrauch der Wohnung für eine Ansicht laden, wenn er fehlt oder alt ist. */
    fun ensureMeter(range: EnergyRange, force: Boolean = false) {
        val ep = meter() ?: return
        fetchOnce("home-$range", maxAge(range), force, onStart = { _state.update { it.copy(meterLoading = it.meterLoading + range) } }) {
            val series = loadMeter(ep, range)
            _state.update {
                if (series != null) it.copy(meter = it.meter + (range to series), meterLoading = it.meterLoading - range, meterError = false)
                else it.copy(meterLoading = it.meterLoading - range, meterError = true)
            }
            series != null
        }
    }

    /** Was die Wallbox geladen hat (für „Mit Auto“ in der Wohnung). */
    fun ensureCarMeter(range: EnergyRange, force: Boolean = false) {
        val ep = meter()?.let { sibling(it, "wallbox") } ?: return
        fetchOnce("car-$range", maxAge(range), force) {
            val series = loadMeter(ep, range)
            if (series != null) _state.update { it.copy(carMeter = it.carMeter + (range to series)) }
            series != null
        }
    }

    private suspend fun loadMeter(ep: LocalEndpoint, range: EnergyRange): MeterSeries? {
        val today = LocalDate.now(clock.withZone(zone))
        val (from, to) = MeterMath.query(range, today)
        return try {
            val body = transport.get(ep, "?start=$from&end=$to", 20_000, 8 * 1024 * 1024)
            val reply = EnergyJson.decodeFromString(MeterReply.serializer(), body)
            val cheap = _state.value.wallbox?.automation?.cheapHours ?: (9 until 17)
            MeterMath.series(range, reply, today, cheap)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Ladestatistik: stündliche Wallbox-Werte (für das Jahr mit Vorjahr) und dazu die Erzeugung des Dachs.
     * Das Jahr sind einige MB – deshalb höchstens alle 6 Stunden, und Auswerten nicht auf dem UI-Faden.
     */
    fun ensureChargeStats(range: ChargeStatsRange, force: Boolean = false) {
        val base = meter() ?: return
        val maxAge = if (range == ChargeStatsRange.MONTH) 30 * 60_000L else 6 * 3_600_000L
        fetchOnce("stats-$range", maxAge, force) {
            val today = LocalDate.now(clock.withZone(zone))
            val (from, to) = ChargeMath.query(range, today)
            val (sFrom, sTo) = ChargeMath.solarQuery(range, today)
            val stats = try {
                val wb = transport.get(sibling(base, "wallbox"), "?start=$from&end=$to", 30_000, 16 * 1024 * 1024)
                // Ohne Dachdaten geht es auch – dann fehlt nur der Sonnenanteil
                val sun = try { transport.get(sibling(base, "solar"), "?start=$sFrom&end=$sTo", 30_000, 16 * 1024 * 1024) } catch (c: CancellationException) { throw c } catch (e: Exception) { null }
                val cheap = _state.value.wallbox?.automation?.cheapHours ?: (9 until 17)
                withContext(Dispatchers.Default) {
                    ChargeMath.stats(
                        range, EnergyJson.decodeFromString(MeterReply.serializer(), wb),
                        sun?.let { runCatching { EnergyJson.decodeFromString(SolarReply.serializer(), it) }.getOrNull() }, today, cheap,
                    )
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                null
            }
            _state.update {
                if (stats != null) it.copy(chargeStats = it.chargeStats + (range to stats), chargeStatsError = false) else it.copy(chargeStatsError = true)
            }
            stats != null
        }
    }

    /** Solaranlage für eine Ansicht laden. */
    fun ensureSolar(range: SolarRange, force: Boolean = false) {
        val ep = meter()?.let { sibling(it, "solar") } ?: return
        val maxAge = when (range) { SolarRange.TODAY -> 10 * 60_000L; SolarRange.MONTH -> 30 * 60_000L; SolarRange.YEAR -> 6 * 3_600_000L }
        fetchOnce("solar-$range", maxAge, force, onStart = { _state.update { it.copy(solarLoading = it.solarLoading + range) } }) {
            val today = LocalDate.now(clock.withZone(zone))
            val (from, to) = SolarMath.query(range, today)
            val series = try {
                val body = transport.get(ep, "?start=$from&end=$to", 20_000, 8 * 1024 * 1024)
                SolarMath.series(range, EnergyJson.decodeFromString(SolarReply.serializer(), body), today)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                null
            }
            _state.update {
                if (series != null) it.copy(solar = it.solar + (range to series), solarLoading = it.solarLoading - range, solarError = false)
                else it.copy(solarLoading = it.solarLoading - range, solarError = true)
            }
            series != null
        }
    }

    /** Zähler sofort nachladen lassen (letzte 72 h), danach heute neu holen. */
    fun syncMeter() {
        val s = scope ?: return
        val ep = meter() ?: return
        if (_state.value.syncing) return
        _state.update { it.copy(syncing = true) }
        s.launch {
            val base = ep.path.substringBefore("/api/").ifBlank { "" }
            runCatching { transport.post(ep, "$base/api/sync", mapOf("X-Requested-With" to "neovac-dashboard")) }
            delay(SYNC_WAIT_MS)
            ensureMeter(EnergyRange.TODAY, force = true)
            ensureSolar(SolarRange.TODAY, force = true)
            _state.update { it.copy(syncing = false) }
        }
    }

    private fun maxAge(range: EnergyRange): Long = when (range) {
        EnergyRange.TODAY -> 10 * 60_000L
        EnergyRange.WEEK, EnergyRange.MONTH -> 30 * 60_000L
        EnergyRange.YEAR -> 6 * 3_600_000L
    }

    companion object {
        const val CHARGING_POLL_MS = 15_000L
        const val IDLE_POLL_MS = 60_000L
        const val SYNC_WAIT_MS = 15_000L
        /** Start/Stopp läuft über Home Assistant und die Wallbox-Cloud – das kann dauern */
        const val COMMAND_TIMEOUT_MS = 45_000
        const val VERIFY_DELAY_MS = 4_000L
        /** Nach Start/Stopp: alle 3 s nachsehen, höchstens 60 s, bis die Wallbox umgeschaltet hat */
        const val SWITCH_POLL_MS = 3_000L
        const val SWITCH_TIMEOUT_MS = 60_000L
    }
}
