package app.raum.calendar

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.zip.GZIPInputStream
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

data class HttpResult(val code: Int, val headers: Map<String, String>, val body: String) {
    fun header(name: String) = headers[name.lowercase()]
}

/** HTTP-Zugriff der Kalender – eigene Schnittstelle, damit Tests ohne Netz auskommen. */
interface CalHttp {
    /** Folgt Weiterleitungen selbst nicht. */
    fun request(method: String, url: String, headers: Map<String, String> = emptyMap(), body: String? = null): HttpResult
}

class CalHttpException(val kind: Kind, message: String? = null) : IOException(message) {
    enum class Kind { NETWORK, AUTH, NOT_FOUND, SERVER, INVALID, TOO_LARGE }
}

/**
 * HTTP/1.1 über einen eigenen Socket. Nötig, weil HttpURLConnection auf Android die WebDAV-Befehle PROPFIND und
 * REPORT ablehnt (CalDAV braucht beide). Nur HTTPS mit Zertifikats- und Namensprüfung; [allowPlainLoopback] nur für
 * Tests. Antworten mit Content-Length, chunked oder bis zum Verbindungsende, gzip, höchstens [maxBytes].
 */
class SocketCalHttp(
    private val userAgent: String,
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000,
    private val maxBytes: Int = 16 * 1024 * 1024,
    private val allowPlainLoopback: Boolean = false,
) : CalHttp {
    override fun request(method: String, url: String, headers: Map<String, String>, body: String?): HttpResult {
        val uri = runCatching { URI(url) }.getOrNull() ?: throw CalHttpException(CalHttpException.Kind.INVALID, "URL")
        val https = uri.scheme.equals("https", true)
        val host = uri.host ?: throw CalHttpException(CalHttpException.Kind.INVALID, "URL")
        val loopback = host == "127.0.0.1" || host == "localhost"
        if (!https && !(allowPlainLoopback && loopback && uri.scheme.equals("http", true))) {
            throw CalHttpException(CalHttpException.Kind.INVALID, "https")
        }
        val port = if (uri.port > 0) uri.port else if (https) 443 else 80
        val path = (uri.rawPath?.ifEmpty { "/" } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
        val bytes = body?.toByteArray(Charsets.UTF_8)
        try {
            open(host, port, https).use { socket ->
                val out = socket.getOutputStream()
                val head = buildString {
                    append("$method $path HTTP/1.1\r\n")
                    append("Host: ").append(if (port == 443 || port == 80) host else "$host:$port").append("\r\n")
                    append("User-Agent: $userAgent\r\n")
                    append("Accept-Encoding: gzip\r\n")
                    append("Connection: close\r\n")
                    headers.forEach { (k, v) -> append(k).append(": ").append(v).append("\r\n") }
                    if (bytes != null) append("Content-Length: ${bytes.size}\r\n")
                    append("\r\n")
                }
                out.write(head.toByteArray(Charsets.ISO_8859_1))
                if (bytes != null) out.write(bytes)
                out.flush()
                return readResponse(BufferedInputStream(socket.getInputStream()), method == "HEAD")
            }
        } catch (e: CalHttpException) {
            throw e
        } catch (e: IOException) {
            throw CalHttpException(CalHttpException.Kind.NETWORK, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun open(host: String, port: Int, https: Boolean): Socket {
        val plain = Socket()
        plain.connect(InetSocketAddress(host, port), connectTimeoutMs)
        plain.soTimeout = readTimeoutMs
        if (!https) return plain
        val ssl = SSLContext.getDefault().socketFactory.createSocket(plain, host, port, true) as SSLSocket
        ssl.sslParameters = ssl.sslParameters.apply {
            endpointIdentificationAlgorithm = "HTTPS"
            serverNames = listOf(SNIHostName(host))
        }
        ssl.startHandshake()
        // Doppelt hält besser: Hostname auch mit Androids Standardprüfung
        if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)) {
            ssl.close()
            throw CalHttpException(CalHttpException.Kind.NETWORK, "certificate")
        }
        return ssl
    }

    private fun readLine(input: InputStream): String? {
        val sb = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.size() == 0) null else sb.toString(Charsets.ISO_8859_1.name())
            if (b == '\n'.code) return sb.toString(Charsets.ISO_8859_1.name()).trimEnd('\r')
            sb.write(b)
            if (sb.size() > 16_384) throw CalHttpException(CalHttpException.Kind.SERVER, "header")
        }
    }

    internal fun readResponse(input: InputStream, head: Boolean = false): HttpResult {
        var status = readLine(input) ?: throw CalHttpException(CalHttpException.Kind.NETWORK, "empty")
        var headers: Map<String, String>
        while (true) {
            val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: throw CalHttpException(CalHttpException.Kind.SERVER, status.take(40))
            val h = mutableMapOf<String, String>()
            while (true) {
                val l = readLine(input) ?: break
                if (l.isEmpty()) break
                val i = l.indexOf(':')
                if (i > 0) {
                    val k = l.substring(0, i).trim().lowercase()
                    h[k] = h[k]?.let { "$it, ${l.substring(i + 1).trim()}" } ?: l.substring(i + 1).trim()
                }
            }
            headers = h
            // „100 Continue“ überspringen
            if (code in 100..199) { status = readLine(input) ?: throw CalHttpException(CalHttpException.Kind.NETWORK, "empty"); continue }
            val raw: ByteArray = when {
                head || code == 204 || code == 304 -> ByteArray(0)
                headers["transfer-encoding"]?.contains("chunked", true) == true -> readChunked(input)
                headers["content-length"] != null -> {
                    val n = headers["content-length"]!!.toLongOrNull() ?: 0
                    if (n > maxBytes) throw CalHttpException(CalHttpException.Kind.TOO_LARGE)
                    readFully(input, n.toInt())
                }
                else -> readAll(input)
            }
            val decoded = if (headers["content-encoding"]?.contains("gzip", true) == true && raw.isNotEmpty()) {
                limited(GZIPInputStream(raw.inputStream()))
            } else raw
            val charset = headers["content-type"]?.let { Regex("charset=\"?([A-Za-z0-9_\\-]+)").find(it)?.groupValues?.get(1) }
                ?.let { runCatching { charset(it) }.getOrNull() } ?: Charsets.UTF_8
            return HttpResult(code, headers, String(decoded, charset))
        }
    }

    private fun readFully(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var read = 0
        while (read < n) {
            val r = input.read(buf, read, n - read)
            if (r < 0) throw CalHttpException(CalHttpException.Kind.NETWORK, "short")
            read += r
        }
        return buf
    }

    private fun readAll(input: InputStream): ByteArray = limited(input)

    private fun limited(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16_384)
        while (true) {
            val r = input.read(buf)
            if (r < 0) break
            out.write(buf, 0, r)
            if (out.size() > maxBytes) throw CalHttpException(CalHttpException.Kind.TOO_LARGE)
        }
        return out.toByteArray()
    }

    private fun readChunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val line = readLine(input) ?: throw CalHttpException(CalHttpException.Kind.NETWORK, "chunk")
            val size = line.substringBefore(';').trim().toIntOrNull(16) ?: throw CalHttpException(CalHttpException.Kind.SERVER, "chunk")
            if (size == 0) {
                // Trailer bis zur Leerzeile
                while (true) { val t = readLine(input) ?: break; if (t.isEmpty()) break }
                return out.toByteArray()
            }
            out.write(readFully(input, size))
            if (out.size() > maxBytes) throw CalHttpException(CalHttpException.Kind.TOO_LARGE)
            readLine(input)
        }
    }
}

/**
 * Weiterleitungen folgen (höchstens 5, nur zu HTTPS). Bei 301/302/303 wird aus POST ein GET; PROPFIND/REPORT bleiben,
 * wie es CalDAV-Clients erwarten.
 */
fun CalHttp.follow(method: String, url: String, headers: Map<String, String> = emptyMap(), body: String? = null): Pair<String, HttpResult> {
    var u = url
    var m = method
    var b = body
    var h = headers
    repeat(6) {
        val r = request(m, u, h, b)
        if (r.code !in setOf(301, 302, 303, 307, 308)) return u to r
        val loc = r.header("location") ?: return u to r
        val next = URI(u).resolve(loc)
        // Zugangsdaten nur innerhalb derselben Domain weitergeben (caldav.icloud.com → p52-caldav.icloud.com)
        if (!sameSite(URI(u).host, next.host)) h = h.filterKeys { !it.equals("Authorization", true) }
        u = next.toString()
        if (r.code == 303 || (r.code in 301..302 && m == "POST")) { m = "GET"; b = null }
    }
    throw CalHttpException(CalHttpException.Kind.SERVER, "redirects")
}

/** Gleiche Domain aus den letzten zwei Teilen (icloud.com), grob, aber ohne Liste öffentlicher Endungen. */
internal fun sameSite(a: String?, b: String?): Boolean {
    if (a == null || b == null) return false
    fun site(h: String) = h.lowercase().split('.').takeLast(2).joinToString(".")
    return a.equals(b, true) || site(a) == site(b)
}
