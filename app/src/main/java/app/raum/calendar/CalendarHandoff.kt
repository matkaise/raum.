package app.raum.calendar

import app.raum.platform.network.HandoffPageTemplate
import app.raum.platform.network.PhoneHandoff
import app.raum.platform.network.PhoneHandoff.Companion.text
import kotlinx.serialization.json.JsonObject
import java.security.SecureRandom
import java.time.Clock

/** Was das Handy schickt: iCloud-Zugang oder ein Kalender-Link. */
sealed interface CalendarPayload {
    data class ICloud(val appleId: String, val password: String) : CalendarPayload
    data class Link(val url: String) : CalendarPayload
}

enum class HandoffMode(val code: String) { ICLOUD("icloud"), LINK("link") }

/**
 * Kalender vom Handy aus verbinden (QR-Code): Apple-ID und App-Passwort bzw. Links werden dort eingetippt oder
 * eingefügt – am Wandpanel wäre das mühsam. Links: mehrere nacheinander in einer Sitzung.
 */
class CalendarHandoff(
    mode: HandoffMode,
    page: () -> String,
    onPayload: suspend (CalendarPayload) -> Result<Unit>,
    errorText: (Throwable) -> String?,
    clock: Clock = Clock.systemUTC(),
    random: SecureRandom = SecureRandom(),
) : PhoneHandoff<CalendarPayload>(
    pathPrefix = "k", page = page, read = { readPayload(it, mode) }, onPayload = onPayload, errorText = errorText,
    repeatable = mode == HandoffMode.LINK, clock = clock, random = random,
) {
    companion object {
        const val LIFETIME_MS = 10 * 60_000L

        internal fun readPayload(p: JsonObject, mode: HandoffMode): CalendarPayload? = when (p.text("k")) {
            "icloud" -> if (mode != HandoffMode.ICLOUD) null else {
                val u = p.text("u")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 }
                val pw = p.text("p")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 100 }
                if (u != null && pw != null) CalendarPayload.ICloud(u, pw) else null
            }
            "link" -> if (mode != HandoffMode.LINK) null else
                p.text("l")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 2_000 }?.let { CalendarPayload.Link(it) }
            else -> null
        }
    }
}

/** Texte der Handy-Seite in der Sprache des Panels. */
data class CalendarPageTexts(
    val lang: String, val title: String, val intro: String, val step1: String, val step2: String, val step3: String,
    val user: String, val password: String, val link: String, val submit: String, val lock: String,
    val busy: String, val ok: String, val fail: String, val expired: String, val noKey: String, val net: String,
)

object CalendarHandoffPage {
    const val ASSET = "calendar_signin.html"

    fun render(template: String, t: CalendarPageTexts, mode: HandoffMode): String = with(HandoffPageTemplate) {
        fill(
            template,
            mapOf(
                "LANG" to html(t.lang), "TITLE" to html(t.title), "INTRO" to html(t.intro),
                "STEP1" to html(t.step1), "STEP2" to html(t.step2), "STEP3" to html(t.step3),
                "USER" to html(t.user), "PASSWORD" to html(t.password), "LINK" to html(t.link), "SUBMIT" to html(t.submit), "LOCK" to html(t.lock),
                "T_BUSY" to js(t.busy), "T_OK" to js(t.ok), "T_FAIL" to js(t.fail), "T_EXPIRED" to js(t.expired), "T_NOKEY" to js(t.noKey), "T_NET" to js(t.net),
                "MODE" to js(mode.code),
            ),
        )
    }
}
