package app.raum.panelapi

import app.raum.R
import app.raum.agent.AgentClient
import app.raum.diagnostics.EventLog
import app.raum.diagnostics.LogCategory
import app.raum.i18n.Strings
import app.raum.platform.display.DisplayController
import app.raum.platform.display.DisplayMode
import kotlinx.serialization.json.JsonPrimitive

/** [PanelControl] auf dem echten Panel: liest den [DisplayController] und schaltet über ihn. */
class DisplayPanelControl(
    private val display: DisplayController,
    private val log: EventLog,
    private val strings: Strings,
) : PanelControl {
    override fun snapshot() = PanelSnapshot(
        mode = display.mode.value,
        brightness = display.brightness.value,
        illuminance = display.currentLux.value,
        presence = display.currentNear.value,
    )

    override fun display(command: DisplayCommand, client: AgentClient) {
        val before = display.mode.value
        when (command) {
            DisplayCommand.ON -> display.wake()
            DisplayCommand.OFF -> display.turnOff()
            DisplayCommand.SCREENSAVER -> display.screensaver()
        }
        val after = display.mode.value
        if (after == before) return
        val msg = when (after) {
            DisplayMode.ACTIVE -> R.string.panel_api_log_on
            DisplayMode.SCREENSAVER -> R.string.panel_api_log_screensaver
            DisplayMode.OFF -> R.string.panel_api_log_off
        }
        log.info(LogCategory.SYSTEM, strings.get(msg, client.name))
    }
}

/** Kopplungsseite (assets/panel_api_pairing.html) in der Sprache des Panels. */
object PanelApiPage {
    const val ASSET = "panel_api_pairing.html"

    private fun html(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    private fun js(s: String) = JsonPrimitive(s).toString().replace("</", "<\\/")

    fun render(template: String, strings: Strings, lang: String): String {
        fun h(id: Int) = html(strings.get(id))
        fun j(id: Int) = js(strings.get(id))
        val values = mapOf(
            "LANG" to html(lang),
            "TITLE" to h(R.string.panel_api_page_title), "INTRO" to h(R.string.panel_api_page_intro), "RETRY" to h(R.string.agent_page_retry),
            "DONE_TITLE" to h(R.string.agent_page_done_title), "DONE_INTRO" to h(R.string.panel_api_page_done_intro),
            "YAML_LABEL" to h(R.string.panel_api_page_yaml_label), "CURL_LABEL" to h(R.string.panel_api_page_curl_label),
            "COPY" to h(R.string.agent_page_copy), "COPIED" to h(R.string.agent_page_copied),
            "ONCE" to h(R.string.panel_api_page_once), "RAW" to h(R.string.panel_api_page_raw),
            "T_CONFIRM" to j(R.string.agent_page_confirm), "T_DENIED" to j(R.string.agent_page_denied),
            "T_EXPIRED" to j(R.string.panel_api_page_expired), "T_CLOSED" to j(R.string.panel_api_page_closed), "T_NET" to j(R.string.agent_page_net),
            "N_LIGHT" to j(R.string.panel_api_ha_light), "N_PRESENCE" to j(R.string.panel_api_ha_presence),
            "N_BRIGHTNESS" to j(R.string.panel_api_ha_brightness), "N_DISPLAY" to j(R.string.panel_api_ha_display),
        )
        return Regex("\\{\\{([A-Z_0-9]+)\\}\\}").replace(template) { values[it.groupValues[1]] ?: "" }
    }
}
