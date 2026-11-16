package app.raum.agent

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Wege des Assistenten-Servers:
 * - `GET /` Kopplungsseite, `POST /pair` neue Anfrage, `GET /pair/<id>` Stand (nach Freigabe einmal mit Schlüssel)
 * - `POST /mcp` MCP (Bearer-Schlüssel), `GET`/`DELETE /mcp` → 405 (kein SSE, keine Sitzungen)
 *
 * Schutz gegen DNS-Rebinding: `Host` muss eine IP-Adresse, `localhost` oder ein `.local`-Name sein, und ein
 * mitgeschickter `Origin` muss genau zu diesem Host passen (nur die eigene Kopplungsseite schickt einen).
 */
class AgentRouter(
    private val clients: AgentClientStore,
    private val pairing: AgentPairing,
    private val mcp: McpEndpoint,
    private val page: () -> String,
    private val limiter: RequestLimiter,
    private val onActivity: (AgentClient) -> Unit = {},
) {
    suspend fun handle(req: HttpRequest): HttpResponse {
        if (!limiter.allow(req.remote)) return HttpResponse(429, "text/plain")
        val host = req.header("host")
        if (host == null || !isAllowedHost(host)) return HttpResponse(403, "text/plain", "Host not allowed")
        req.header("origin")?.let { origin ->
            if (!origin.equals("http://$host", ignoreCase = true)) return HttpResponse(403, "text/plain", "Origin not allowed")
        }
        return when {
            req.path == "/mcp" -> mcp(req)
            req.path == "/" && req.method == "GET" -> HttpResponse(200, "text/html; charset=utf-8", page(), PAGE_HEADERS)
            req.path == "/pair" && req.method == "POST" -> startPairing()
            req.path.startsWith("/pair/") && req.method == "GET" -> pollPairing(req.path.removePrefix("/pair/"), host)
            else -> HttpResponse(404, "text/plain")
        }
    }

    private suspend fun mcp(req: HttpRequest): HttpResponse {
        if (req.method != "POST") return HttpResponse(405, "text/plain", headers = mapOf("Allow" to "POST"))
        val auth = req.header("authorization")
        val token = auth?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()
        val client = clients.authenticate(token)
        if (client == null) {
            limiter.failure(req.remote)
            return HttpResponse(401, "application/json", """{"error":"invalid_token"}""", mapOf("WWW-Authenticate" to "Bearer realm=\"raum\""))
        }
        val type = req.header("content-type")
        if (type != null && !type.startsWith("application/json", ignoreCase = true)) return HttpResponse(415, "text/plain")
        clients.touch(client.id)
        onActivity(client)
        val body = mcp.handle(req.body, client) ?: return HttpResponse(202)
        return HttpResponse(200, "application/json", body)
    }

    private fun startPairing(): HttpResponse {
        val r = pairing.startRequest()
            ?: return HttpResponse(409, "application/json", """{"status":"closed"}""")
        return HttpResponse(200, "application/json", buildJsonObject { put("id", r.id); put("code", r.code) }.toString())
    }

    private fun pollPairing(id: String, host: String): HttpResponse {
        val (status, grant) = pairing.poll(id) ?: return HttpResponse(404, "application/json", """{"status":"unknown"}""")
        return HttpResponse(200, "application/json", buildJsonObject {
            put("status", status.name.lowercase())
            if (grant != null) {
                put("token", grant.token)
                put("name", grant.clientName)
                put("url", "http://$host/mcp")
            }
        }.toString())
    }

    companion object {
        private val PAGE_HEADERS = mapOf(
            "Content-Security-Policy" to "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; img-src data:; form-action 'none'; frame-ancestors 'none'; base-uri 'none'",
            "X-Frame-Options" to "DENY",
        )

        private val IPV4 = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
        private val NAME = Regex("""^[A-Za-z0-9-]{1,63}\.local$""")

        /** IP-Literal, localhost oder mDNS-Name – jeweils optional mit Port. */
        fun isAllowedHost(hostHeader: String): Boolean {
            val h = hostHeader.trim()
            if (h.startsWith("[")) {
                val inner = h.substringAfter('[').substringBefore(']')
                val rest = h.substringAfter(']', missingDelimiterValue = "x")
                return inner.isNotEmpty() && inner.matches(Regex("[0-9A-Fa-f:.]+")) && (rest.isEmpty() || rest.matches(Regex(":\\d{1,5}")))
            }
            val name = h.substringBefore(':')
            if (h.count { it == ':' } > 1) return false
            if (h.contains(':') && !h.substringAfter(':').matches(Regex("\\d{1,5}"))) return false
            return name.equals("localhost", ignoreCase = true) || IPV4.matches(name) || NAME.matches(name)
        }
    }
}
