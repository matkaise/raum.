package app.raum.calendar

import app.raum.platform.network.HandoffCrypto
import app.raum.platform.network.HandoffPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread

class CalendarTransportTest {
    private val http = SocketCalHttp("raum-test", allowPlainLoopback = true)

    @Test
    fun `reads chunked and gzip responses`() {
        val chunked = "HTTP/1.1 207 Multi-Status\r\nContent-Type: application/xml; charset=utf-8\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nHallo\r\n7\r\n, Welt!\r\n0\r\n\r\n"
        val r = http.readResponse(chunked.byteInputStream())
        assertEquals(207, r.code)
        assertEquals("Hallo, Welt!", r.body)

        val zipped = ByteArrayOutputStream().also { GZIPOutputStream(it).use { g -> g.write("BEGIN:VCALENDAR ä".toByteArray()) } }.toByteArray()
        val head = "HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: ${zipped.size}\r\n\r\n".toByteArray()
        val r2 = http.readResponse((head + zipped).inputStream())
        assertEquals(200, r2.code)
        assertEquals("BEGIN:VCALENDAR ä", r2.body)
    }

    @Test
    fun `sends propfind over its own socket`() {
        val server = ServerSocket(0)
        var seen = ""
        val t = thread {
            server.accept().use { s ->
                val input = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val lines = mutableListOf<String>()
                while (true) { val l = input.readLine() ?: break; if (l.isEmpty()) break; lines += l }
                val len = lines.first { it.startsWith("Content-Length") }.substringAfter(':').trim().toInt()
                val body = CharArray(len).also { input.read(it) }
                seen = lines.first() + "|" + lines.first { it.startsWith("Depth") } + "|" + String(body)
                s.getOutputStream().write("HTTP/1.1 207 Multi-Status\r\nContent-Length: 2\r\n\r\nok".toByteArray())
            }
        }
        val r = http.request("PROPFIND", "http://127.0.0.1:${server.localPort}/dav/", mapOf("Depth" to "1"), "<x/>")
        t.join(5_000)
        server.close()
        assertEquals(207, r.code)
        assertEquals("PROPFIND /dav/ HTTP/1.1|Depth: 1|<x/>", seen)
    }

    @Test
    fun `refuses plain http outside tests`() {
        val strict = SocketCalHttp("raum-test")
        val e = runCatching { strict.request("GET", "http://example.org/a.ics") }.exceptionOrNull() as CalHttpException
        assertEquals(CalHttpException.Kind.INVALID, e.kind)
    }

    private fun obj(s: String) = Json.parseToJsonElement(s) as JsonObject

    /** Erzeugt von der Handy-Seite (assets/calendar_signin.html) in node – Schlüssel 0..31, Nonce 200..215. */
    @Test
    fun `calendar page cipher decrypts on the panel`() {
        val key = ByteArray(32) { it.toByte() }
        val plain = HandoffCrypto.decrypt(
            key, HandoffCrypto.unb64("yMnKy8zNzs_Q0dLT1NXW1w")!!,
            HandoffCrypto.unb64("-e6eou2ZZBC1jvE-NeJH1Phh2hnWPiNNjxGbJ24")!!, HandoffCrypto.unb64("ICx7zgIT1TvdGRXvOVkdIaj7nOrBvk1Q-iWjcb526po")!!,
        )
        assertEquals("""{"k":"link","l":"webcal://x"}""", String(plain!!))
    }

    @Test
    fun `payload must match the mode`() {
        assertEquals(CalendarPayload.ICloud("a@b.c", "x-y"), CalendarHandoff.readPayload(obj("""{"k":"icloud","u":" a@b.c ","p":"x-y"}"""), HandoffMode.ICLOUD))
        assertNull(CalendarHandoff.readPayload(obj("""{"k":"link","l":"https://x"}"""), HandoffMode.ICLOUD))
        assertEquals(CalendarPayload.Link("webcal://x/y"), CalendarHandoff.readPayload(obj("""{"k":"link","l":"webcal://x/y"}"""), HandoffMode.LINK))
        assertNull(CalendarHandoff.readPayload(obj("""{"k":"link","l":""}"""), HandoffMode.LINK))
    }

    @Test
    fun `phone can add several links in one session`() = runBlocking {
        val got = mutableListOf<String>()
        val h = CalendarHandoff(HandoffMode.LINK, { "<html>k</html>" }, { p -> got += (p as CalendarPayload.Link).url; if (p.url.contains("bad")) Result.failure(CalHttpException(CalHttpException.Kind.NOT_FOUND)) else Result.success(Unit) }, { "kaputt" })
        val job = launch { h.run(30_000) }
        val st = withTimeout(5_000) { h.state.first { it.phase != HandoffPhase.STARTING } }
        assumeTrue("Kein Heimnetz auf diesem Rechner", st.phase == HandoffPhase.WAITING)
        val url = st.url!!
        val path = url.substringAfter("://").substringAfter('/').substringBefore('#')
        val port = url.substringAfter("://").substringBefore('/').substringAfterLast(':')
        val base = "http://127.0.0.1:$port/$path"
        val (key, _) = h.secretsForTest()
        fun sealed(json: String): String {
            val n = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
            val (c, t) = HandoffCrypto.encrypt(key, n, json.toByteArray())
            return """{"n":"${HandoffCrypto.b64(n)}","c":"${HandoffCrypto.b64(c)}","t":"${HandoffCrypto.b64(t)}"}"""
        }
        fun post(body: String): Int {
            val c = URL(base).openConnection() as HttpURLConnection
            c.requestMethod = "POST"; c.doOutput = true; c.outputStream.use { it.write(body.toByteArray()) }
            return c.responseCode
        }
        fun status() = (URL("$base/s").openConnection() as HttpURLConnection).inputStream.bufferedReader().readText()
        withContext(Dispatchers.IO) {
            assertEquals(200, post(sealed("""{"k":"link","l":"https://a/1.ics"}""")))
            withTimeout(5_000) { h.state.first { it.done == 1 && it.phase == HandoffPhase.WAITING } }
            assertEquals(200, post(sealed("""{"k":"link","l":"https://a/bad.ics"}""")))
            withTimeout(5_000) { h.state.first { it.phase == HandoffPhase.FAILED } }
            assertTrue(status().contains("kaputt"))
            assertEquals(200, post(sealed("""{"k":"link","l":"https://a/2.ics"}""")))
            withTimeout(5_000) { h.state.first { it.done == 2 } }
            assertTrue(status().contains("\"d\":2"))
        }
        assertEquals(listOf("https://a/1.ics", "https://a/bad.ics", "https://a/2.ics"), got)
        job.cancel()
    }
}
