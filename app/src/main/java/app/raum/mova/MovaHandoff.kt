package app.raum.mova

import app.raum.platform.network.PhoneHandoff
import app.raum.platform.network.PhoneHandoff.Companion.text
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.SecureRandom
import java.time.Clock

/**
 * Anmeldung bei MOVA vom Handy aus (QR-Code). MOVA hat keine eigene Login-Seite wie Home Connect; deshalb bietet das
 * Panel für 5 Minuten selbst eine kleine Seite im Heimnetz an ([PhoneHandoff]). Die Seite verschlüsselt E-Mail und
 * Passwort schon auf dem Handy, das Panel entschlüsselt und meldet sich an. Danach wird der Server geschlossen.
 */
data class MovaCredentials(val email: String, val password: String, val region: MovaRegion)

class MovaHandoff(
    page: () -> String,
    onCredentials: suspend (MovaCredentials) -> Result<Unit>,
    clock: Clock = Clock.systemUTC(),
    random: SecureRandom = SecureRandom(),
) : PhoneHandoff<MovaCredentials>(
    pathPrefix = "m", page = page, read = ::readCredentials, onPayload = onCredentials,
    errorText = { e -> (e as? MovaException)?.detail ?: e.message }, clock = clock, random = random,
) {
    companion object {
        /** {e, p, r} */
        internal fun readCredentials(p: JsonObject): MovaCredentials? {
            val email = p.text("e")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 } ?: return null
            val password = p.text("p")?.takeIf { it.isNotEmpty() && it.length <= 200 } ?: return null
            val region = MovaRegion.entries.firstOrNull { it.code == p.text("r") } ?: MovaRegion.EU
            return MovaCredentials(email, password, region)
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
