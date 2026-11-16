package app.raum.mova

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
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
 * Anmeldung bei MOVA vom Handy aus (QR-Code). MOVA hat keine eigene Login-Seite wie Home Connect; deshalb bietet das
 * Panel für 5 Minuten selbst eine kleine Seite im Heimnetz an. Der QR-Code enthält einen Einmal-Pfad und – hinter dem
 * „#“, also nie im Netz – einen Schlüssel. Die Seite verschlüsselt E-Mail und Passwort damit schon auf dem Handy
 * (SHA-256 im Zählerbetrieb + HMAC; WebCrypto gibt es ohne HTTPS nicht), das Panel entschlüsselt und meldet sich an.
 * Wer im WLAN mitliest, sieht nur Pfad und Chiffrat. Danach wird der Server geschlossen.
 */
object MovaHandoffCrypto {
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

data class MovaCredentials(val email: String, val password: String, val region: MovaRegion)

enum class HandoffPhase { STARTING, WAITING, SIGNING_IN, DONE, FAILED, EXPIRED, NO_NETWORK }

data class HandoffState(
    val phase: HandoffPhase = HandoffPhase.STARTING,
    val url: String? = null,
    val expiresAt: Instant? = null,
    /** Grund des letzten Fehlschlags (Text der MOVA-Cloud) */
    val message: String? = null,
)

/**
 * Kleiner HTTP-Server nur für die Dauer der Anmeldung. Antwortet nur Adressen aus dem Heimnetz, nur auf den Einmal-Pfad,
 * höchstens [MAX_ATTEMPTS] Anmeldeversuche. [page] liefert die fertige Seite (Texte in der Sprache des Panels).
 */
class MovaHandoff(
    private val page: () -> String,
    private val onCredentials: suspend (MovaCredentials) -> Result<Unit>,
    private val clock: Clock = Clock.systemUTC(),
    private val random: SecureRandom = SecureRandom(),
) {
    private val _state = MutableStateFlow(HandoffState())
    val state: StateFlow<HandoffState> = _state.asStateFlow()

    private val token = ByteArray(16).also(random::nextBytes).let(MovaHandoffCrypto::b64)
    private val key = ByteArray(32).also(random::nextBytes)
    private val seenNonces = mutableSetOf<String>()
    private var attempts = 0
    private var badRequests = 0

    /** Läuft, bis angemeldet, abgelaufen oder abgebrochen (Coroutine beenden schließt den Server). */
    suspend fun run(lifetimeMs: Long = LIFETIME_MS) = withContext(Dispatchers.IO) {
        val host = lanAddress() ?: run { _state.value = HandoffState(HandoffPhase.NO_NETWORK); return@withContext }
        val server = bind() ?: run { _state.value = HandoffState(HandoffPhase.NO_NETWORK); return@withContext }
        val expires = clock.instant().plusMillis(lifetimeMs)
        val hostPart = if (host is Inet6Address) "[${host.hostAddress?.substringBefore('%')}]" else host.hostAddress
        _state.value = HandoffState(
            HandoffPhase.WAITING, "http://$hostPart:${server.localPort}/m/$token#k=${MovaHandoffCrypto.b64(key)}", expires,
        )
        try {
            server.soTimeout = 1_000
            while (true) {
                currentCoroutineContext().ensureActive()
                if (clock.instant().isAfter(expires) && _state.value.phase != HandoffPhase.SIGNING_IN) {
                    if (_state.value.phase != HandoffPhase.DONE) _state.update { it.copy(phase = HandoffPhase.EXPIRED) }
                    break
                }
                // Nach Erfolg noch kurz offen lassen, damit das Handy „Angemeldet“ abholen kann
                if (_state.value.phase == HandoffPhase.DONE && clock.instant().isAfter(doneAt!!.plusSeconds(15))) break
                val socket = try { server.accept() } catch (_: SocketTimeoutException) { continue }
                socket.use { handle(it) }
                if (badRequests > MAX_BAD) { _state.update { it.copy(phase = HandoffPhase.EXPIRED) }; break }
            }
        } finally {
            runCatching { server.close() }
        }
    }

    @Volatile private var doneAt: Instant? = null

    private fun bind(): ServerSocket? {
        for (port in listOf(PORT, 0)) {
            runCatching { return ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(port), 8) } }
        }
        return null
    }

    private suspend fun handle(socket: Socket) {
        socket.soTimeout = 8_000
        val remote = socket.inetAddress
        if (!isHomeAddress(remote)) return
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
        val base = "/m/$token"
        when {
            req.method == "GET" && req.path == base -> send(200, "text/html; charset=utf-8", page())
            req.method == "GET" && req.path == "$base/s" -> send(200, "application/json", statusJson())
            req.method == "POST" && req.path == base -> {
                val creds = parse(req.body)
                when {
                    creds == null -> { badRequests++; send(400, "application/json", """{"s":"bad"}""") }
                    _state.value.phase == HandoffPhase.SIGNING_IN || _state.value.phase == HandoffPhase.DONE -> send(200, "application/json", statusJson())
                    attempts >= MAX_ATTEMPTS -> send(429, "application/json", """{"s":"fail"}""")
                    else -> {
                        attempts++
                        _state.update { it.copy(phase = HandoffPhase.SIGNING_IN, message = null) }
                        send(200, "application/json", statusJson())
                        // Anmeldung erst nach der Antwort – das Handy fragt den Ausgang über „/s“ ab
                        try {
                            onCredentials(creds).fold(
                                { doneAt = clock.instant(); _state.update { it.copy(phase = HandoffPhase.DONE) } },
                                { e -> _state.update { it.copy(phase = HandoffPhase.FAILED, message = (e as? MovaException)?.detail ?: e.message) } },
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
        val s = when (_state.value.phase) {
            HandoffPhase.SIGNING_IN -> "busy"
            HandoffPhase.DONE -> "ok"
            HandoffPhase.FAILED -> "fail"
            HandoffPhase.EXPIRED -> "expired"
            else -> "wait"
        }
        val m = _state.value.message?.let { ",\"m\":${JsonPrimitive(it.take(200))}" }.orEmpty()
        return """{"s":"$s"$m}"""
    }

    /** {n, c, t} → entschlüsselt {e, p, r}. Wiederholte Nonces gelten als Angriff. */
    internal fun parse(body: String): MovaCredentials? {
        val o = runCatching { MovaJson.json.parseToJsonElement(body) as JsonObject }.getOrNull() ?: return null
        fun f(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull
        val nStr = f("n") ?: return null
        val n = MovaHandoffCrypto.unb64(nStr) ?: return null
        val c = f("c")?.let(MovaHandoffCrypto::unb64) ?: return null
        val t = f("t")?.let(MovaHandoffCrypto::unb64) ?: return null
        if (nStr in seenNonces) return null
        val plain = MovaHandoffCrypto.decrypt(key, n, c, t) ?: return null
        seenNonces += nStr
        val p = runCatching { MovaJson.json.parseToJsonElement(String(plain)) as JsonObject }.getOrNull() ?: return null
        fun g(k: String) = (p[k] as? JsonPrimitive)?.contentOrNull
        val email = g("e")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 } ?: return null
        val password = g("p")?.takeIf { it.isNotEmpty() && it.length <= 200 } ?: return null
        val region = MovaRegion.entries.firstOrNull { it.code == g("r") } ?: MovaRegion.EU
        return MovaCredentials(email, password, region)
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

        /** Heimnetz: private IPv4, Loopback (adb forward), Link-local, IPv6 ULA. */
        fun isHomeAddress(a: InetAddress): Boolean = a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress ||
            (a is Inet6Address && (a.address[0].toInt() and 0xFE) == 0xFC)

        /** IPv4 des Panels im Heimnetz (WLAN/LAN), sonst ULA-IPv6. */
        fun lanAddress(): InetAddress? {
            val all = runCatching { NetworkInterface.getNetworkInterfaces().toList() }.getOrDefault(emptyList())
                .filter { runCatching { it.isUp && !it.isLoopback && !it.isVirtual }.getOrDefault(false) }
                .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("eth")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
            return all.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
                ?: all.firstOrNull { it is Inet6Address && (it.address[0].toInt() and 0xFE) == 0xFC }
        }
    }
}

/** Texte der Handy-Seite in der Sprache des Panels. */
data class HandoffPageTexts(
    val lang: String, val title: String, val intro: String, val region: String, val regions: Map<MovaRegion, String>,
    val email: String, val password: String, val lock: String, val google: String,
    val busy: String, val ok: String, val fail: String, val expired: String, val noKey: String, val net: String,
)

object MovaHandoffPage {
    private fun html(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    /** JSON-Zeichenkette, sicher auch innerhalb von <script> (kein „</“). */
    private fun js(s: String) = JsonPrimitive(s).toString().replace("</", "<\\/")

    fun render(template: String, t: HandoffPageTexts, region: MovaRegion = MovaRegion.EU): String {
        val values = mapOf(
            "LANG" to html(t.lang), "TITLE" to html(t.title), "INTRO" to html(t.intro), "REGION" to html(t.region),
            "REGION_EU" to html(t.regions[MovaRegion.EU].orEmpty()), "REGION_US" to html(t.regions[MovaRegion.US].orEmpty()),
            "REGION_SG" to html(t.regions[MovaRegion.SG].orEmpty()), "REGION_CN" to html(t.regions[MovaRegion.CN].orEmpty()),
            "EMAIL" to html(t.email), "PASSWORD" to html(t.password), "SUBMIT" to html(t.title), "LOCK" to html(t.lock), "GOOGLE" to html(t.google),
            "T_BUSY" to js(t.busy), "T_OK" to js(t.ok), "T_FAIL" to js(t.fail), "T_EXPIRED" to js(t.expired), "T_NOKEY" to js(t.noKey), "T_NET" to js(t.net),
            "DEFAULT_REGION" to js(region.code),
        )
        return Regex("\\{\\{([A-Z_]+)\\}\\}").replace(template) { values[it.groupValues[1]] ?: "" }
    }
}
