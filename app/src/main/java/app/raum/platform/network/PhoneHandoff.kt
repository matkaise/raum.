package app.raum.platform.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Verschlüsselung der Handy-Seiten (MOVA-Anmeldung, Kalender). Der Schlüssel steht im QR-Code hinter dem „#“ und geht
 * nie übers Netz; die Seite verschlüsselt mit SHA-256 im Zählerbetrieb + HMAC (WebCrypto gibt es ohne HTTPS nicht).
 */
object HandoffCrypto {
    private fun sha256(vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run { parts.forEach { update(it) }; digest() }

    fun encKey(key: ByteArray) = sha256("raum-enc".toByteArray(), key)
    fun macKey(key: ByteArray) = sha256("raum-mac".toByteArray(), key)

    private fun keystream(encKey: ByteArray, nonce: ByteArray, length: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var i = 0
        while (out.size() < length) {
            val ctr = byteArrayOf((i ushr 24).toByte(), (i ushr 16).toByte(), (i ushr 8).toByte(), i.toByte())
            out.write(sha256(encKey, nonce, ctr)); i++
        }
        return out.toByteArray().copyOf(length)
    }

    fun mac(macKey: ByteArray, nonce: ByteArray, cipher: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(macKey, "HmacSHA256")); update(nonce); update(cipher); doFinal() }

    fun encrypt(key: ByteArray, nonce: ByteArray, plain: ByteArray): Pair<ByteArray, ByteArray> {
        val ks = keystream(encKey(key), nonce, plain.size)
        val c = ByteArray(plain.size) { (plain[it].toInt() xor ks[it].toInt()).toByte() }
        return c to mac(macKey(key), nonce, c)
    }

    /** null, wenn Prüfsumme nicht stimmt (falscher Schlüssel oder verändert). */
    fun decrypt(key: ByteArray, nonce: ByteArray, cipher: ByteArray, tag: ByteArray): ByteArray? {
        if (nonce.size != 16 || cipher.size > 4096) return null
        if (!MessageDigest.isEqual(mac(macKey(key), nonce, cipher), tag)) return null
        val ks = keystream(encKey(key), nonce, cipher.size)
        return ByteArray(cipher.size) { (cipher[it].toInt() xor ks[it].toInt()).toByte() }
    }

    fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    fun unb64(s: String): ByteArray? = runCatching { Base64.getUrlDecoder().decode(s.trim().trimEnd('=')) }.getOrNull()
}

enum class HandoffPhase { STARTING, WAITING, SIGNING_IN, DONE, FAILED, EXPIRED, NO_NETWORK }

data class HandoffState(
    val phase: HandoffPhase = HandoffPhase.STARTING,
    val url: String? = null,
    val expiresAt: Instant? = null,
    /** Grund des letzten Fehlschlags (Text des Dienstes) */
    val message: String? = null,
    /** Erfolgreiche Übergaben – bei [PhoneHandoff.repeatable] mehrere nacheinander (z. B. mehrere Kalender-Links) */
    val done: Int = 0,
)

/**
 * Eingabe am Handy statt am Wandpanel: kleiner HTTP-Server nur für die Dauer der Übergabe. Antwortet nur Adressen aus
 * dem Heimnetz, nur auf den Einmal-Pfad, höchstens [MAX_ATTEMPTS] Versuche. Wer im WLAN mitliest, sieht nur Pfad und
 * Chiffrat. [page] liefert die fertige Seite (Texte in der Sprache des Panels), [read] liest die entschlüsselten Daten.
 *
 * [repeatable]: nach Erfolg weiter offen (mehrere Links nacheinander); sonst schließt der Server kurz danach.
 */
open class PhoneHandoff<T : Any>(
    private val pathPrefix: String,
    private val page: () -> String,
    private val read: (JsonObject) -> T?,
    private val onPayload: suspend (T) -> Result<Unit>,
    private val errorText: (Throwable) -> String? = { it.message },
    private val repeatable: Boolean = false,
    private val clock: Clock = Clock.systemUTC(),
    random: SecureRandom = SecureRandom(),
) {
    private val _state = MutableStateFlow(HandoffState())
    val state: StateFlow<HandoffState> = _state.asStateFlow()

    private val token = ByteArray(16).also(random::nextBytes).let(HandoffCrypto::b64)
    private val key = ByteArray(32).also(random::nextBytes)
    private val seenNonces = mutableSetOf<String>()
    private var attempts = 0
    private var badRequests = 0
    @Volatile private var doneAt: Instant? = null

    /** Läuft, bis fertig, abgelaufen oder abgebrochen (Coroutine beenden schließt den Server). */
    suspend fun run(lifetimeMs: Long = LIFETIME_MS) = withContext(Dispatchers.IO) {
        val host = HomeAddresses.lanAddress() ?: run { _state.value = HandoffState(HandoffPhase.NO_NETWORK); return@withContext }
        val server = bind() ?: run { _state.value = HandoffState(HandoffPhase.NO_NETWORK); return@withContext }
        val expires = clock.instant().plusMillis(lifetimeMs)
        _state.value = HandoffState(
            HandoffPhase.WAITING, "http://${HomeAddresses.urlHost(host)}:${server.localPort}/$pathPrefix/$token#k=${HandoffCrypto.b64(key)}", expires,
        )
        try {
            server.soTimeout = 1_000
            while (true) {
                currentCoroutineContext().ensureActive()
                if (clock.instant().isAfter(expires) && _state.value.phase != HandoffPhase.SIGNING_IN) {
                    if (_state.value.phase != HandoffPhase.DONE) _state.update { it.copy(phase = HandoffPhase.EXPIRED) }
                    break
                }
                // Nach Erfolg noch kurz offen lassen, damit das Handy „Fertig“ abholen kann
                if (_state.value.phase == HandoffPhase.DONE && clock.instant().isAfter(doneAt!!.plusSeconds(15))) break
                val socket = try { server.accept() } catch (_: SocketTimeoutException) { continue }
                socket.use { handle(it) }
                if (badRequests > MAX_BAD) { _state.update { it.copy(phase = HandoffPhase.EXPIRED) }; break }
            }
        } finally {
            runCatching { server.close() }
        }
    }

    private fun bind(): ServerSocket? {
        for (port in listOf(PORT, 0)) {
            runCatching { return ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(port), 8) } }
        }
        return null
    }

    private suspend fun handle(socket: Socket) {
        socket.soTimeout = 8_000
        if (!HomeAddresses.isHomeAddress(socket.inetAddress)) return
        val req = runCatching { readRequest(BufferedInputStream(socket.getInputStream())) }.getOrNull() ?: return
        val out = socket.getOutputStream()
        fun send(code: Int, type: String, body: String) {
            val bytes = body.toByteArray()
            val head = buildString {
                append("HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\n")
                append("Content-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n")
                append("Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\n")
                append("Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; form-action 'none'; frame-ancestors 'none'\r\n\r\n")
            }
            out.write(head.toByteArray()); out.write(bytes); out.flush()
        }
        val base = "/$pathPrefix/$token"
        when {
            req.method == "GET" && req.path == base -> send(200, "text/html; charset=utf-8", page())
            req.method == "GET" && req.path == "$base/s" -> send(200, "application/json", statusJson())
            req.method == "POST" && req.path == base -> {
                val payload = parse(req.body)
                when {
                    payload == null -> { badRequests++; send(400, "application/json", """{"s":"bad"}""") }
                    _state.value.phase == HandoffPhase.SIGNING_IN || _state.value.phase == HandoffPhase.DONE -> send(200, "application/json", statusJson())
                    attempts >= MAX_ATTEMPTS -> send(429, "application/json", """{"s":"fail"}""")
                    else -> {
                        attempts++
                        _state.update { it.copy(phase = HandoffPhase.SIGNING_IN, message = null) }
                        send(200, "application/json", statusJson())
                        // Erst nach der Antwort verarbeiten – das Handy fragt den Ausgang über „/s“ ab
                        try {
                            onPayload(payload).fold(
                                {
                                    if (repeatable) {
                                        attempts = 0
                                        _state.update { it.copy(phase = HandoffPhase.WAITING, done = it.done + 1) }
                                    } else {
                                        doneAt = clock.instant()
                                        _state.update { it.copy(phase = HandoffPhase.DONE, done = it.done + 1) }
                                    }
                                },
                                { e -> _state.update { it.copy(phase = HandoffPhase.FAILED, message = errorText(e)) } },
                            )
                        } catch (c: CancellationException) { throw c } catch (e: Exception) {
                            _state.update { it.copy(phase = HandoffPhase.FAILED, message = e.message) }
                        }
                    }
                }
            }
            else -> { badRequests++; send(404, "text/plain", "") }
        }
    }

    private fun statusJson(): String {
        val st = _state.value
        val s = when (st.phase) {
            HandoffPhase.SIGNING_IN -> "busy"
            HandoffPhase.DONE -> "ok"
            HandoffPhase.FAILED -> "fail"
            HandoffPhase.EXPIRED -> "expired"
            else -> "wait"
        }
        val m = st.message?.let { ",\"m\":${JsonPrimitive(it.take(200))}" }.orEmpty()
        return """{"s":"$s","d":${st.done}$m}"""
    }

    /** {n, c, t} → entschlüsselt und gelesen. Wiederholte Nonces gelten als Angriff. */
    internal fun parse(body: String): T? {
        val o = runCatching { json.parseToJsonElement(body) as JsonObject }.getOrNull() ?: return null
        fun f(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull
        val nStr = f("n") ?: return null
        val n = HandoffCrypto.unb64(nStr) ?: return null
        val c = f("c")?.let(HandoffCrypto::unb64) ?: return null
        val t = f("t")?.let(HandoffCrypto::unb64) ?: return null
        if (nStr in seenNonces) return null
        val plain = HandoffCrypto.decrypt(key, n, c, t) ?: return null
        seenNonces += nStr
        val p = runCatching { json.parseToJsonElement(String(plain)) as JsonObject }.getOrNull() ?: return null
        return read(p)
    }

    /** Für Tests: Schlüssel und Pfad, wie sie im QR-Code stehen. */
    internal fun secretsForTest() = key to token

    private class Request(val method: String, val path: String, val body: String)

    private fun readRequest(input: InputStream): Request? {
        val head = ByteArrayOutputStream()
        // Kopf bis zur Leerzeile, höchstens 8 KB
        var last4 = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            head.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
            if (head.size() > 8_192) return null
        }
        val lines = head.toString(Charsets.ISO_8859_1.name()).split("\r\n")
        val parts = lines.first().split(" ")
        if (parts.size < 2) return null
        val length = lines.drop(1).firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
            ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
        if (length !in 0..16_384) return null
        val body = ByteArray(length)
        var read = 0
        while (read < length) { val r = input.read(body, read, length - read); if (r < 0) return null; read += r }
        return Request(parts[0], parts[1].substringBefore('?'), String(body))
    }

    companion object {
        const val LIFETIME_MS = 5 * 60_000L
        private const val PORT = 8765
        private const val MAX_ATTEMPTS = 5
        private const val MAX_BAD = 30
        private val json = Json { ignoreUnknownKeys = true }

        /** Feld der entschlüsselten Daten als Text */
        fun JsonObject.text(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull

        fun isHomeAddress(a: InetAddress): Boolean = HomeAddresses.isHomeAddress(a)
    }
}

/** Platzhalter {{NAME}} einer Handy-Seite ersetzen; HTML- und JS-sicher. */
object HandoffPageTemplate {
    fun html(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    /** JSON-Zeichenkette, sicher auch innerhalb von <script> (kein „</“). */
    fun js(s: String) = JsonPrimitive(s).toString().replace("</", "<\\/")
    fun fill(template: String, values: Map<String, String>): String =
        Regex("\\{\\{([A-Z_0-9]+)\\}\\}").replace(template) { values[it.groupValues[1]] ?: "" }
}
