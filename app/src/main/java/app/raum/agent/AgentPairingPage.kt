package app.raum.agent

import app.raum.R
import app.raum.i18n.Strings
import kotlinx.serialization.json.JsonPrimitive

/** Kopplungsseite (assets/agent_pairing.html) in der Sprache des Panels. */
object AgentPairingPage {
    const val ASSET = "agent_pairing.html"

    private fun html(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    private fun js(s: String) = JsonPrimitive(s).toString().replace("</", "<\\/")

    fun render(template: String, strings: Strings, lang: String): String {
        fun h(id: Int) = html(strings.get(id))
        fun j(id: Int) = js(strings.get(id))
        val values = mapOf(
            "LANG" to html(lang),
            "TITLE" to h(R.string.agent_page_title), "INTRO" to h(R.string.agent_page_intro), "RETRY" to h(R.string.agent_page_retry),
            "DONE_TITLE" to h(R.string.agent_page_done_title), "DONE_INTRO" to h(R.string.agent_page_done_intro),
            "CMD_LABEL" to h(R.string.agent_page_cmd_label), "JSON_LABEL" to h(R.string.agent_page_json_label),
            "COPY" to h(R.string.agent_page_copy), "COPIED" to h(R.string.agent_page_copied),
            "ONCE" to h(R.string.agent_page_once), "TRY" to h(R.string.agent_page_try),
            "T_CONFIRM" to j(R.string.agent_page_confirm), "T_DENIED" to j(R.string.agent_page_denied),
            "T_EXPIRED" to j(R.string.agent_page_expired), "T_CLOSED" to j(R.string.agent_page_closed), "T_NET" to j(R.string.agent_page_net),
        )
        return Regex("\\{\\{([A-Z_0-9]+)\\}\\}").replace(template) { values[it.groupValues[1]] ?: "" }
    }
}
