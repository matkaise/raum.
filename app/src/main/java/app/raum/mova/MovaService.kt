package app.raum.mova

import android.content.Context
import app.raum.R
import app.raum.diagnostics.EventLog
import app.raum.diagnostics.LogCategory
import app.raum.i18n.Strings
import app.raum.platform.network.NetworkSignals
import app.raum.platform.network.awaitInternet
import app.raum.platform.network.pause
import app.raum.platform.network.retryDelayMs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Clock
import java.time.Instant

enum class MovaMode { OFF, CLOUD }

interface MovaSettings {
    val mode: StateFlow<MovaMode>
    fun setMode(mode: MovaMode)
    fun clearAll()
}

class MovaPrefs(context: Context) : MovaSettings {
    private val prefs = context.getSharedPreferences("raum_mova", Context.MODE_PRIVATE)
    private val _mode = MutableStateFlow(runCatching { MovaMode.valueOf(prefs.getString("mode", null) ?: "") }.getOrDefault(MovaMode.OFF))
    override val mode: StateFlow<MovaMode> = _mode.asStateFlow()
    override fun setMode(mode: MovaMode) { prefs.edit().putString("mode", mode.name).apply(); _mode.value = mode }
    override fun clearAll() { prefs.edit().clear().apply(); _mode.value = MovaMode.OFF }
}

data class MovaState(
    val mode: MovaMode = MovaMode.OFF,
    val signedIn: Boolean = false,
    val needsReauth: Boolean = false,
    val account: String? = null,
    val devices: List<MovaDevice> = emptyList(),
    val loading: Boolean = false,
    val error: MovaException? = null,
    val updatedAt: Instant? = null,
    /** Karten je Gerät (id → Karte) */
    val maps: Map<String, MovaMap> = emptyMap(),
) {
    val active: Boolean get() = mode == MovaMode.CLOUD && signedIn
    fun device(id: String) = devices.firstOrNull { it.id == id }
}

/**
 * MOVA-Roboter über die inoffizielle MOVA-Cloud – freiwillig, ab Werk aus (docs/SECURITY.md). raum. fragt den Zustand
 * ab: alle 20 s, solange ein Gerät arbeitet oder heimfährt, sonst alle 5 min. Nach einem Befehl kurz danach noch einmal.
 */
class MovaService(
    private val settings: MovaSettings,
    private val auth: MovaAuth,
    private val cloud: MovaBackend,
    private val log: EventLog,
    private val strings: Strings,
    private val clock: Clock = Clock.systemUTC(),
    private val network: NetworkSignals = NetworkSignals.AlwaysUp,
) {
    private val _state = MutableStateFlow(MovaState(mode = settings.mode.value, signedIn = auth.signedIn, account = auth.account))
    val state: StateFlow<MovaState> = _state.asStateFlow()

    private val authVersion = MutableStateFlow(0)
    private val nudge = MutableStateFlow(0)
    @Volatile private var backend: MovaBackend? = null
    private var scope: CoroutineScope? = null
    private var listedAt: Instant? = null
    private val mapAt = mutableMapOf<String, Instant>()

    fun start(scope: CoroutineScope) {
        if (this.scope != null) return
        this.scope = scope
        scope.launch {
            combine(settings.mode, authVersion) { m, _ -> m to auth.signedIn }.distinctUntilChanged().collectLatest { (mode, signedIn) ->
                _state.update { it.copy(mode = mode, signedIn = signedIn, account = auth.account, needsReauth = auth.needsReauth, devices = emptyList(), error = null, updatedAt = null, maps = emptyMap()) }
                listedAt = null
                mapAt.clear()
                val b = when (mode) {
                    MovaMode.CLOUD -> if (signedIn) cloud else null
                    MovaMode.OFF -> null
                }
                backend = b
                if (b == null) return@collectLatest
                // Nach dem Neustart erst WLAN und richtige Uhrzeit abwarten – sonst scheitert die erste Abfrage
                network.awaitInternet()
                nudge.collectLatest {
                    var failures = 0
                    while (true) {
                        refresh(b)
                        val s = _state.value
                        failures = if (s.error != null) failures + 1 else 0
                        val interval = if (s.devices.any { it.busyOutside }) ACTIVE_POLL_MS else IDLE_POLL_MS
                        network.pause(retryDelayMs(failures, s.needsReauth, interval))
                    }
                }
            }
        }
    }

    private suspend fun refresh(b: MovaBackend) {
        _state.update { it.copy(loading = true) }
        try {
            val now = clock.instant()
            // Geräteliste selten (Namen, online); Zustand jedes Mal
            val base = if (listedAt == null || now.isAfter(listedAt!!.plusMillis(LIST_MS)) || _state.value.devices.isEmpty()) {
                b.devices().also { listedAt = now }.map { fresh -> _state.value.devices.firstOrNull { it.did == fresh.did }?.let { old -> MovaJson.merge(old, fresh) } ?: fresh }
            } else _state.value.devices
            val list = base.map { d -> runCatching { b.refresh(d) }.getOrElse { e -> if (e is CancellationException) throw e; if ((e as? MovaException)?.kind == MovaException.Kind.OFFLINE) d.copy(online = false) else d } }
            _state.update { it.copy(devices = list, loading = false, error = null, updatedAt = clock.instant(), needsReauth = false) }
            refreshMaps(b, list)
        } catch (c: CancellationException) {
            throw c
        } catch (e: MovaException) {
            if (e.kind == MovaException.Kind.AUTH && auth.needsReauth && !_state.value.needsReauth) log.warning(LogCategory.SYSTEM, strings.get(R.string.mova_log_reauth))
            _state.update { it.copy(loading = false, error = e, needsReauth = auth.needsReauth) }
        } catch (e: Exception) {
            _state.update { it.copy(loading = false, error = MovaException(MovaException.Kind.NETWORK, e.message)) }
        }
    }

    /** Arbeit, die eine Seite überdauern soll (Anmelde-Server fürs Handy: nach Erfolg noch kurz erreichbar). */
    fun launch(block: suspend () -> Unit): kotlinx.coroutines.Job? = scope?.launch { block() }

    /** Karten nachladen, wenn fällig: unterwegs jede Minute (Position), sonst alle 15 min. Fehler lassen die alte Karte stehen. */
    private suspend fun refreshMaps(b: MovaBackend, list: List<MovaDevice>) {
        val now = clock.instant()
        for (d in list.filter { it.online }) {
            val due = mapAt[d.id]?.plusMillis(if (d.busyOutside) MAP_ACTIVE_MS else MAP_IDLE_MS)?.isBefore(now) ?: true
            if (!due) continue
            mapAt[d.id] = now
            val m = try { b.map(d) } catch (c: CancellationException) { throw c } catch (e: Exception) {
                runCatching { android.util.Log.w("Mova", "map ${d.model}: ${e.message}") }; null
            }
            if (m != null) _state.update { it.copy(maps = it.maps + (d.id to m)) }
        }
    }

    /** Jetzt neu laden (z. B. beim Öffnen der Seite) – höchstens alle 15 s. */
    fun refreshSoon() {
        val last = _state.value.updatedAt
        if (last == null || clock.instant().isAfter(last.plusSeconds(15))) nudge.value++
    }

    private suspend fun command(id: String, logRes: Int, block: suspend (MovaBackend, MovaDevice) -> Unit): Result<Unit> {
        val b = backend ?: return Result.failure(MovaException(MovaException.Kind.NETWORK))
        val d = _state.value.device(id) ?: return Result.failure(MovaException(MovaException.Kind.OFFLINE))
        if (!d.online) return Result.failure(MovaException(MovaException.Kind.OFFLINE))
        return try {
            block(b, d)
            log.info(LogCategory.DEVICE, strings.get(logRes), d.name)
            // Das Gerät braucht ein paar Sekunden, bis der neue Zustand in der Cloud steht
            scope?.launch { delay(3_000); nudge.value++; delay(10_000); nudge.value++ }
            Result.success(Unit)
        } catch (c: CancellationException) {
            throw c
        } catch (e: MovaException) {
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(MovaException(MovaException.Kind.NETWORK, e.message))
        }
    }

    suspend fun start(id: String) = command(id, R.string.mova_log_start) { b, d -> b.start(d) }
    suspend fun pause(id: String) = command(id, R.string.mova_log_pause) { b, d -> b.pause(d) }
    suspend fun dock(id: String) = command(id, R.string.mova_log_dock) { b, d -> b.dock(d) }
    suspend fun stop(id: String) = command(id, R.string.mova_log_stop) { b, d -> b.stop(d) }

    suspend fun cleanRooms(id: String, rooms: List<Int>) = command(id, R.string.mova_log_start) { b, d -> b.cleanRooms(d, rooms) }
    suspend fun mowZones(id: String, zones: List<Int>) = command(id, R.string.mova_log_start) { b, d -> b.mowZones(d, zones) }

    suspend fun setSuction(id: String, level: SuctionLevel) = command(id, R.string.mova_log_setting) { b, d ->
        b.setSuction(d, level)
        _state.update { s -> s.copy(devices = s.devices.map { if (it.id == id) it.copy(suction = level.code) else it }) }
    }

    suspend fun setCleaningMode(id: String, mode: CleaningMode) = command(id, R.string.mova_log_setting) { b, d ->
        b.setCleaningMode(d, mode)
        _state.update { s -> s.copy(devices = s.devices.map { if (it.id == id) it.copy(cleaningModeRaw = encodeCleaningMode(it.cleaningModeRaw, mode)) else it }) }
    }

    fun setMode(mode: MovaMode) {
        if (mode == settings.mode.value) return
        settings.setMode(mode)
        log.info(LogCategory.SYSTEM, strings.get(R.string.mova_log_mode, strings.get(mode.labelRes)))
    }

    suspend fun signIn(username: String, password: String, region: MovaRegion): Result<Unit> = try {
        auth.signIn(username, password, region)
        settings.setMode(MovaMode.CLOUD)
        authVersion.value++
        log.info(LogCategory.SYSTEM, strings.get(R.string.mova_log_signed_in))
        // kurz warten, bis die erste Abfrage durch ist – dann zeigt die Seite gleich die Geräte
        withTimeoutOrNull(8_000) { state.first { it.updatedAt != null || it.error != null } }
        Result.success(Unit)
    } catch (c: CancellationException) {
        throw c
    } catch (e: Exception) {
        Result.failure(e)
    }

    fun signOut() {
        auth.signOut()
        authVersion.value++
        log.info(LogCategory.SYSTEM, strings.get(R.string.mova_log_signed_out))
    }

    /** Werksreset / Übergabe. */
    fun clearAll() {
        auth.signOut()
        settings.clearAll()
        authVersion.value++
    }

    companion object {
        private const val ACTIVE_POLL_MS = 20_000L
        private const val IDLE_POLL_MS = 5 * 60_000L
        private const val LIST_MS = 30 * 60_000L
        private const val MAP_ACTIVE_MS = 60_000L
        private const val MAP_IDLE_MS = 15 * 60_000L
    }
}

/** Arbeitet gerade außerhalb der Ruhe – dann öfter nachsehen. */
val MovaDevice.busyOutside: Boolean
    get() = activity in setOf(MovaActivity.WORKING, MovaActivity.RETURNING, MovaActivity.STATION, MovaActivity.MAPPING)

val MovaMode.labelRes: Int
    get() = when (this) {
        MovaMode.OFF -> R.string.hc_mode_off
        MovaMode.CLOUD -> R.string.mova_mode_cloud
    }
