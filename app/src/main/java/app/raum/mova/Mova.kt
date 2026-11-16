package app.raum.mova

import app.raum.homeconnect.HcHttp
import app.raum.security.SecretStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.Clock

/**
 * MOVA-Saug- und Mähroboter über die Cloud der MOVAhome-App (gleiche Plattform wie Dreame, eigener Mandant).
 * Inoffiziell – MOVA dokumentiert sie nicht. Vorbilder (beide MIT): Tasshack/dreame-vacuum (Sauger) und
 * antondaubert/dreame-mower (Mäher). Befehle laufen im MiOT-Stil über Dienst/Eigenschaft (siid/piid) bzw. Aktion (aiid).
 */
enum class MovaKind { VACUUM, MOWER }

/** Was das Gerät gerade tut – aus den Zustandscodes beider Gerätearten zusammengefasst. */
enum class MovaActivity {
    /** Saugt, wischt oder mäht */
    WORKING,
    PAUSED,
    RETURNING,
    CHARGING,
    /** In der Station, voll geladen */
    DOCKED,
    /** Station arbeitet: Mopp waschen/trocknen, entleeren, Wasser wechseln */
    STATION,
    /** Steht bereit außerhalb der Station */
    IDLE,
    MAPPING,
    UPDATING,
    ERROR,
    UNKNOWN,
}

/** Reinigungsart des Saugers (Werte wie in der App). */
enum class CleaningMode(val code: Int) { SWEEP(0), MOP(1), SWEEP_AND_MOP(2), MOP_AFTER_SWEEP(3) }

/** Saugstärke (4:4). */
enum class SuctionLevel(val code: Int) { QUIET(0), STANDARD(1), STRONG(2), TURBO(3) }

data class MovaDevice(
    val did: String,
    val model: String,
    val name: String,
    val kind: MovaKind,
    /** Erste Stufe des Gerätehosts („10000“) – Teil der Befehlsadresse */
    val hostPrefix: String = "",
    val online: Boolean = true,
    val battery: Int? = null,
    /** 3:2 – 1 lädt, 2 lädt nicht, 3 voll, 5 auf dem Weg zur Station */
    val charging: Int? = null,
    /** 2:1 – Gerätezustand */
    val state: Int? = null,
    /** 2:2 – Fehlercode, 0 = keiner */
    val error: Int? = null,
    // Nur Sauger
    val suction: Int? = null,
    /** 4:5 – Wassermenge (1–3) */
    val water: Int? = null,
    /** Station und Verschleiß, siehe [MovaProps.EXTRA] */
    val extra: Map<Pair<Int, Int>, Int> = emptyMap(),
    /** 4:23 – roh; bei Geräten mit Waschstation mehrere Werte in einer Zahl, siehe [cleaningMode] */
    val cleaningModeRaw: Int? = null,
    /** 4:2 – Minuten der laufenden/letzten Reinigung */
    val cleaningMinutes: Int? = null,
    /** 4:3 – m² der laufenden/letzten Reinigung */
    val cleanedArea: Int? = null,
) {
    val id: String get() = "$PREFIX$did"
    val activity: MovaActivity get() = if (kind == MovaKind.VACUUM) vacuumActivity(state, charging) else mowerActivity(state, charging)
    val hasError: Boolean get() = (error ?: 0) != 0 || activity == MovaActivity.ERROR
    /** Ein Auftrag ist offen (läuft oder pausiert) – „Start“ setzt ihn fort statt neu zu beginnen. */
    val taskOpen: Boolean get() = activity == MovaActivity.WORKING || activity == MovaActivity.PAUSED
    val cleaningMode: CleaningMode? get() = cleaningModeRaw?.let { decodeCleaningMode(it) }
    private fun x(p: Pair<Int, Int>) = extra[p]
    /** Station wäscht (1) oder trocknet (2) den Mopp, sonst 0 */
    val station: Int get() = x(MovaProps.SELF_WASH)?.takeIf { it == 1 || it == 2 } ?: 0
    val dryingPercent: Int? get() = x(MovaProps.DRYING_PROGRESS)?.takeIf { station == 2 && it in 1..100 }
    /** Probleme an der Station, die man selbst beheben muss */
    val stationProblems: List<StationProblem> get() = buildList {
        when (x(MovaProps.CLEAN_WATER)) { 1 -> add(StationProblem.CLEAN_TANK_MISSING); 2 -> add(StationProblem.CLEAN_WATER_EMPTY) }
        if (x(MovaProps.DIRTY_WATER) == 1) add(StationProblem.DIRTY_WATER_FULL)
        when (x(MovaProps.DUST_BAG)) { 1 -> add(StationProblem.DUST_BAG_MISSING); 2 -> add(StationProblem.DUST_BAG_CHECK) }
        if (x(MovaProps.DETERGENT) == 2) add(StationProblem.DETERGENT_LOW)
    }
    /** Verschleißteile mit höchstens 10 % Rest (Teil → Rest in %) */
    val partsDue: List<Pair<WearPart, Int>> get() = WearPart.entries.mapNotNull { p -> x(p.prop)?.takeIf { it in 0..10 }?.let { p to it } }

    /** Mäher: Laden wegen Akkutemperatur pausiert (+1 zu warm, -1 zu kalt, 0 nein). */
    val chargePausedTemp: Int get() = if (kind == MovaKind.MOWER) when (state) { 15 -> 1; 16 -> -1; else -> 0 } else 0
    val suctionLevel: SuctionLevel? get() = suction?.let { s -> SuctionLevel.entries.firstOrNull { it.code == s } }

    companion object {
        const val PREFIX = "mova:"
        fun kindOf(model: String): MovaKind? = when {
            ".vacuum." in model -> MovaKind.VACUUM
            ".mower." in model -> MovaKind.MOWER
            else -> null
        }
    }
}

/** Sauger 2:1 (DreameVacuumState). */
internal fun vacuumActivity(state: Int?, charging: Int?): MovaActivity = when (state) {
    null, -1 -> MovaActivity.UNKNOWN
    1, 7, 12, 15, 23, 25, 26, 27, 37, 38 -> MovaActivity.WORKING
    3, 21, 36 -> MovaActivity.PAUSED
    4 -> MovaActivity.ERROR
    5, 10, 17, 18, 28, 31 -> MovaActivity.RETURNING
    6, 24 -> MovaActivity.CHARGING
    13 -> MovaActivity.DOCKED
    8, 9, 16, 19, 20, 22, 29, 30, 32, 33, 34, 35 -> MovaActivity.STATION
    11 -> MovaActivity.MAPPING
    14 -> MovaActivity.UPDATING
    2 -> docked(charging)
    else -> MovaActivity.UNKNOWN
}

/** Mäher 2:1 (DeviceStatus der Mäher-Integration). */
internal fun mowerActivity(state: Int?, charging: Int?): MovaActivity = when (state) {
    null -> MovaActivity.UNKNOWN
    1 -> MovaActivity.WORKING
    3, 75 -> MovaActivity.PAUSED
    4 -> MovaActivity.ERROR
    5 -> MovaActivity.RETURNING
    6 -> MovaActivity.CHARGING
    // 15/16: Laden pausiert, Akku zu warm/kalt – steht in der Station, lädt aber nicht
    13, 15, 16 -> MovaActivity.DOCKED
    11 -> MovaActivity.MAPPING
    14 -> MovaActivity.UPDATING
    0, 2 -> docked(charging)
    else -> MovaActivity.UNKNOWN
}

/** „Bereit“ heißt in der Station oder irgendwo – das sagt der Ladezustand. */
private fun docked(charging: Int?) = when (charging) {
    1 -> MovaActivity.CHARGING
    3 -> MovaActivity.DOCKED
    else -> MovaActivity.IDLE
}

/**
 * 4:23 bei Saugern mit Waschstation: unterstes Byte Reinigungsart, darüber Selbstreinigung u. a. Bei Geräten mit
 * hebbaren Mopps (V70 und neuer) sind „Saugen“ (2) und „Saugen und Wischen“ (0) vertauscht. Kleine Werte ohne
 * Zusatzbytes sind die einfache Form älterer Geräte.
 */
internal fun decodeCleaningMode(raw: Int): CleaningMode? {
    val grouped = raw > 0xFF
    val v = if (grouped) raw and 0x03 else raw
    val code = if (grouped) when (v) { 0 -> 2; 2 -> 0; else -> v } else v
    return CleaningMode.entries.firstOrNull { it.code == code }
}

/** Gegenstück zu [decodeCleaningMode]: Zusatzbytes bleiben, wie sie sind. */
internal fun encodeCleaningMode(current: Int?, mode: CleaningMode): Int {
    if (current == null || current <= 0xFF) return mode.code
    val v = when (mode.code) { 2 -> 0; 0 -> 2; else -> mode.code }
    return (current and 0x03.inv()) or v
}

enum class StationProblem { CLEAN_WATER_EMPTY, CLEAN_TANK_MISSING, DIRTY_WATER_FULL, DUST_BAG_MISSING, DUST_BAG_CHECK, DETERGENT_LOW }

enum class WearPart(val prop: Pair<Int, Int>) {
    MAIN_BRUSH(9 to 2), SIDE_BRUSH(10 to 2), FILTER(11 to 1), SENSOR(16 to 1), MOP_PAD(18 to 1)
}

class MovaException(val kind: Kind, val detail: String? = null) : Exception(detail ?: kind.name) {
    enum class Kind { AUTH, NETWORK, OFFLINE, REJECTED }
}

/** Regionen der MOVA-Cloud; das Konto liegt in genau einer. */
enum class MovaRegion(val code: String) { EU("eu"), US("us"), SG("sg"), CN("cn") }

// ---------------------------------------------------------------------------------------------
// Protokoll
// ---------------------------------------------------------------------------------------------

internal object MovaProtocol {
    /** Kennungen der MOVAhome-App (öffentlich in den Vorbild-Projekten). */
    const val HOST = ".iot.mova-tech.com:13267"
    const val SALT = "RAylYC%fmSKp7%Tq"
    const val USER_AGENT = "Mova_Smarthome/1.5.59 (iPhone; iOS 16.0; Scale/3.00)"
    const val BASIC_AUTH = "Basic ZHJlYW1lX2FwcHYxOkFQXmR2QHpAU1FZVnhOODg="
    const val TENANT = "000002"
    const val RLC_CN = "1c80b3787b2266776bcdc481f37d8fa42ba10a30af81a6df-1"
    const val TOKEN_PATH = "/dreame-auth/oauth/token"
    const val DEVICES_PATH = "dreame-user-iot/iotuserbind/device/listV2"

    fun baseUrl(region: String) = "https://$region$HOST"
    fun commandPath(hostPrefix: String) = "dreame-iot-com${if (hostPrefix.isNotEmpty()) "-$hostPrefix" else ""}/device/sendCommand"

    fun md5(s: String): String = MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    fun passwordBody(username: String, password: String) =
        "platform=IOS&scope=all&grant_type=password&username=${enc(username)}&password=${md5(password + SALT)}&type=account"

    fun refreshBody(refresh: String) = "platform=IOS&scope=all&grant_type=refresh_token&refresh_token=${enc(refresh)}"

    fun headers(region: String, tenant: String?, access: String? = null): Map<String, String> = buildMap {
        put("Accept", "*/*")
        put("Accept-Language", "en-US;q=0.8")
        put("User-Agent", USER_AGENT)
        put("Authorization", BASIC_AUTH)
        put("Tenant-Id", tenant ?: TENANT)
        if (region == "cn") put("Dreame-Rlc", RLC_CN)
        access?.let { put("Dreame-Auth", it) }
    }
}

/** Eigenschaften, die raum. abfragt: (siid, piid). */
internal object MovaProps {
    val STATE = 2 to 1
    val ERROR = 2 to 2
    val BATTERY = 3 to 1
    val CHARGING = 3 to 2
    val CLEANING_TIME = 4 to 2
    val CLEANED_AREA = 4 to 3
    val SUCTION = 4 to 4
    val WATER = 4 to 5
    val CLEANING_MODE = 4 to 23
    /** Station und Verschleiß (Sauger mit Station); was ein Gerät nicht kennt, kommt mit Fehlercode zurück und fällt weg */
    val SELF_WASH = 4 to 25
    val DRYING_PROGRESS = 4 to 64
    val MAIN_BRUSH = 9 to 2
    val SIDE_BRUSH = 10 to 2
    val FILTER = 11 to 1
    val SENSOR = 16 to 1
    val MOP_PAD = 18 to 1
    val CLEAN_WATER = 27 to 1
    val DIRTY_WATER = 27 to 2
    val DUST_BAG = 27 to 3
    val DETERGENT = 27 to 4
    val EXTRA = listOf(SELF_WASH, DRYING_PROGRESS, MAIN_BRUSH, SIDE_BRUSH, FILTER, SENSOR, MOP_PAD, CLEAN_WATER, DIRTY_WATER, DUST_BAG, DETERGENT)

    fun forKind(kind: MovaKind) = when (kind) {
        MovaKind.VACUUM -> listOf(STATE, ERROR, BATTERY, CHARGING, CLEANING_TIME, CLEANED_AREA, SUCTION, WATER, CLEANING_MODE) + EXTRA
        MovaKind.MOWER -> listOf(STATE, ERROR, BATTERY, CHARGING)
    }
}

/** Befehle als (siid, aiid) mit optionalem „in“. */
internal enum class MovaAction(val siid: Int, val aiid: Int) {
    VACUUM_START(2, 1), VACUUM_PAUSE(2, 2), VACUUM_DOCK(3, 1), VACUUM_STOP(4, 2), VACUUM_CUSTOM(4, 1),
    MOWER_START(5, 1), MOWER_STOP(5, 2), MOWER_DOCK(5, 3), MOWER_PAUSE(5, 4),
    /** Mäher fortsetzen: Aufgabe {m:'a', p:0, o:5} über 2:50 */
    MOWER_TASK(2, 50),
}

object MovaJson {
    val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun JsonElement?.obj() = this as? JsonObject
    private fun JsonElement?.arr() = this as? JsonArray
    private fun JsonElement?.str() = (this as? JsonPrimitive)?.contentOrNull
    private fun JsonElement?.int() = (this as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.toDoubleOrNull()?.toInt() }

    /** Antwort von listV2 → Sauger und Mäher (andere Dreame-Geräte bleiben außen vor). */
    fun devices(body: String): List<MovaDevice> {
        val root = runCatching { json.parseToJsonElement(body).obj() }.getOrNull() ?: return emptyList()
        val records = root["data"].obj()?.get("page").obj()?.get("records").arr() ?: return emptyList()
        return records.mapNotNull { r ->
            val o = r.obj() ?: return@mapNotNull null
            val did = o["did"].str() ?: return@mapNotNull null
            val model = o["model"].str() ?: return@mapNotNull null
            val kind = MovaDevice.kindOf(model) ?: return@mapNotNull null
            val name = o["customName"].str()?.takeIf { it.isNotBlank() }
                ?: o["deviceInfo"].obj()?.get("displayName").str()?.takeIf { it.isNotBlank() }
                ?: model
            val online = (o["online"] as? JsonPrimitive)?.let { it.booleanOrNull ?: (it.int() == 1) } ?: true
            MovaDevice(
                did = did, model = model, name = name, kind = kind,
                hostPrefix = o["bindDomain"].str()?.substringBefore('.').orEmpty(), online = online,
                battery = o["battery"].int(),
            )
        }
    }

    /** Fehlercode der Cloud (0 = in Ordnung). */
    fun code(body: String?): Int? = runCatching { json.parseToJsonElement(body.orEmpty()).obj()?.get("code").int() }.getOrNull()

    fun message(body: String?): String? = runCatching {
        val o = json.parseToJsonElement(body.orEmpty()).obj()
        o?.get("msg").str() ?: o?.get("error_description").str()
    }.getOrNull()

    fun commandBody(did: String, id: Int, method: String, params: JsonElement): String = json.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            put("did", did); put("id", id)
            put("data", buildJsonObject { put("did", did); put("id", id); put("method", method); put("params", params) })
        },
    )

    fun getProperties(did: String, props: List<Pair<Int, Int>>): JsonArray = buildJsonArray {
        props.forEach { (s, p) -> add(buildJsonObject { put("did", did); put("siid", s); put("piid", p) }) }
    }

    fun setProperty(did: String, siid: Int, piid: Int, value: Int): JsonArray = buildJsonArray {
        add(buildJsonObject { put("did", did); put("siid", siid); put("piid", piid); put("value", value) })
    }

    internal fun action(did: String, a: MovaAction, input: JsonArray = JsonArray(emptyList())): JsonObject =
        buildJsonObject { put("did", did); put("siid", a.siid); put("aiid", a.aiid); put("in", input) }

    /** Antwort auf get_properties → (siid, piid) → Wert; Einträge mit Fehlercode fehlen. */
    fun properties(body: String): Map<Pair<Int, Int>, Int> {
        val result = runCatching { json.parseToJsonElement(body).obj()?.get("data").obj()?.get("result").arr() }.getOrNull() ?: return emptyMap()
        return result.mapNotNull { e ->
            val o = e.obj() ?: return@mapNotNull null
            if ((o["code"].int() ?: 0) != 0) return@mapNotNull null
            val s = o["siid"].int() ?: return@mapNotNull null
            val p = o["piid"].int() ?: return@mapNotNull null
            val v = o["value"].int() ?: return@mapNotNull null
            (s to p) to v
        }.toMap()
    }

    /** Neue Geräteliste über den bekannten Stand legen: Name, Host, online neu – Zustand bleibt bis zur nächsten Abfrage. */
    fun merge(old: MovaDevice, fresh: MovaDevice): MovaDevice = old.copy(
        name = fresh.name, model = fresh.model, kind = fresh.kind, hostPrefix = fresh.hostPrefix, online = fresh.online,
        battery = fresh.battery ?: old.battery,
    )

    fun apply(d: MovaDevice, v: Map<Pair<Int, Int>, Int>): MovaDevice = d.copy(
        state = v[MovaProps.STATE] ?: d.state,
        error = v[MovaProps.ERROR] ?: d.error,
        battery = v[MovaProps.BATTERY] ?: d.battery,
        charging = v[MovaProps.CHARGING] ?: d.charging,
        cleaningMinutes = v[MovaProps.CLEANING_TIME] ?: d.cleaningMinutes,
        cleanedArea = v[MovaProps.CLEANED_AREA] ?: d.cleanedArea,
        suction = v[MovaProps.SUCTION] ?: d.suction,
        water = v[MovaProps.WATER] ?: d.water,
        extra = d.extra + v.filterKeys { it in MovaProps.EXTRA },
        cleaningModeRaw = v[MovaProps.CLEANING_MODE] ?: d.cleaningModeRaw,
    )
}

// ---------------------------------------------------------------------------------------------
// Anmeldung
// ---------------------------------------------------------------------------------------------

/**
 * Anmeldung bei der MOVA-Cloud mit E-Mail und Passwort des MOVAhome-Kontos. Eine Login-Seite gibt es nicht; das
 * Passwort geht einmal (als MD5 mit Salz, wie die App) an MOVA und wird nicht gespeichert. Gespeichert wird nur das
 * Refresh-Token, verschlüsselt im Keystore. Läuft es ab, muss man sich neu anmelden.
 */
class MovaAuth(private val secrets: SecretStore, private val http: HcHttp, private val clock: Clock = Clock.systemUTC()) {
    @Serializable
    internal data class Session(val refresh: String, val region: String, val tenant: String? = null, val account: String? = null)

    private val lock = Mutex()
    @Volatile private var session: Session? = secrets.get(KEY)?.let { runCatching { MovaJson.json.decodeFromString(Session.serializer(), String(it)) }.getOrNull() }
    @Volatile private var access: String? = null
    @Volatile private var expiresAtMs = 0L
    @Volatile var needsReauth = false
        private set

    val signedIn: Boolean get() = session != null
    val region: String get() = session?.region ?: MovaRegion.EU.code
    val tenant: String? get() = session?.tenant
    /** Angezeigter Kontoname (E-Mail) */
    val account: String? get() = session?.account

    private fun save(s: Session?) {
        session = s
        secrets.put(KEY, s?.let { MovaJson.json.encodeToString(Session.serializer(), it).toByteArray() })
    }

    private fun store(body: String?, region: String, account: String?) {
        val o = runCatching { MovaJson.json.parseToJsonElement(body.orEmpty()) as JsonObject }.getOrNull()
            ?: throw MovaException(MovaException.Kind.AUTH, "no token response")
        fun s(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull
        val token = s("access_token") ?: throw MovaException(MovaException.Kind.AUTH, MovaJson.message(body) ?: "no access_token")
        val refresh = s("refresh_token") ?: session?.refresh ?: throw MovaException(MovaException.Kind.AUTH, "no refresh_token")
        access = token
        // etwas Luft lassen, damit kein Befehl mit einem gerade ablaufenden Token losgeht
        expiresAtMs = clock.millis() + ((s("expires_in")?.toLongOrNull() ?: 3600) - 120).coerceAtLeast(60) * 1000
        save(Session(refresh, s("region")?.takeIf { it.isNotBlank() }?.lowercase() ?: region, s("tenant_id") ?: session?.tenant, account ?: session?.account))
        needsReauth = false
    }

    private fun post(region: String, body: String) = http.request(
        "POST", MovaProtocol.baseUrl(region) + MovaProtocol.TOKEN_PATH,
        MovaProtocol.headers(region, session?.tenant), body, "application/x-www-form-urlencoded",
    )

    /** Einmalig mit E-Mail und Passwort anmelden. */
    suspend fun signIn(username: String, password: String, region: MovaRegion) = withContext(Dispatchers.IO) {
        lock.withLock {
            val r = post(region.code, MovaProtocol.passwordBody(username.trim(), password))
            when {
                r.code in 200..299 -> store(r.body, region.code, username.trim())
                r.code in 400..403 -> throw MovaException(MovaException.Kind.AUTH, MovaJson.message(r.body) ?: "HTTP ${r.code}")
                else -> throw MovaException(MovaException.Kind.NETWORK, "HTTP ${r.code}")
            }
        }
    }

    suspend fun accessToken(force: Boolean = false): String {
        val cur = access
        if (!force && cur != null && clock.millis() < expiresAtMs) return cur
        return lock.withLock {
            val again = access
            if (!force && again != null && again != cur && clock.millis() < expiresAtMs) return@withLock again
            val s = session ?: throw MovaException(MovaException.Kind.AUTH, "not signed in")
            val r = withContext(Dispatchers.IO) { post(s.region, MovaProtocol.refreshBody(s.refresh)) }
            when {
                r.code in 200..299 -> { store(r.body, s.region, null); access!! }
                r.code in 400..403 -> { needsReauth = true; throw MovaException(MovaException.Kind.AUTH, MovaJson.message(r.body) ?: "HTTP ${r.code}") }
                else -> throw MovaException(MovaException.Kind.NETWORK, "HTTP ${r.code}")
            }
        }
    }

    fun signOut() { save(null); access = null; expiresAtMs = 0; needsReauth = false }

    private companion object { const val KEY = "mova_session" }
}

// ---------------------------------------------------------------------------------------------
// Zugang: Cloud und Demo
// ---------------------------------------------------------------------------------------------

interface MovaBackend {
    suspend fun devices(): List<MovaDevice>
    /** Zustand eines Geräts frisch abfragen. */
    suspend fun refresh(device: MovaDevice): MovaDevice
    suspend fun start(device: MovaDevice)
    suspend fun pause(device: MovaDevice)
    suspend fun dock(device: MovaDevice)
    suspend fun stop(device: MovaDevice)
    suspend fun setSuction(device: MovaDevice, level: SuctionLevel)
    suspend fun setCleaningMode(device: MovaDevice, mode: CleaningMode)
    suspend fun cleanRooms(device: MovaDevice, rooms: List<Int>) {}
    suspend fun mowZones(device: MovaDevice, zones: List<Int>) {}
    /** Karte des Geräts (Sauger: Rasterbild mit Räumen, Mäher: Zonen als Polygone); null, wenn keine da ist. */
    suspend fun map(device: MovaDevice): MovaMap? = null
}

class MovaCloudBackend(
    private val auth: MovaAuth,
    private val http: HcHttp,
    /** Nur im Debug-Build: Rohdaten der Karten zum Nachschärfen des Dekoders (bleibt auf dem Gerät). */
    private val debugDir: java.io.File? = null,
) : MovaBackend {
    /** Die Cloud ordnet Antworten über die laufende Nummer zu – nie zwei Befehle gleichzeitig. */
    private val sendLock = Mutex()
    private var nextId = (1..100).random()

    private suspend fun call(path: String, body: String?): String = withContext(Dispatchers.IO) {
        // Die Cloud verlangt den JSON-Typ auch bei Anfragen ohne Inhalt (Geräteliste) – sonst Fehler 10003
        suspend fun once(force: Boolean) = http.request(
            "POST", "${MovaProtocol.baseUrl(auth.region)}/$path",
            MovaProtocol.headers(auth.region, auth.tenant, auth.accessToken(force)) + ("Content-Type" to "application/json"), body, "application/json",
        )
        var r = once(false)
        if (r.code == 401) r = once(true)
        when {
            r.code in 200..299 -> r.body.orEmpty()
            r.code == 401 -> throw MovaException(MovaException.Kind.AUTH, "HTTP 401")
            r.code >= 500 -> throw MovaException(MovaException.Kind.NETWORK, "HTTP ${r.code}")
            else -> throw MovaException(MovaException.Kind.REJECTED, "HTTP ${r.code} ${MovaJson.message(r.body).orEmpty()}")
        }
    }

    private suspend fun send(d: MovaDevice, method: String, params: JsonElement): String = sendLock.withLock {
        val id = nextId++
        val body = call(MovaProtocol.commandPath(d.hostPrefix), MovaJson.commandBody(d.did, id, method, params))
        when (val code = MovaJson.code(body)) {
            null, 0 -> body
            80001 -> throw MovaException(MovaException.Kind.OFFLINE, MovaJson.message(body))
            else -> throw MovaException(MovaException.Kind.REJECTED, "$code ${MovaJson.message(body).orEmpty()}".trim())
        }
    }

    override suspend fun devices(): List<MovaDevice> {
        val body = call(MovaProtocol.DEVICES_PATH, null)
        val code = MovaJson.code(body)
        if (code != null && code != 0) throw MovaException(MovaException.Kind.REJECTED, "$code ${MovaJson.message(body).orEmpty()}".trim())
        val list = MovaJson.devices(body)
        // Fürs Nachschärfen der Zuordnung: welche Modelle das Konto hat (keine Kennungen, keine Namen)
        runCatching { android.util.Log.i("Mova", "devices: ${list.joinToString { "${it.model} online=${it.online}" }}") }
        return list
    }

    override suspend fun refresh(device: MovaDevice): MovaDevice {
        if (!device.online) return device
        val body = send(device, "get_properties", MovaJson.getProperties(device.did, MovaProps.forKind(device.kind)))
        val values = MovaJson.properties(body)
        runCatching { android.util.Log.d("Mova", "${device.model}: ${values.entries.joinToString { "${it.key.first}:${it.key.second}=${it.value}" }}") }
        return MovaJson.apply(device, values)
    }

    private suspend fun act(d: MovaDevice, a: MovaAction, input: JsonArray = JsonArray(emptyList())) {
        send(d, "action", MovaJson.action(d.did, a, input))
    }

    override suspend fun start(device: MovaDevice) = when (device.kind) {
        MovaKind.VACUUM -> act(device, MovaAction.VACUUM_START)
        MovaKind.MOWER ->
            if (device.activity == MovaActivity.PAUSED) act(device, MovaAction.MOWER_TASK, buildJsonArray { add(buildJsonObject { put("m", "a"); put("p", 0); put("o", 5) }) })
            else act(device, MovaAction.MOWER_START)
    }

    override suspend fun pause(device: MovaDevice) = act(device, if (device.kind == MovaKind.VACUUM) MovaAction.VACUUM_PAUSE else MovaAction.MOWER_PAUSE)
    override suspend fun dock(device: MovaDevice) = act(device, if (device.kind == MovaKind.VACUUM) MovaAction.VACUUM_DOCK else MovaAction.MOWER_DOCK)
    override suspend fun stop(device: MovaDevice) = act(device, if (device.kind == MovaKind.VACUUM) MovaAction.VACUUM_STOP else MovaAction.MOWER_STOP)

    /** Räume reinigen: 4:1 mit Status 18 (Raumreinigung) und {selects:[[Raum, Durchgänge, Saugstärke, Wasser, 1]]}. */
    override suspend fun cleanRooms(device: MovaDevice, rooms: List<Int>) {
        val fan = device.suction ?: 1
        val water = device.water ?: 2
        val selects = rooms.joinToString(",", "[", "]") { "[$it,1,$fan,$water,1]" }
        act(device, MovaAction.VACUUM_CUSTOM, buildJsonArray {
            add(buildJsonObject { put("piid", 1); put("value", 18) })
            add(buildJsonObject { put("piid", 10); put("value", "{\"selects\":$selects}") })
        })
    }

    /** Zonen mähen: Aufgabe {m:'a', p:0, o:102, d:{region:[…]}} über 2:50. */
    override suspend fun mowZones(device: MovaDevice, zones: List<Int>) {
        act(device, MovaAction.MOWER_TASK, buildJsonArray {
            add(buildJsonObject { put("m", "a"); put("p", 0); put("o", 102); put("d", buildJsonObject { put("region", JsonArray(zones.map { JsonPrimitive(it) })) }) })
        })
    }

    override suspend fun setSuction(device: MovaDevice, level: SuctionLevel) {
        val (s, p) = MovaProps.SUCTION
        send(device, "set_properties", MovaJson.setProperty(device.did, s, p, level.code))
    }

    override suspend fun setCleaningMode(device: MovaDevice, mode: CleaningMode) {
        val (s, p) = MovaProps.CLEANING_MODE
        send(device, "set_properties", MovaJson.setProperty(device.did, s, p, encodeCleaningMode(device.cleaningModeRaw, mode)))
    }

    // --- Karten ---------------------------------------------------------------------------------

    private fun dump(name: String, bytes: ByteArray) {
        val dir = debugDir ?: return
        runCatching { dir.mkdirs(); java.io.File(dir, name).writeBytes(bytes) }
    }

    override suspend fun map(device: MovaDevice): MovaMap? = when (device.kind) {
        MovaKind.VACUUM -> vacuumMap(device)
        MovaKind.MOWER -> mowerMap(device)
    }

    /**
     * Sauger: Karte anfordern (Aktion 6:1, „I“-Bild), das Gerät legt sie als Datei in der Cloud ab und nennt deren Namen
     * (6:3, „Name,Schlüssel“). Download über eine kurzlebige Adresse, dann entschlüsseln und entpacken.
     */
    private suspend fun vacuumMap(d: MovaDevice): MovaMap? {
        val request = buildJsonArray { add(buildJsonObject { put("piid", 2); put("value", """{"req_type":1,"frame_type":"I","force_type":1}""") }) }
        val body = send(d, "action", buildJsonObject { put("did", d.did); put("siid", 6); put("aiid", 1); put("in", request) })
        val out = runCatching {
            (MovaJson.json.parseToJsonElement(body) as JsonObject)["data"].let { it as JsonObject }["result"].let { it as JsonObject }["out"] as JsonArray
        }.getOrNull()
        val values = out?.mapNotNull { e -> (e as? JsonObject)?.let { o -> ((o["piid"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null) to (o["value"] as? JsonPrimitive)?.contentOrNull } }?.toMap().orEmpty()
        runCatching { android.util.Log.d("Mova", "map request: piids ${values.keys}") }
        var objectName = values[3]?.takeIf { it.isNotBlank() }
        var raw: String? = values[1]?.takeIf { it.isNotBlank() }
        values[13]?.takeIf { raw == null && objectName == null && it.isNotBlank() }?.split(",")?.let { v ->
            if (v[0] == "0") raw = v.getOrNull(1) else objectName = v.drop(1).joinToString(",")
        }
        var key: String? = null
        if (raw == null && objectName != null) {
            val name = objectName!!.substringBefore(',')
            key = objectName!!.substringAfter(',', "").ifBlank { null }
            val urlBody = call(
                "dreame-user-iot/iotfile/getDownloadUrl",
                MovaJson.json.encodeToString(JsonObject.serializer(), buildJsonObject {
                    put("did", d.did); put("model", d.model); put("filename", name); put("region", auth.region)
                }),
            )
            val url = runCatching { ((MovaJson.json.parseToJsonElement(urlBody) as JsonObject)["data"] as JsonPrimitive).content }.getOrNull()
                ?: return null.also { runCatching { android.util.Log.w("Mova", "map url: ${MovaJson.code(urlBody)} ${MovaJson.message(urlBody)}") } }
            val file = withContext(Dispatchers.IO) { http.request("GET", url, mapOf("Accept" to "*/*")) }
            if (file.code !in 200..299) return null.also { runCatching { android.util.Log.w("Mova", "map download HTTP ${file.code}") } }
            raw = file.body
        } else if (raw != null && raw!!.contains(',')) {
            key = raw!!.substringAfter(','); raw = raw!!.substringBefore(',')
        }
        val text = raw ?: return null
        dump("vacuum_raw.txt", text.toByteArray())
        val bytes = MovaMapDecoder.unpackVacuum(text, key, MovaMapDecoder.ivFor(d.model)) ?: return null.also {
            runCatching { android.util.Log.w("Mova", "map decode failed (key=${key != null}, len=${text.length})") }
        }
        dump("vacuum_map.bin", bytes)
        return MovaMapDecoder.parseVacuum(bytes).also { m ->
            runCatching { android.util.Log.d("Mova", "vacuum map: ${m?.width}x${m?.height} rooms=${m?.rooms?.size}") }
        }
    }

    /** Mäher: Kopie der Karten in den Gerätedaten der Cloud (MAP.0 … MAP.n), dazu Position und Station vom Gerät. */
    private suspend fun mowerMap(d: MovaDevice): MovaMap? {
        val body = call(
            "dreame-user-iot/iotuserdata/getDeviceData",
            MovaJson.json.encodeToString(JsonObject.serializer(), buildJsonObject { put("did", d.did); put("model", JsonArray(emptyList())) }),
        )
        dump("mower_batch.json", body.toByteArray())
        val data = runCatching { (MovaJson.json.parseToJsonElement(body) as JsonObject)["data"] as JsonObject }.getOrNull() ?: return null
        val strings = data.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }.toMap()
        val maps = MovaMapDecoder.parseMowerBatch(strings)
        if (maps.isEmpty()) return null
        val current = runCatching { MovaMapDecoder.currentMowerMap(mowerTask(d, "MAPL")) }.getOrNull()
        val map = maps.firstOrNull { it.index == current } ?: maps.first()
        val pos = runCatching { mowerTask(d, "MPOS") }.getOrNull()
        val dock = runCatching { mowerTask(d, "DOCK") }.getOrNull()
        pos?.let { dump("mower_pos.json", it.toString().toByteArray()) }
        dock?.let { dump("mower_dock.json", it.toString().toByteArray()) }
        runCatching { android.util.Log.d("Mova", "mower map: ${maps.size} maps, current=$current, zones=${map.zones.size} pos=$pos dock=$dock") }
        return MovaMapDecoder.withMowerPose(map, pos, dock)
    }

    /** Abfrage über 2:50 ({m:'g', t:…}) → „d“ der Antwort. */
    private suspend fun mowerTask(d: MovaDevice, t: String): JsonElement? {
        val body = send(d, "action", MovaJson.action(d.did, MovaAction.MOWER_TASK, buildJsonArray { add(buildJsonObject { put("m", "g"); put("t", t) }) }))
        val out = runCatching { ((MovaJson.json.parseToJsonElement(body) as JsonObject)["data"] as JsonObject)["result"] as JsonObject }.getOrNull()?.get("out") as? JsonArray
        return out?.firstNotNullOfOrNull { (it as? JsonObject)?.get("d") }
    }
}
