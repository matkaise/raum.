package app.raum.calendar

import android.content.Context
import app.raum.R
import app.raum.diagnostics.EventLog
import app.raum.diagnostics.LogCategory
import app.raum.i18n.Strings
import app.raum.platform.network.NetworkSignals
import app.raum.platform.network.awaitInternet
import app.raum.platform.network.pause
import app.raum.platform.network.retryDelayMs
import app.raum.security.SecretStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.net.URI
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

enum class CalSourceKind { ICLOUD, LINK }

@Serializable
data class CalSourceMeta(
    val id: String,
    val kind: CalSourceKind,
    /** iCloud: Apple-ID gekürzt (a•••@icloud.com); Link: Kalendername */
    val label: String,
    /** Link: Rechner des Links (calendar.google.com) – der Link selbst ist geheim und liegt im Keystore */
    val host: String? = null,
    val enabled: Boolean = true,
)

@Serializable
data class CalMeta(
    val id: String,
    val sourceId: String,
    val name: String,
    val color: String? = null,
    val enabled: Boolean = true,
    /** null = ganze Familie („Alle“) */
    val personId: String? = null,
    /** iCloud: Adresse des Kalenders auf dem Server */
    val url: String? = null,
    /** eigene Farbe (Index in [PersonColors]); null = Farbe der Person bzw. „Alle“ */
    val tint: Int? = null,
)

@Serializable
data class CalPerson(val id: String, val name: String, val color: Int)

@Serializable
data class CalConfig(
    val sources: List<CalSourceMeta> = emptyList(),
    val calendars: List<CalMeta> = emptyList(),
    val people: List<CalPerson> = emptyList(),
)

/** Einstellungen (ohne Geheimnisse) – SharedPreferences in der App, im Test im Speicher. */
interface CalendarStore {
    fun load(): CalConfig
    fun save(config: CalConfig)
    fun clear()
}

class CalendarPrefs(context: Context) : CalendarStore {
    private val prefs = context.getSharedPreferences("raum_calendar", Context.MODE_PRIVATE)
    override fun load(): CalConfig = prefs.getString("config", null)
        ?.let { runCatching { CalJson.json.decodeFromString(CalConfig.serializer(), it) }.getOrNull() } ?: CalConfig()
    override fun save(config: CalConfig) { prefs.edit().putString("config", CalJson.json.encodeToString(CalConfig.serializer(), config)).apply() }
    override fun clear() { prefs.edit().clear().apply() }
}

class InMemoryCalendarStore(private var config: CalConfig = CalConfig()) : CalendarStore {
    override fun load() = config
    override fun save(config: CalConfig) { this.config = config }
    override fun clear() { config = CalConfig() }
}

internal object CalJson {
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
}

data class SourceStatus(val updatedAt: Instant? = null, val error: CalHttpException.Kind? = null, val message: String? = null)

data class CalendarState(
    val config: CalConfig = CalConfig(),
    /** alle geholten Termine (nur eingeschaltete Kalender werden geholt) */
    val events: List<CalEvent> = emptyList(),
    val status: Map<String, SourceStatus> = emptyMap(),
    val loading: Boolean = false,
    val updatedAt: Instant? = null,
) {
    val active: Boolean get() = config.sources.any { it.enabled }
    fun calendar(id: String) = config.calendars.firstOrNull { it.id == id }
    fun person(id: String?) = id?.let { p -> config.people.firstOrNull { it.id == p } }
    fun source(id: String) = config.sources.firstOrNull { it.id == id }

    /** Termine eingeschalteter Kalender eingeschalteter Quellen, ohne Doppelte (gleicher Termin in zwei Kalendern) */
    val visible: List<CalEvent> by lazy {
        val on = config.calendars.filter { c -> c.enabled && config.sources.any { it.id == c.sourceId && it.enabled } }.map { it.id }.toSet()
        events.filter { it.calendarId in on }.distinctBy { Triple(it.title, it.start, it.end) }
    }

    fun personOf(e: CalEvent): CalPerson? = person(calendar(e.calendarId)?.personId)

    /** Farbe eines Kalenders: eigene Wahl, sonst die der Person; null = „Alle“. */
    fun tintOf(cal: CalMeta?): Int? = cal?.let { it.tint ?: person(it.personId)?.color }
    fun tintOf(e: CalEvent): Int? = tintOf(calendar(e.calendarId))

    /** Termine, die [date] berühren. */
    fun on(date: LocalDate, zone: ZoneId, personId: String? = null, all: Boolean = true): List<CalEvent> {
        val from = date.atStartOfDay(zone).toInstant()
        val to = date.plusDays(1).atStartOfDay(zone).toInstant()
        return visible.filter { e ->
            (e.end.isAfter(from) || (e.end == e.start && !e.start.isBefore(from))) && e.start.isBefore(to) &&
                (all || calendar(e.calendarId)?.personId == personId)
        }
    }
}

/**
 * Kalender aus iCloud (CalDAV mit App-Passwort) und Links (Google „Privatadresse im iCal-Format“, Vereine, Feiertage) –
 * nur lesen. Alle 15 min neu holen; Zugangsdaten und Links im Keystore, Termine zusätzlich als Zwischenstand auf dem
 * Panel (für die Zeit nach einem Neustart ohne Netz). Ab Werk aus: erst sichtbar, wenn eine Quelle verbunden ist.
 */
class CalendarService(
    private val store: CalendarStore,
    private val secrets: SecretStore,
    private val http: CalHttp,
    private val log: EventLog,
    private val strings: Strings,
    private val clock: Clock = Clock.systemUTC(),
    private val network: NetworkSignals = NetworkSignals.AlwaysUp,
    private val cacheFile: File? = null,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
) {
    private val _state = MutableStateFlow(CalendarState(config = store.load()))
    val state: StateFlow<CalendarState> = _state.asStateFlow()

    private val lock = Mutex()
    private val nudge = MutableStateFlow(0)
    private val homes = mutableMapOf<String, String>()
    private var scope: CoroutineScope? = null
    private val davClient = CalDavClient(http)

    fun start(scope: CoroutineScope) {
        if (this.scope != null) return
        this.scope = scope
        scope.launch {
            withContext(Dispatchers.IO) { loadCache() }
            nudge.collectLatest {
                if (!_state.value.active) return@collectLatest
                network.awaitInternet()
                var failures = 0
                while (true) {
                    refresh()
                    val st = _state.value
                    val errors = st.status.values.filter { it.error != null }
                    failures = if (errors.isEmpty()) 0 else failures + 1
                    network.pause(retryDelayMs(failures, errors.isNotEmpty() && errors.all { it.error == CalHttpException.Kind.AUTH }, POLL_MS))
                }
            }
        }
    }

    /** Im Dienst laufen lassen (Handy-Übergabe überdauert so den Wechsel der Ansicht). */
    fun launch(block: suspend () -> Unit): kotlinx.coroutines.Job? = scope?.launch { block() }

    /** Beim Öffnen der Seite – höchstens jede Minute. */
    fun refreshSoon() {
        val last = _state.value.updatedAt
        if (last == null || clock.instant().isAfter(last.plusSeconds(60))) nudge.value++
    }

    private fun window(): Pair<Instant, Instant> {
        val today = LocalDate.now(clock.withZone(zone()))
        return today.minusDays(1).atStartOfDay(zone()).toInstant() to today.plusDays(WINDOW_DAYS).atStartOfDay(zone()).toInstant()
    }

    /** Alle eingeschalteten Quellen holen. Fehler einer Quelle lassen deren letzte Termine stehen. */
    suspend fun refresh() = withContext(Dispatchers.IO) {
        lock.withLock {
            _state.update { it.copy(loading = true) }
            val (from, to) = window()
            var events = _state.value.events
            val status = _state.value.status.toMutableMap()
            for (src in _state.value.config.sources.filter { it.enabled }) {
                try {
                    val got = fetchSource(src, from, to)
                    val ids = _state.value.config.calendars.filter { it.sourceId == src.id }.map { it.id }.toSet()
                    events = events.filter { it.calendarId !in ids } + got
                    status[src.id] = SourceStatus(updatedAt = clock.instant())
                } catch (c: CancellationException) {
                    throw c
                } catch (e: CalHttpException) {
                    if (e.kind == CalHttpException.Kind.AUTH && status[src.id]?.error != CalHttpException.Kind.AUTH) {
                        log.warning(LogCategory.SYSTEM, strings.get(R.string.cal_log_auth, src.label))
                    }
                    status[src.id] = (status[src.id] ?: SourceStatus()).copy(error = e.kind, message = e.message)
                } catch (e: Exception) {
                    status[src.id] = (status[src.id] ?: SourceStatus()).copy(error = CalHttpException.Kind.NETWORK, message = e.message)
                }
            }
            _state.update { it.copy(events = events.sortedBy { e -> e.start }, status = status, loading = false, updatedAt = clock.instant()) }
            saveCache()
        }
    }

    /** Termine einer Quelle; aktualisiert dabei die Kalenderliste (neue an, verschwundene weg). */
    private fun fetchSource(src: CalSourceMeta, from: Instant, to: Instant): List<CalEvent> = when (src.kind) {
        CalSourceKind.ICLOUD -> {
            val (user, password) = icloudSecret(src.id) ?: throw CalHttpException(CalHttpException.Kind.AUTH, "no secret")
            val home = homes[src.id] ?: davClient.discoverHome(user, password).also { homes[src.id] = it }
            val remote = try { davClient.calendars(home, user, password) } catch (e: CalHttpException) {
                homes.remove(src.id); throw e
            }
            mergeCalendars(src.id, remote)
            _state.value.config.calendars.filter { it.sourceId == src.id && it.enabled && it.url != null }.flatMap { cal ->
                davClient.events(cal.url!!, from, to, user, password).flatMap { ics -> Ics.parse(ics, cal.id, from, to, zone()).events }
            }
        }
        CalSourceKind.LINK -> {
            val url = linkSecret(src.id) ?: throw CalHttpException(CalHttpException.Kind.AUTH, "no secret")
            val ics = fetchLink(url)
            Ics.parse(ics, src.id, from, to, zone()).events
        }
    }

    private fun fetchLink(url: String): String {
        val (_, r) = http.follow("GET", url, mapOf("Accept" to "text/calendar, */*"))
        when {
            r.code == 401 || r.code == 403 || r.code == 404 || r.code == 410 -> throw CalHttpException(CalHttpException.Kind.NOT_FOUND, "HTTP ${r.code}")
            r.code !in 200..299 -> throw CalHttpException(CalHttpException.Kind.SERVER, "HTTP ${r.code}")
            !r.body.contains("BEGIN:VCALENDAR") -> throw CalHttpException(CalHttpException.Kind.INVALID, "no calendar")
        }
        return r.body
    }

    private fun mergeCalendars(sourceId: String, remote: List<RemoteCalendar>) = updateConfig { cfg ->
        val existing = cfg.calendars.filter { it.sourceId == sourceId }.associateBy { it.url }
        val merged = remote.map { rc ->
            existing[rc.url]?.copy(name = rc.name, color = rc.color)
                ?: CalMeta(id = "$sourceId:${UUID.randomUUID()}", sourceId = sourceId, name = rc.name, color = rc.color, url = rc.url)
        }
        cfg.copy(calendars = cfg.calendars.filter { it.sourceId != sourceId } + merged)
    }

    private fun updateConfig(f: (CalConfig) -> CalConfig) {
        val next = f(_state.value.config)
        store.save(next)
        _state.update { it.copy(config = next) }
    }

    // ---------- Quellen ----------

    /** iCloud-Konto verbinden (oder neu anmelden). Prüft Apple-ID und App-Passwort sofort. */
    suspend fun connectICloud(appleId: String, appPassword: String): Result<Int> = withContext(Dispatchers.IO) {
        val user = appleId.trim()
        val pw = normalizeAppPassword(appPassword)
        try {
            val home = davClient.discoverHome(user, pw)
            val remote = davClient.calendars(home, user, pw)
            val id = _state.value.config.sources.firstOrNull { it.kind == CalSourceKind.ICLOUD }?.id ?: "icloud-${UUID.randomUUID()}"
            secrets.put(KEY + id, CalJson.json.encodeToString(ICloudSecret.serializer(), ICloudSecret(user, pw)).toByteArray())
            homes[id] = home
            updateConfig { cfg ->
                val meta = CalSourceMeta(id, CalSourceKind.ICLOUD, mask(user))
                cfg.copy(sources = cfg.sources.filter { it.id != id } + meta)
            }
            mergeCalendars(id, remote)
            _state.update { it.copy(status = it.status - id) }
            log.info(LogCategory.SYSTEM, strings.get(R.string.cal_log_connected, mask(user)))
            nudge.value++
            Result.success(remote.size)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Kalender-Link hinzufügen (webcal:// oder https://). Lädt ihn einmal zur Probe. */
    suspend fun addLink(raw: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val url = normalizeLink(raw) ?: throw CalHttpException(CalHttpException.Kind.INVALID, "URL")
            val known = _state.value.config.sources.filter { it.kind == CalSourceKind.LINK }.firstOrNull { linkSecret(it.id) == url }
            if (known != null) return@withContext Result.success(known.label)
            val (from, to) = window()
            val ics = fetchLink(url)
            val id = "link-${UUID.randomUUID()}"
            val parsed = Ics.parse(ics, id, from, to, zone())
            val host = URI(url).host?.lowercase()
            val name = parsed.name ?: host ?: "Kalender"
            secrets.put(KEY + id, url.toByteArray())
            updateConfig { cfg ->
                cfg.copy(
                    sources = cfg.sources + CalSourceMeta(id, CalSourceKind.LINK, name, host),
                    calendars = cfg.calendars + CalMeta(id = id, sourceId = id, name = name, color = parsed.color),
                )
            }
            _state.update { it.copy(events = (it.events + parsed.events).sortedBy { e -> e.start }, status = it.status + (id to SourceStatus(clock.instant()))) }
            saveCache()
            log.info(LogCategory.SYSTEM, strings.get(R.string.cal_log_link_added, name))
            nudge.value++
            Result.success(name)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun removeSource(id: String) {
        val src = _state.value.source(id) ?: return
        secrets.put(KEY + id, null)
        homes.remove(id)
        val calIds = _state.value.config.calendars.filter { it.sourceId == id }.map { it.id }.toSet()
        updateConfig { cfg -> cfg.copy(sources = cfg.sources.filter { it.id != id }, calendars = cfg.calendars.filter { it.sourceId != id }) }
        _state.update { it.copy(events = it.events.filter { e -> e.calendarId !in calIds }, status = it.status - id) }
        saveCache()
        log.info(LogCategory.SYSTEM, strings.get(R.string.cal_log_removed, src.label))
    }

    fun setSourceEnabled(id: String, on: Boolean) {
        updateConfig { cfg -> cfg.copy(sources = cfg.sources.map { if (it.id == id) it.copy(enabled = on) else it }) }
        if (on) nudge.value++
    }

    fun setCalendarEnabled(id: String, on: Boolean) {
        updateConfig { cfg -> cfg.copy(calendars = cfg.calendars.map { if (it.id == id) it.copy(enabled = on) else it }) }
        if (on) nudge.value++ else {
            _state.update { it.copy(events = it.events.filter { e -> e.calendarId != id }) }
            saveCache()
        }
    }

    fun setCalendarTint(id: String, tint: Int?) =
        updateConfig { cfg -> cfg.copy(calendars = cfg.calendars.map { if (it.id == id) it.copy(tint = tint?.mod(PersonColors.COUNT)) else it }) }

    fun setCalendarPerson(id: String, personId: String?) =
        updateConfig { cfg -> cfg.copy(calendars = cfg.calendars.map { if (it.id == id) it.copy(personId = personId) else it }) }

    /** Neue Person mit der nächsten freien Farbe; gibt die Kennung zurück. */
    fun addPerson(name: String): String? {
        val n = name.trim().take(24).ifEmpty { return null }
        _state.value.config.people.firstOrNull { it.name.equals(n, true) }?.let { return it.id }
        val used = _state.value.config.people.map { it.color }.toSet()
        val color = (0 until PersonColors.COUNT).firstOrNull { it !in used } ?: (_state.value.config.people.size % PersonColors.COUNT)
        val id = UUID.randomUUID().toString()
        updateConfig { cfg -> cfg.copy(people = cfg.people + CalPerson(id, n, color)) }
        return id
    }

    fun removePerson(id: String) = updateConfig { cfg ->
        cfg.copy(people = cfg.people.filter { it.id != id }, calendars = cfg.calendars.map { if (it.personId == id) it.copy(personId = null) else it })
    }

    /** Werksreset / Übergabe: Konten, Links und Termine gehören den bisherigen Bewohnern. */
    fun clearAll() {
        _state.value.config.sources.forEach { secrets.put(KEY + it.id, null) }
        homes.clear()
        store.clear()
        runCatching { cacheFile?.delete() }
        _state.value = CalendarState()
    }

    // ---------- Geheimnisse ----------

    @Serializable
    private data class ICloudSecret(val u: String, val p: String)

    private fun icloudSecret(id: String): Pair<String, String>? = secrets.get(KEY + id)
        ?.let { runCatching { CalJson.json.decodeFromString(ICloudSecret.serializer(), String(it)) }.getOrNull() }?.let { it.u to it.p }

    private fun linkSecret(id: String): String? = secrets.get(KEY + id)?.let { String(it) }

    // ---------- Zwischenstand ----------

    @Serializable
    private data class CachedEvent(
        val k: String, val c: String, val t: String, val s: Long, val e: Long, val a: Boolean,
        val sd: String? = null, val ed: String? = null, val l: String? = null, val n: String? = null,
    )

    @Serializable
    private data class Cache(val at: Long, val events: List<CachedEvent>)

    private fun saveCache() {
        val f = cacheFile ?: return
        runCatching {
            val c = Cache(clock.millis(), _state.value.events.map {
                CachedEvent(it.key, it.calendarId, it.title, it.start.toEpochMilli(), it.end.toEpochMilli(), it.allDay, it.startDate?.toString(), it.endDate?.toString(), it.location, it.notes)
            })
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(CalJson.json.encodeToString(Cache.serializer(), c))
            tmp.renameTo(f)
        }
    }

    private fun loadCache() {
        val f = cacheFile?.takeIf { it.exists() } ?: return
        val c = runCatching { CalJson.json.decodeFromString(Cache.serializer(), f.readText()) }.getOrNull() ?: return
        val events = c.events.map {
            CalEvent(it.k, it.c, it.t, Instant.ofEpochMilli(it.s), Instant.ofEpochMilli(it.e), it.a, it.sd?.let(LocalDate::parse), it.ed?.let(LocalDate::parse), it.l, it.n)
        }
        _state.update { if (it.events.isEmpty()) it.copy(events = events) else it }
    }

    companion object {
        private const val KEY = "calendar."
        private const val POLL_MS = 15 * 60_000L
        const val WINDOW_DAYS = 60L

        /** webcal:// und http:// werden zu https:// – Kalender gibt es praktisch nur verschlüsselt. */
        fun normalizeLink(raw: String): String? {
            val t = raw.trim()
            val u = when {
                t.startsWith("webcals://", true) -> "https://" + t.substring(10)
                t.startsWith("webcal://", true) -> "https://" + t.substring(9)
                t.startsWith("http://", true) -> "https://" + t.substring(7)
                t.startsWith("https://", true) -> t
                else -> return null
            }
            val uri = runCatching { URI(u) }.getOrNull() ?: return null
            if (uri.host.isNullOrBlank() || u.length > 2_000) return null
            return u
        }

        /** Apple zeigt App-Passwörter als „abcd-efgh-ijkl-mnop“; mit Leerzeichen oder ohne Trennung eingetippt → so. */
        fun normalizeAppPassword(raw: String): String {
            val t = raw.trim()
            val m = Regex("^([a-zA-Z]{4})[ -]?([a-zA-Z]{4})[ -]?([a-zA-Z]{4})[ -]?([a-zA-Z]{4})$").find(t) ?: return t
            return m.groupValues.drop(1).joinToString("-") { it.lowercase() }
        }

        /** a•••@icloud.com */
        fun mask(appleId: String): String {
            val at = appleId.indexOf('@')
            return if (at > 1) appleId.take(1) + "•••" + appleId.substring(at) else appleId.take(1) + "•••"
        }

        fun isGoogle(host: String?) = host != null && (host == "calendar.google.com" || host.endsWith(".google.com"))
    }
}

/** Farben der Personen (pastell für Flächen auf dem Himmel, kräftig für Punkte auf Glas); „Alle“ lila. */
object PersonColors {
    const val COUNT = 8
    val fill = longArrayOf(0xFFFF9DBB, 0xFF86E3B0, 0xFFFFCF6E, 0xFF9FD0FF, 0xFFFFB37A, 0xFF7FDCD6, 0xFFD6A6F5, 0xFFC8D86B)
    val dot = longArrayOf(0xFFE9668F, 0xFF3FBF7A, 0xFFF0B23C, 0xFF4C9BE0, 0xFFF0894A, 0xFF2FB3AA, 0xFFA86BD6, 0xFF9AAA3A)
    const val ALL_FILL = 0xFFB9B3F5
    const val ALL_DOT = 0xFF9C93EE
}
