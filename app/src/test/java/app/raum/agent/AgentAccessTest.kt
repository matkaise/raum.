package app.raum.agent

import app.raum.automation.TestClock
import app.raum.security.InMemoryKeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.time.ZoneId
import java.time.ZonedDateTime

class AgentClientStoreTest {
    private val kv = InMemoryKeyValueStore()
    private val store = AgentClientStore(kv)

    @Test
    fun tokenIsStoredOnlyAsHash() {
        val (client, token) = store.add("Claude")
        assertTrue(token.startsWith(AgentClientStore.TOKEN_PREFIX))
        assertFalse(kv.getString("agent_clients")!!.contains(token))
        assertEquals(client.id, store.authenticate(token)?.id)
        assertNull(store.authenticate(token + "x"))
        assertNull(store.authenticate(null))
        // überlebt einen Neustart
        assertEquals(client.id, AgentClientStore(kv).authenticate(token)?.id)
    }

    @Test
    fun replaceTokenInvalidatesOldOne() {
        val (client, old) = store.add("Claude")
        val new = store.replaceToken(client.id)!!
        assertNotEquals(old, new)
        assertNull(store.authenticate(old))
        assertEquals(client.id, store.authenticate(new)?.id)
    }

    @Test
    fun removeAndClear() {
        val (a, ta) = store.add("A")
        val (_, tb) = store.add("B")
        store.remove(a.id)
        assertNull(store.authenticate(ta))
        assertNotNull(store.authenticate(tb))
        store.clearAll()
        assertNull(store.authenticate(tb))
        assertNull(kv.getString("agent_clients"))
    }

    @Test
    fun nextNameCounts() {
        assertEquals("KI-Assistent", store.nextName("KI-Assistent"))
        store.add("KI-Assistent")
        assertEquals("KI-Assistent 2", store.nextName("KI-Assistent"))
    }
}

class AgentPairingTest {
    private val clock = TestClock(ZonedDateTime.of(2026, 11, 16, 10, 0, 0, 0, ZoneId.of("Europe/Zurich")))
    private val clients = AgentClientStore(InMemoryKeyValueStore(), clock)
    private val pairing = AgentPairing(clients, clock)

    @Test
    fun noRequestsWhileClosed() {
        assertNull(pairing.startRequest())
    }

    @Test
    fun approveThenCollectOnce() {
        pairing.open("KI-Assistent")
        val req = pairing.startRequest()!!
        assertEquals(6, req.code.length)
        assertEquals(PairingStatus.WAITING, pairing.poll(req.id)!!.first)
        assertTrue(clients.clients.value.isEmpty())

        assertTrue(pairing.approve())
        // Erst beim Abholen entsteht der Assistent
        val (status, grant) = pairing.poll(req.id)!!
        assertEquals(PairingStatus.APPROVED, status)
        assertEquals("KI-Assistent", grant!!.clientName)
        assertNotNull(clients.authenticate(grant.token))
        // Fenster ist danach zu, ein zweites Abholen gibt nichts
        assertNull(pairing.poll(req.id))
        assertFalse(pairing.isOpen())
    }

    @Test
    fun unknownIdGetsNothing() {
        pairing.open("KI-Assistent")
        pairing.startRequest()
        pairing.approve()
        assertNull(pairing.poll("guess"))
        assertTrue(clients.clients.value.isEmpty())
    }

    @Test
    fun denied() {
        pairing.open("KI-Assistent")
        val req = pairing.startRequest()!!
        pairing.deny()
        assertEquals(PairingStatus.DENIED, pairing.poll(req.id)!!.first)
        assertFalse(pairing.approve())
        assertTrue(clients.clients.value.isEmpty())
    }

    @Test
    fun windowExpires() {
        pairing.open("KI-Assistent")
        val req = pairing.startRequest()!!
        pairing.approve()
        clock.now = clock.now.plus(AgentPairing.WINDOW).plusSeconds(1)
        assertNull(pairing.poll(req.id))
        assertTrue(clients.clients.value.isEmpty())
        assertNull(pairing.startRequest())
    }

    @Test
    fun reconnectReplacesKey() {
        val (client, old) = clients.add("Claude")
        pairing.open("KI-Assistent", replaceClientId = client.id)
        val req = pairing.startRequest()!!
        pairing.approve()
        val grant = pairing.poll(req.id)!!.second!!
        assertEquals("Claude", grant.clientName)
        assertEquals(1, clients.clients.value.size)
        assertNull(clients.authenticate(old))
        assertEquals(client.id, clients.authenticate(grant.token)?.id)
    }

    @Test
    fun limitedRequestsPerWindow() {
        pairing.open("KI-Assistent")
        repeat(10) { assertNotNull(pairing.startRequest()) }
        assertNull(pairing.startRequest())
    }
}

class AgentHttpTest {
    private val local = InetAddress.getByName("192.168.1.20")

    private fun parse(raw: String) = AgentHttpServer.readRequest(ByteArrayInputStream(raw.toByteArray()), local)

    @Test
    fun parsesPostWithBody() {
        val r = parse("POST /mcp?x=1 HTTP/1.1\r\nHost: 192.168.1.40:8790\r\nContent-Length: 2\r\nAuthorization: Bearer abc\r\n\r\n{}")!!
        assertEquals("POST", r.method)
        assertEquals("/mcp", r.path)
        assertEquals("{}", r.body)
        assertEquals("Bearer abc", r.header("Authorization"))
    }

    @Test
    fun rejectsOversizedAndChunked() {
        fun status(raw: String) = runCatching { parse(raw) }.exceptionOrNull().let { (it as HttpParseException).status }
        assertEquals(413, status("POST /mcp HTTP/1.1\r\nContent-Length: ${AgentHttpServer.MAX_BODY + 1}\r\n\r\n"))
        assertEquals(411, status("POST /mcp HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n"))
        assertEquals(431, status("GET / HTTP/1.1\r\nX: ${"a".repeat(AgentHttpServer.MAX_HEAD)}\r\n\r\n"))
        assertEquals(400, status("NONSENSE\r\n\r\n"))
    }

    @Test
    fun emptyConnectionIsNoRequest() {
        assertNull(parse(""))
    }

    @Test
    fun allowedHostsBlockDnsRebinding() {
        assertTrue(AgentRouter.isAllowedHost("192.168.1.40:8790"))
        assertTrue(AgentRouter.isAllowedHost("localhost:8790"))
        assertTrue(AgentRouter.isAllowedHost("raum-panel.local:8790"))
        assertTrue(AgentRouter.isAllowedHost("[fd00::1]:8790"))
        assertFalse(AgentRouter.isAllowedHost("evil.example.com:8790"))
        assertFalse(AgentRouter.isAllowedHost("192.168.1.40.nip.io"))
        assertFalse(AgentRouter.isAllowedHost("192.168.1.40:abc"))
    }

    @Test
    fun limiterBlocksAfterFailures() {
        val clock = TestClock(ZonedDateTime.of(2026, 11, 16, 10, 0, 0, 0, ZoneId.of("UTC")))
        val l = RequestLimiter(clock, perMinute = 3, maxFailures = 2)
        assertTrue(l.allow(local)); assertTrue(l.allow(local)); assertTrue(l.allow(local))
        assertFalse(l.allow(local))
        clock.now = clock.now.plusMinutes(1)
        assertTrue(l.allow(local))
        l.failure(local); l.failure(local)
        assertFalse(l.allow(local))
        clock.now = clock.now.plusMinutes(11)
        assertTrue(l.allow(local))
    }
}
