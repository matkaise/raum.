package app.raum.calendar

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.net.URI
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.xml.parsers.DocumentBuilderFactory

/** Ein Kalender auf dem CalDAV-Server. [url] absolut. */
data class RemoteCalendar(val url: String, val name: String, val color: String?)

/**
 * CalDAV für iCloud (RFC 4791), nur lesen. Ablauf: Hauptadresse → eigene Kennung (current-user-principal) →
 * Kalenderordner (calendar-home-set) → Kalender darin → Termine je Kalender per Zeitraum-Abfrage. iCloud verlangt ein
 * App-spezifisches Passwort; ein falsches oder widerrufenes gibt 401.
 */
class CalDavClient(private val http: CalHttp, private val root: String = ICLOUD) {
    private fun auth(user: String, password: String) =
        "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray(Charsets.UTF_8))

    private fun dav(method: String, url: String, depth: Int, body: String, user: String, password: String): Pair<String, HttpResult> {
        val (finalUrl, r) = http.follow(
            method, url,
            mapOf("Authorization" to auth(user, password), "Depth" to depth.toString(), "Content-Type" to "application/xml; charset=utf-8"),
            body,
        )
        when {
            r.code == 401 || r.code == 403 -> throw CalHttpException(CalHttpException.Kind.AUTH, "HTTP ${r.code}")
            r.code == 404 -> throw CalHttpException(CalHttpException.Kind.NOT_FOUND, "HTTP 404")
            r.code !in 200..299 -> throw CalHttpException(CalHttpException.Kind.SERVER, "HTTP ${r.code}")
        }
        return finalUrl to r
    }

    /** Adresse des Kalenderordners des Kontos – prüft dabei Apple-ID und App-Passwort. */
    fun discoverHome(user: String, password: String): String {
        val (u1, r1) = dav("PROPFIND", root, 0, PROPFIND_PRINCIPAL, user, password)
        val principal = DavXml.responses(r1.body).firstNotNullOfOrNull { it.hrefIn(DAV, "current-user-principal") }
            ?: throw CalHttpException(CalHttpException.Kind.SERVER, "principal")
        val principalUrl = URI(u1).resolve(principal).toString()
        val (u2, r2) = dav("PROPFIND", principalUrl, 0, PROPFIND_HOME, user, password)
        val home = DavXml.responses(r2.body).firstNotNullOfOrNull { it.hrefIn(CALDAV, "calendar-home-set") }
            ?: throw CalHttpException(CalHttpException.Kind.SERVER, "calendar-home-set")
        return URI(u2).resolve(home).toString()
    }

    /** Kalender mit Terminen (keine Erinnerungslisten, Posteingang oder Papierkorb). */
    fun calendars(home: String, user: String, password: String): List<RemoteCalendar> {
        val (u, r) = dav("PROPFIND", home, 1, PROPFIND_CALENDARS, user, password)
        return DavXml.responses(r.body).mapNotNull { resp ->
            val type = resp.prop(DAV, "resourcetype") ?: return@mapNotNull null
            if (DavXml.child(type, CALDAV, "calendar") == null) return@mapNotNull null
            val comps = resp.prop(CALDAV, "supported-calendar-component-set")
            if (comps != null) {
                val names = DavXml.children(comps, CALDAV, "comp").map { it.getAttribute("name").uppercase() }
                if (names.isNotEmpty() && "VEVENT" !in names) return@mapNotNull null
            }
            val url = URI(u).resolve(resp.href).toString()
            val name = resp.prop(DAV, "displayname")?.textContent?.trim().orEmpty().ifEmpty { url.trimEnd('/').substringAfterLast('/') }
            val color = resp.prop(APPLE, "calendar-color")?.textContent?.trim()?.takeIf { it.startsWith("#") }
            RemoteCalendar(url, name, color)
        }
    }

    /** iCalendar-Texte aller Termine, die das Fenster berühren (Serien als Ganzes – aufgefächert wird lokal). */
    fun events(calendarUrl: String, from: Instant, to: Instant, user: String, password: String): List<String> {
        val body = """<?xml version="1.0" encoding="utf-8"?>
<c:calendar-query xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
  <d:prop><d:getetag/><c:calendar-data/></d:prop>
  <c:filter><c:comp-filter name="VCALENDAR"><c:comp-filter name="VEVENT"><c:time-range start="${STAMP.format(from)}" end="${STAMP.format(to)}"/></c:comp-filter></c:comp-filter></c:filter>
</c:calendar-query>"""
        val (_, r) = dav("REPORT", calendarUrl, 1, body, user, password)
        return DavXml.responses(r.body).mapNotNull { it.prop(CALDAV, "calendar-data")?.textContent?.takeIf { t -> t.contains("BEGIN:VCALENDAR") } }
    }

    companion object {
        const val ICLOUD = "https://caldav.icloud.com/"
        const val DAV = "DAV:"
        const val CALDAV = "urn:ietf:params:xml:ns:caldav"
        const val APPLE = "http://apple.com/ns/ical/"
        private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

        private const val PROPFIND_PRINCIPAL = """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:"><d:prop><d:current-user-principal/></d:prop></d:propfind>"""
        private const val PROPFIND_HOME = """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:prop><c:calendar-home-set/></d:prop></d:propfind>"""
        private const val PROPFIND_CALENDARS = """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav" xmlns:a="http://apple.com/ns/ical/">
  <d:prop><d:displayname/><d:resourcetype/><c:supported-calendar-component-set/><a:calendar-color/></d:prop>
</d:propfind>"""
    }
}

/** WebDAV-Antworten (207 Multi-Status) lesen. */
internal object DavXml {
    class Response(val href: String, private val props: List<Element>) {
        fun prop(ns: String, name: String): Element? = props.firstOrNull { it.namespaceURI == ns && it.localName == name }
        /** <prop><x><d:href>…</d:href></x></prop> */
        fun hrefIn(ns: String, name: String): String? = prop(ns, name)?.let { child(it, CalDavClient.DAV, "href") }?.textContent?.trim()?.ifEmpty { null }
    }

    fun responses(xml: String): List<Response> {
        val f = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        }
        val doc = runCatching { f.newDocumentBuilder().parse(xml.byteInputStream(Charsets.UTF_8)) }.getOrNull()
            ?: throw CalHttpException(CalHttpException.Kind.SERVER, "xml")
        val root = doc.documentElement ?: return emptyList()
        return children(root, CalDavClient.DAV, "response").mapNotNull { resp ->
            val href = child(resp, CalDavClient.DAV, "href")?.textContent?.trim() ?: return@mapNotNull null
            val props = children(resp, CalDavClient.DAV, "propstat")
                .filter { ps -> child(ps, CalDavClient.DAV, "status")?.textContent?.contains(" 200") != false }
                .flatMap { ps -> child(ps, CalDavClient.DAV, "prop")?.let { elements(it) }.orEmpty() }
            Response(href, props)
        }
    }

    private fun elements(e: Element): List<Element> {
        val out = mutableListOf<Element>()
        val nl = e.childNodes
        for (i in 0 until nl.length) (nl.item(i) as? Element)?.let(out::add)
        return out
    }

    fun children(e: Element, ns: String, name: String): List<Element> =
        elements(e).filter { it.nodeType == Node.ELEMENT_NODE && it.namespaceURI == ns && it.localName == name }

    fun child(e: Element, ns: String, name: String): Element? = children(e, ns, name).firstOrNull()
}
