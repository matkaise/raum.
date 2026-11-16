package app.raum.agent

import app.raum.platform.network.HomeAddresses
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.time.Clock

class HttpRequest(
    val method: String,
    /** Pfad ohne Query. */
    val path: String,
    /** Kopfzeilen, Namen klein geschrieben. */
    val headers: Map<String, String>,
    val body: String,
    val remote: InetAddress,
) {
    fun header(name: String): String? = headers[name.lowercase()]
}

class HttpResponse(
    val status: Int,
    val contentType: String? = null,
    val body: String = "",
    val headers: Map<String, String> = emptyMap(),
)

/** Ein Kopf oder Rumpf war unbrauchbar – mit passender Antwort. */
class HttpParseException(val status: Int) : Exception()

/**
 * Minimaler HTTP/1.1-Server fürs Heimnetz (eine Anfrage je Verbindung, danach `Connection: close`).
 * Nimmt nur Verbindungen aus dem Heimnetz an, begrenzt Kopf, Rumpf, Zeit und gleichzeitige Verbindungen.
 */
class AgentHttpServer(
    private val port: Int,
    private val handler: suspend (HttpRequest) -> HttpResponse,
    private val maxConnections: Int = 4,
) {
    @Volatile private var socket: ServerSocket? = null

    /** Öffnet den Port; false = belegt oder nicht erlaubt. */
    fun bind(): Boolean = runCatching {
        socket = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(port), 16) }
    }.isSuccess

    /** Läuft, bis die Coroutine endet; schließt dann den Port. */
    suspend fun serve(scope: CoroutineScope) = withContext(Dispatchers.IO) {
        val server = socket ?: return@withContext
        val slots = Semaphore(maxConnections)
        try {
            server.soTimeout = 1_000
            while (true) {
                currentCoroutineContext().ensureActive()
                val client = try { server.accept() } catch (_: SocketTimeoutException) { continue }
                if (!HomeAddresses.isHomeAddress(client.inetAddress) || !slots.tryAcquire()) {
                    runCatching { client.close() }
                    continue
                }
                scope.launch(Dispatchers.IO) {
                    try { client.use { handle(it) } } finally { slots.release() }
                }
            }
        } finally {
            close()
        }
    }

    fun close() {
        runCatching { socket?.close() }
        socket = null
    }

    private suspend fun handle(client: Socket) {
        client.soTimeout = READ_TIMEOUT_MS
        val response = try {
            val req = readRequest(BufferedInputStream(client.getInputStream()), client.inetAddress)
                ?: return
            handler(req)
        } catch (e: HttpParseException) {
            HttpResponse(e.status, "text/plain", "")
        } catch (_: SocketTimeoutException) {
            return
        }
        runCatching { write(client, response) }
    }

    private fun write(client: Socket, r: HttpResponse) {
        val bytes = r.body.toByteArray()
        val head = buildString {
            append("HTTP/1.1 ${r.status} ${reason(r.status)}\r\n")
            r.contentType?.let { append("Content-Type: $it\r\n") }
            append("Content-Length: ${bytes.size}\r\nConnection: close\r\n")
            append("Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\n")
            r.headers.forEach { (k, v) -> append("$k: $v\r\n") }
            append("\r\n")
        }
        val out = client.getOutputStream()
        out.write(head.toByteArray(Charsets.ISO_8859_1)); out.write(bytes); out.flush()
    }

    companion object {
        const val MAX_HEAD = 8_192
        const val MAX_BODY = 256 * 1024
        private const val READ_TIMEOUT_MS = 10_000

        /** null = Verbindung ohne Anfrage geschlossen. */
        fun readRequest(input: InputStream, remote: InetAddress): HttpRequest? {
            val head = ByteArrayOutputStream()
            var last4 = 0
            while (true) {
                val b = input.read()
                if (b < 0) return if (head.size() == 0) null else throw HttpParseException(400)
                head.write(b)
                last4 = (last4 shl 8) or b
                if (last4 == 0x0D0A0D0A) break
                if (head.size() > MAX_HEAD) throw HttpParseException(431)
            }
            val lines = head.toString(Charsets.ISO_8859_1.name()).split("\r\n").filter { it.isNotEmpty() }
            val parts = lines.firstOrNull()?.split(" ") ?: throw HttpParseException(400)
            if (parts.size < 3 || !parts[2].startsWith("HTTP/1.")) throw HttpParseException(400)
            val headers = lines.drop(1).mapNotNull { l ->
                val i = l.indexOf(':').takeIf { it > 0 } ?: return@mapNotNull null
                l.substring(0, i).trim().lowercase() to l.substring(i + 1).trim()
            }.toMap()
            if (headers["transfer-encoding"] != null) throw HttpParseException(411)
            val length = headers["content-length"]?.let { it.toIntOrNull() ?: throw HttpParseException(400) } ?: 0
            if (length < 0) throw HttpParseException(400)
            if (length > MAX_BODY) throw HttpParseException(413)
            val body = ByteArray(length)
            var read = 0
            while (read < length) {
                val r = input.read(body, read, length - read)
                if (r < 0) throw HttpParseException(400)
                read += r
            }
            return HttpRequest(parts[0].uppercase(), parts[1].substringBefore('?'), headers, String(body, Charsets.UTF_8), remote)
        }

        fun reason(code: Int) = when (code) {
            200 -> "OK"; 202 -> "Accepted"; 204 -> "No Content"; 400 -> "Bad Request"; 401 -> "Unauthorized"
            403 -> "Forbidden"; 404 -> "Not Found"; 405 -> "Method Not Allowed"; 409 -> "Conflict"; 411 -> "Length Required"
            413 -> "Payload Too Large"; 415 -> "Unsupported Media Type"; 429 -> "Too Many Requests"
            431 -> "Request Header Fields Too Large"; else -> "Error"
        }
    }
}

/**
 * Bremse je Absender: höchstens [perMinute] Anfragen pro Minute; nach [maxFailures] falschen Schlüsseln in 10 Minuten
 * wird der Absender 10 Minuten lang abgewiesen.
 */
class RequestLimiter(
    private val clock: Clock = Clock.systemUTC(),
    private val perMinute: Int = 240,
    private val maxFailures: Int = 10,
) {
    private class Entry(var windowStart: Long, var count: Int, var failStart: Long, var failures: Int, var blockedUntil: Long)
    private val entries = HashMap<String, Entry>()

    @Synchronized
    fun allow(remote: InetAddress): Boolean {
        val now = clock.millis()
        val e = entries.getOrPut(remote.hostAddress.orEmpty()) { Entry(now, 0, now, 0, 0) }
        if (now < e.blockedUntil) return false
        if (now - e.windowStart >= 60_000) { e.windowStart = now; e.count = 0 }
        e.count++
        if (entries.size > 256) entries.entries.removeIf { now - it.value.windowStart > 15 * 60_000 && now >= it.value.blockedUntil }
        return e.count <= perMinute
    }

    @Synchronized
    fun failure(remote: InetAddress) {
        val now = clock.millis()
        val e = entries.getOrPut(remote.hostAddress.orEmpty()) { Entry(now, 0, now, 0, 0) }
        if (now - e.failStart >= 10 * 60_000) { e.failStart = now; e.failures = 0 }
        e.failures++
        if (e.failures >= maxFailures) e.blockedUntil = now + 10 * 60_000
    }
}
