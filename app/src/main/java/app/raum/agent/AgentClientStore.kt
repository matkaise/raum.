package app.raum.agent

import android.annotation.SuppressLint
import android.content.Context
import app.raum.security.KeyValueStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.util.Base64
import java.util.UUID

/** Ein gekoppelter KI-Assistent. Vom Zugangsschlüssel liegt nur der SHA-256 vor, nie der Schlüssel selbst. */
@Serializable
data class AgentClient(
    val id: String,
    val name: String,
    val tokenHash: String,
    val createdAtMs: Long,
    val lastSeenAtMs: Long? = null,
    /** Darf Szenen sofort ausführen (Werkzeug run_scene) – ab Werk aus. */
    val mayRunScenes: Boolean = false,
)

/**
 * Gekoppelte KI-Assistenten (MCP). Der Zugang läuft bewusst nicht ab – er endet erst, wenn er am Panel getrennt wird,
 * bei Werksreset oder Übergabe.
 */
class AgentClientStore(
    private val store: KeyValueStore,
    private val clock: Clock = Clock.systemUTC(),
    private val random: SecureRandom = SecureRandom(),
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val _clients = MutableStateFlow(load())
    val clients: StateFlow<List<AgentClient>> = _clients.asStateFlow()

    private fun load(): List<AgentClient> = store.getString(KEY)
        ?.let { runCatching { json.decodeFromString(ListSerializer(AgentClient.serializer()), it) }.getOrNull() }
        .orEmpty()

    @Synchronized
    private fun save(list: List<AgentClient>) {
        store.putString(KEY, json.encodeToString(ListSerializer(AgentClient.serializer()), list))
        _clients.value = list
    }

    /** Neuer Assistent; das Token wird nur hier einmal herausgegeben. */
    @Synchronized
    fun add(name: String): Pair<AgentClient, String> {
        val token = newToken()
        val client = AgentClient(UUID.randomUUID().toString(), name.take(MAX_NAME), hash(token), clock.millis())
        save(_clients.value + client)
        return client to token
    }

    /** Neuer Schlüssel für einen bestehenden Assistenten (z. B. nach einem IP-Wechsel); der alte gilt sofort nicht mehr. */
    @Synchronized
    fun replaceToken(id: String): String? {
        val current = _clients.value.firstOrNull { it.id == id } ?: return null
        val token = newToken()
        save(_clients.value.map { if (it.id == id) current.copy(tokenHash = hash(token)) else it })
        return token
    }

    /** Prüft den Schlüssel gegen alle Assistenten – in konstanter Zeit je Eintrag. */
    fun authenticate(token: String?): AgentClient? {
        if (token.isNullOrBlank() || token.length > 200) return null
        val candidate = hash(token).toByteArray()
        var found: AgentClient? = null
        for (c in _clients.value) {
            if (MessageDigest.isEqual(candidate, c.tokenHash.toByteArray()) && found == null) found = c
        }
        return found
    }

    /** Merkt „zuletzt aktiv“ – höchstens einmal pro Minute auf den Datenträger. */
    @Synchronized
    fun touch(id: String) {
        val now = clock.millis()
        val c = _clients.value.firstOrNull { it.id == id } ?: return
        if (c.lastSeenAtMs != null && now - c.lastSeenAtMs < TOUCH_INTERVAL_MS) return
        save(_clients.value.map { if (it.id == id) it.copy(lastSeenAtMs = now) else it })
    }

    @Synchronized
    fun rename(id: String, name: String) {
        val n = name.trim().take(MAX_NAME).ifEmpty { return }
        save(_clients.value.map { if (it.id == id) it.copy(name = n) else it })
    }

    @Synchronized
    fun setMayRunScenes(id: String, allowed: Boolean) =
        save(_clients.value.map { if (it.id == id) it.copy(mayRunScenes = allowed) else it })

    @Synchronized
    fun remove(id: String) = save(_clients.value.filterNot { it.id == id })

    @Synchronized
    fun clearAll() {
        store.putString(KEY, null)
        _clients.value = emptyList()
    }

    /** Name für den nächsten Assistenten: „KI-Assistent“, „KI-Assistent 2“ … */
    fun nextName(base: String): String {
        val names = _clients.value.map { it.name }.toSet()
        if (base !in names) return base
        return (2..99).map { "$base $it" }.firstOrNull { it !in names } ?: base
    }

    private fun newToken(): String = TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(32).also(random::nextBytes))

    companion object {
        const val TOKEN_PREFIX = "raum_"
        const val MAX_NAME = 40
        private const val KEY = "agent_clients"
        private const val TOUCH_INTERVAL_MS = 60_000L

        fun hash(token: String): String = Base64.getEncoder()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(token.toByteArray()))
    }
}

/** Eigene Datei, damit Reset sie vollständig leeren kann. */
class AgentPrefsStore(context: Context, fileName: String = "raum_agents") : KeyValueStore {
    private val prefs = context.getSharedPreferences(fileName, Context.MODE_PRIVATE)
    override fun getString(key: String): String? = prefs.getString(key, null)

    @SuppressLint("ApplySharedPref")
    override fun putString(key: String, value: String?) {
        prefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.commit()
    }
}
