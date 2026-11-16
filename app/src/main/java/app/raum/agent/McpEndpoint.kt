package app.raum.agent

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Ergebnis eines Werkzeugs: JSON für den Agenten; [isError] = der Agent soll nachbessern. */
data class ToolResult(val content: JsonElement, val isError: Boolean = false)

/** Die Werkzeuge, die ein bestimmter Assistent sehen und aufrufen darf. */
interface McpToolbox {
    fun definitions(client: AgentClient): List<JsonObject>
    suspend fun call(client: AgentClient, name: String, arguments: JsonObject): ToolResult?
}

/**
 * MCP über „Streamable HTTP“ – nur JSON-Antworten (kein SSE): Jede Anfrage wird sofort beantwortet.
 * Unterstützt initialize, ping, tools/list und tools/call; Benachrichtigungen werden mit 202 quittiert.
 */
class McpEndpoint(
    private val tools: McpToolbox,
    private val serverVersion: String,
    private val instructions: String,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** null = Benachrichtigung ohne Antwort (HTTP 202). */
    suspend fun handle(body: String, client: AgentClient): String? {
        val element = runCatching { json.parseToJsonElement(body) }.getOrNull()
            ?: return error(JsonNull, PARSE_ERROR, "Parse error")
        val msg = element as? JsonObject ?: return error(JsonNull, INVALID_REQUEST, "Batches are not supported")
        val id = msg["id"]
        val method = (msg["method"] as? JsonPrimitive)?.contentOrNull
        if (method == null) {
            // Antwort des Clients auf eine Server-Anfrage – wir stellen keine
            return if (id == null) null else error(id, INVALID_REQUEST, "Missing method")
        }
        if (id == null || id is JsonNull) return null // Benachrichtigung (z. B. notifications/initialized)
        val params = msg["params"] as? JsonObject ?: JsonObject(emptyMap())
        return try {
            when (method) {
                "initialize" -> result(id, initialize(params))
                "ping" -> result(id, JsonObject(emptyMap()))
                "tools/list" -> result(id, buildJsonObject { put("tools", JsonArray(tools.definitions(client))) })
                "tools/call" -> callTool(id, params, client)
                else -> error(id, METHOD_NOT_FOUND, "Method not found: $method")
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            error(id, INTERNAL_ERROR, "Internal error")
        }
    }

    private fun initialize(params: JsonObject): JsonObject {
        val requested = (params["protocolVersion"] as? JsonPrimitive)?.contentOrNull
        val version = requested?.takeIf { it in SUPPORTED_VERSIONS } ?: SUPPORTED_VERSIONS.first()
        return buildJsonObject {
            put("protocolVersion", version)
            putJsonObject("capabilities") { putJsonObject("tools") { put("listChanged", false) } }
            putJsonObject("serverInfo") {
                put("name", "raum")
                put("title", "raum. smart home panel")
                put("version", serverVersion)
            }
            put("instructions", instructions)
        }
    }

    private suspend fun callTool(id: JsonElement, params: JsonObject, client: AgentClient): String {
        val name = (params["name"] as? JsonPrimitive)?.contentOrNull ?: return error(id, INVALID_PARAMS, "Missing tool name")
        val args = when (val a = params["arguments"]) {
            null, JsonNull -> JsonObject(emptyMap())
            is JsonObject -> a
            else -> return error(id, INVALID_PARAMS, "arguments must be an object")
        }
        val r = tools.call(client, name, args) ?: return error(id, INVALID_PARAMS, "Unknown tool: $name")
        return result(id, buildJsonObject {
            put("content", buildJsonArray {
                add(buildJsonObject { put("type", "text"); put("text", json.encodeToString(JsonElement.serializer(), r.content)) })
            })
            if (r.content is JsonObject) put("structuredContent", r.content)
            put("isError", r.isError)
        })
    }

    private fun result(id: JsonElement, result: JsonObject): String =
        buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", result) }.toString()

    private fun error(id: JsonElement, code: Int, message: String): String = buildJsonObject {
        put("jsonrpc", "2.0"); put("id", id)
        putJsonObject("error") { put("code", code); put("message", message) }
    }.toString()

    companion object {
        /** Neueste zuerst – die erste ist die Antwort, wenn der Client eine unbekannte verlangt. */
        val SUPPORTED_VERSIONS = listOf("2025-11-25", "2025-06-18", "2025-03-26")
        const val PARSE_ERROR = -32700
        const val INVALID_REQUEST = -32600
        const val METHOD_NOT_FOUND = -32601
        const val INVALID_PARAMS = -32602
        const val INTERNAL_ERROR = -32603
    }
}
