package app.raum.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

enum class PairingStatus { WAITING, APPROVED, DENIED, EXPIRED }

/** Eine Kopplungsanfrage aus dem Browser; [code] steht im Browser und am Panel. */
data class PairingRequest(
    val id: String,
    val code: String,
    val createdAt: Instant,
    val status: PairingStatus = PairingStatus.WAITING,
)

/** Was die Kopplungsseite nach der Freigabe einmal abholt. */
data class PairingGrant(val token: String, val clientName: String)

/**
 * Kopplungsfenster für KI-Assistenten. Es öffnet nur auf Tippen am Panel ([open]) und schließt nach [WINDOW] oder
 * sobald die Seite ihren Schlüssel abgeholt hat. Höchstens eine offene Anfrage; der Code (6 Ziffern) wird im Browser und
 * am Panel verglichen, die Anfrage-ID (128 bit) kennt nur der Browser, der sie gestellt hat.
 */
class AgentPairing(
    private val clients: AgentClientStore,
    private val clock: Clock = Clock.systemUTC(),
    private val random: SecureRandom = SecureRandom(),
) {
    /** Fenster offen bis; null = zu. */
    private val _openUntil = MutableStateFlow<Instant?>(null)
    val openUntil: StateFlow<Instant?> = _openUntil.asStateFlow()

    /** Offene Anfrage, die am Panel bestätigt werden muss. */
    private val _request = MutableStateFlow<PairingRequest?>(null)
    val request: StateFlow<PairingRequest?> = _request.asStateFlow()

    /** „Neu verbinden“: Schlüssel dieses Assistenten ersetzen statt einen neuen anzulegen. */
    private val _replacing = MutableStateFlow<String?>(null)
    val replacing: StateFlow<String?> = _replacing.asStateFlow()

    private var requestsInWindow = 0
    private var defaultName = "AI assistant"

    @Synchronized
    fun open(defaultName: String, replaceClientId: String? = null) {
        this.defaultName = defaultName
        _openUntil.value = clock.instant().plus(WINDOW)
        _replacing.value = replaceClientId
        _request.value = null
        requestsInWindow = 0
    }

    @Synchronized
    fun close() {
        _openUntil.value = null
        _request.value = null
        _replacing.value = null
    }

    fun isOpen(): Boolean = _openUntil.value?.let { clock.instant().isBefore(it) } == true

    /** Neue Anfrage aus dem Browser. null = Fenster zu oder zu viele Versuche. */
    @Synchronized
    fun startRequest(): PairingRequest? {
        expireIfNeeded()
        if (!isOpen() || requestsInWindow >= MAX_REQUESTS) return null
        // Eine neue Anfrage ersetzt eine noch offene (Seite neu geladen) – am Panel steht dann der neue Code
        if (_request.value?.status == PairingStatus.APPROVED) return null
        requestsInWindow++
        val req = PairingRequest(
            id = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also(random::nextBytes)),
            code = "%06d".format(random.nextInt(1_000_000)),
            createdAt = clock.instant(),
        )
        _request.value = req
        return req
    }

    /** Stand für den Browser; nach der Freigabe einmal mit Schlüssel, danach schließt das Fenster. */
    @Synchronized
    fun poll(id: String): Pair<PairingStatus, PairingGrant?>? {
        expireIfNeeded()
        val req = _request.value?.takeIf { it.id == id } ?: return null
        if (req.status == PairingStatus.APPROVED) {
            // Der Assistent entsteht erst, wenn die Seite den Schlüssel wirklich abholt – sonst bliebe ein Eintrag
            // ohne bekannten Schlüssel zurück
            val replaceId = _replacing.value
            val token = replaceId?.let { clients.replaceToken(it) }
            val g = if (token != null) {
                PairingGrant(token, clients.clients.value.first { it.id == replaceId }.name)
            } else {
                val (client, t) = clients.add(clients.nextName(defaultName))
                PairingGrant(t, client.name)
            }
            close()
            return PairingStatus.APPROVED to g
        }
        if (req.status == PairingStatus.DENIED) _request.value = null
        return req.status to null
    }

    /** Am Panel „Erlauben“. */
    @Synchronized
    fun approve(): Boolean {
        expireIfNeeded()
        val req = _request.value?.takeIf { it.status == PairingStatus.WAITING } ?: return false
        _request.value = req.copy(status = PairingStatus.APPROVED)
        return true
    }

    /** Am Panel „Ablehnen“. */
    @Synchronized
    fun deny() {
        _request.value = _request.value?.takeIf { it.status == PairingStatus.WAITING }?.copy(status = PairingStatus.DENIED)
    }

    /** Schließt ein abgelaufenes Fenster (regelmäßig vom Dienst aufgerufen). */
    @Synchronized
    fun expireIfNeeded() {
        val until = _openUntil.value ?: return
        if (!clock.instant().isBefore(until)) {
            // Eine erteilte, aber nicht abgeholte Freigabe verfällt mit dem Fenster
            close()
        }
    }

    companion object {
        val WINDOW: Duration = Duration.ofMinutes(10)
        private const val MAX_REQUESTS = 10
    }
}
