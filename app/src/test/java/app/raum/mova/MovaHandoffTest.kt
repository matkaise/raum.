package app.raum.mova

import app.raum.platform.network.HandoffCrypto as MovaHandoffCrypto
import app.raum.platform.network.HandoffPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

class MovaHandoffTest {

    /** Erzeugt von der Handy-Seite (assets/mova_signin.html) in node – Schlüssel 0..31, Nonce 200..215. */
    @Test
    fun `page cipher decrypts on the panel`() {
        val key = ByteArray(32) { it.toByte() }
        val n = MovaHandoffCrypto.unb64("yMnKy8zNzs_Q0dLT1NXW1w")!!
        val c = MovaHandoffCrypto.unb64("-e6Qou2ZfByokZN3b-8InrZzkRTHOG1bgk7BPzE5j7hA2dW-gSmB_GeMlrjMPirxaD2Fpune")!!
        val t = MovaHandoffCrypto.unb64("BZ_FVMqu4OqLKCMD1sMUmAboDoD0fgwV5Fp33AxOsZQ")!!
        assertArrayEquals(ByteArray(16) { (200 + it).toByte() }, n)
        val plain = MovaHandoffCrypto.decrypt(key, n, c, t)!!
        assertEquals("""{"e":"test@example.org","p":"pässwört-123","r":"eu"}""", String(plain))
        // Verändertes Chiffrat oder falscher Schlüssel → abgelehnt
        assertNull(MovaHandoffCrypto.decrypt(key, n, c.copyOf().also { it[3] = (it[3].toInt() xor 1).toByte() }, t))
        assertNull(MovaHandoffCrypto.decrypt(ByteArray(32), n, c, t))
    }

    private fun sealed(h: MovaHandoff, json: String, nonce: ByteArray = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }): String {
        val (key, _) = h.secretsForTest()
        val (c, t) = MovaHandoffCrypto.encrypt(key, nonce, json.toByteArray())
        return """{"n":"${MovaHandoffCrypto.b64(nonce)}","c":"${MovaHandoffCrypto.b64(c)}","t":"${MovaHandoffCrypto.b64(t)}"}"""
    }

    @Test
    fun `parse reads credentials once per nonce`() {
        val h = MovaHandoff({ "" }, { Result.success(Unit) })
        val body = sealed(h, """{"e":" ich@example.org ","p":"x y","r":"us"}""", ByteArray(16) { 1 })
        assertEquals(MovaCredentials("ich@example.org", "x y", MovaRegion.US), h.parse(body))
        assertNull("Wiederholung abgelehnt", h.parse(body))
        assertNull(h.parse("""{"n":"AAAA","c":"AA","t":"AA"}"""))
    }

    @Test
    fun `phone flow over http signs in and reports the result`() = runBlocking {
        var got: MovaCredentials? = null
        val h = MovaHandoff({ "<html>raum</html>" }, { got = it; Result.success(Unit) })
        val job = launch { h.run(30_000) }
        val st = withTimeout(5_000) { h.state.first { it.phase != HandoffPhase.STARTING } }
        assumeTrue("Kein Heimnetz auf diesem Rechner", st.phase == HandoffPhase.WAITING)
        val url = st.url!!
        assertTrue(url.contains("#k="))
        // Über Loopback statt LAN-Adresse (gilt ebenfalls als Heimnetz); der Schlüssel geht nie mit
        val path = url.substringAfter("://").substringAfter('/').substringBefore('#')
        val port = url.substringAfter("://").substringBefore('/').substringAfterLast(':')
        val base = "http://127.0.0.1:$port/$path"
        fun http(method: String, u: String, body: String? = null): Pair<Int, String> {
            val c = URL(u).openConnection() as HttpURLConnection
            c.requestMethod = method
            if (body != null) { c.doOutput = true; c.setRequestProperty("Content-Type", "application/json"); c.outputStream.use { it.write(body.toByteArray()) } }
            val code = c.responseCode
            return code to ((if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty())
        }
        withContext(Dispatchers.IO) {
            assertEquals(200 to "<html>raum</html>", http("GET", base))
            assertEquals(404, http("GET", "http://127.0.0.1:$port/m/falsch").first)
            assertEquals(200, http("POST", base, sealed(h, """{"e":"a@b.c","p":"pw","r":"eu"}""")).first)
            withTimeout(5_000) { h.state.first { it.phase == HandoffPhase.DONE } }
            assertTrue(http("GET", "$base/s").second.contains("\"ok\""))
        }
        assertEquals(MovaCredentials("a@b.c", "pw", MovaRegion.EU), got)
        job.cancel()
    }
}
