package app.raum.calendar

import app.raum.diagnostics.EventLog
import app.raum.i18n.XmlStrings
import app.raum.security.InMemorySecretStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64

/** Antwortet wie iCloud bzw. ein Kalender-Link; merkt sich die Anfragen. */
private class FakeCalHttp(var password: String = "abcd-efgh-ijkl-mnop") : CalHttp {
    val calls = mutableListOf<Pair<String, String>>()
    val links = mutableMapOf<String, HttpResult>()
    val authHeaders = mutableListOf<String?>()

    override fun request(method: String, url: String, headers: Map<String, String>, body: String?): HttpResult {
        calls += method to url
        links[url]?.let { return it }
        authHeaders += headers["Authorization"]
        val expected = "Basic " + Base64.getEncoder().encodeToString("ich@icloud.com:$password".toByteArray())
        if (headers["Authorization"] != expected) return HttpResult(401, emptyMap(), "")
        return when {
            method == "PROPFIND" && url == "https://caldav.icloud.com/" ->
                HttpResult(301, mapOf("location" to "https://p52-caldav.icloud.com/"), "")
            method == "PROPFIND" && url == "https://p52-caldav.icloud.com/" -> ms(
                """<d:response><d:href>/</d:href><d:propstat><d:prop><d:current-user-principal><d:href>/123/principal/</d:href></d:current-user-principal></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>""",
            )
            method == "PROPFIND" && url.endsWith("/123/principal/") -> ms(
                """<d:response><d:href>/123/principal/</d:href><d:propstat><d:prop><c:calendar-home-set><d:href>https://p52-caldav.icloud.com:443/123/calendars/</d:href></c:calendar-home-set></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>""",
            )
            method == "PROPFIND" && url.endsWith("/123/calendars/") -> ms(
                calResp("/123/calendars/", null, "<d:collection/>") +
                    calResp("/123/calendars/home/", "Familie", "<d:collection/><c:calendar/>", "VEVENT", "#9C93EEFF") +
                    calResp("/123/calendars/tasks/", "Erinnerungen", "<d:collection/><c:calendar/>", "VTODO") +
                    calResp("/123/calendars/anna/", "Anna", "<d:collection/><c:calendar/>", "VEVENT"),
            )
            method == "REPORT" && url.endsWith("/home/") -> ms(event("/123/calendars/home/1.ics", "f1", "Wochenmarkt", "20261114T100000"))
            method == "REPORT" && url.endsWith("/anna/") -> ms(event("/123/calendars/anna/2.ics", "a1", "Zahnarzt", "20261113T093000"))
            else -> HttpResult(404, emptyMap(), "")
        }
    }

    private fun ms(inner: String) = HttpResult(
        207, mapOf("content-type" to "application/xml"),
        """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav" xmlns:a="http://apple.com/ns/ical/">$inner</d:multistatus>""",
    )

    private fun calResp(href: String, name: String?, type: String, comp: String? = null, color: String? = null) =
        "<d:response><d:href>$href</d:href><d:propstat><d:prop>" +
            (name?.let { "<d:displayname>$it</d:displayname>" } ?: "") + "<d:resourcetype>$type</d:resourcetype>" +
            (comp?.let { "<c:supported-calendar-component-set><c:comp name=\"$it\"/></c:supported-calendar-component-set>" } ?: "") +
            (color?.let { "<a:calendar-color>$it</a:calendar-color>" } ?: "") +
            "</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>" +
            "<d:propstat><d:prop><d:getctag/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat></d:response>"

    private fun event(href: String, uid: String, title: String, start: String) =
        "<d:response><d:href>$href</d:href><d:propstat><d:prop><d:getetag>\"1\"</d:getetag><c:calendar-data>BEGIN:VCALENDAR&#13;\nVERSION:2.0&#13;\n" +
            "BEGIN:VEVENT&#13;\nUID:$uid&#13;\nSUMMARY:$title&#13;\nDTSTART;TZID=Europe/Zurich:$start&#13;\nDURATION:PT1H&#13;\nEND:VEVENT&#13;\nEND:VCALENDAR&#13;\n" +
            "</c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
}

class CalendarServiceTest {
    private val zone = ZoneId.of("Europe/Zurich")
    private val clock = Clock.fixed(Instant.parse("2026-11-13T07:03:00Z"), zone)

    private fun service(http: FakeCalHttp, secrets: InMemorySecretStore = InMemorySecretStore(), store: CalendarStore = InMemoryCalendarStore()) =
        CalendarService(store, secrets, http, EventLog(), XmlStrings("de"), clock = clock, zone = { zone })

    @Test
    fun `caldav discovery follows redirect and lists only event calendars`() {
        val http = FakeCalHttp()
        val dav = CalDavClient(http)
        val home = dav.discoverHome("ich@icloud.com", "abcd-efgh-ijkl-mnop")
        assertEquals("https://p52-caldav.icloud.com:443/123/calendars/", home)
        val cals = dav.calendars(home, "ich@icloud.com", "abcd-efgh-ijkl-mnop")
        assertEquals(listOf("Familie", "Anna"), cals.map { it.name })
        assertEquals("#9C93EEFF", cals.first().color)
        assertTrue("Zugang bleibt innerhalb von icloud.com", http.authHeaders.all { it != null })
    }

    @Test
    fun `connect icloud, fetch events and assign people`() = runBlocking {
        val http = FakeCalHttp()
        val secrets = InMemorySecretStore()
        val s = service(http, secrets)
        assertFalse(s.state.value.active)
        assertEquals(2, s.connectICloud(" ich@icloud.com ", "abcd efgh ijkl mnop").getOrThrow())
        s.refresh()
        val st = s.state.value
        assertTrue(st.active)
        assertEquals("i•••@icloud.com", st.config.sources.single().label)
        assertEquals(listOf("Zahnarzt", "Wochenmarkt"), st.visible.map { it.title })

        val anna = st.config.calendars.single { it.name == "Anna" }
        val pid = s.addPerson("Anna")!!
        assertEquals(pid, s.addPerson("anna"))
        s.setCalendarPerson(anna.id, pid)
        val zahn = s.state.value.visible.first()
        assertEquals("Anna", s.state.value.personOf(zahn)?.name)
        assertEquals(1, s.state.value.on(LocalDate.of(2026, 11, 13), zone).size)

        // Farbe: erst die der Person, eigene Wahl geht vor, „Automatisch“ wieder zurück
        val annaColor = s.state.value.person(pid)!!.color
        assertEquals(annaColor, s.state.value.tintOf(zahn))
        assertNull(s.state.value.tintOf(s.state.value.visible.last()))
        s.setCalendarTint(anna.id, 5)
        assertEquals(5, s.state.value.tintOf(zahn))
        s.refresh()
        assertEquals("eigene Farbe bleibt beim Holen", 5, s.state.value.calendar(anna.id)!!.tint)
        s.setCalendarTint(anna.id, null)
        assertEquals(annaColor, s.state.value.tintOf(zahn))

        // Kalender aus: Termine weg, beim nächsten Holen nicht mehr angefragt
        s.setCalendarEnabled(anna.id, false)
        http.calls.clear()
        s.refresh()
        assertEquals(listOf("Wochenmarkt"), s.state.value.visible.map { it.title })
        assertTrue(http.calls.none { it.second.endsWith("/anna/") })

        // Passwort bei Apple widerrufen → Anmeldefehler, Termine bleiben stehen
        http.password = "neu"
        s.refresh()
        assertEquals(CalHttpException.Kind.AUTH, s.state.value.status.values.single().error)
        assertEquals(listOf("Wochenmarkt"), s.state.value.visible.map { it.title })

        s.clearAll()
        assertFalse(s.state.value.active)
        assertNull(secrets.get("calendar." + st.config.sources.single().id))
    }

    @Test
    fun `wrong app password is rejected and nothing is stored`() = runBlocking {
        val secrets = InMemorySecretStore()
        val s = service(FakeCalHttp(), secrets)
        val r = s.connectICloud("ich@icloud.com", "falsch")
        assertEquals(CalHttpException.Kind.AUTH, (r.exceptionOrNull() as CalHttpException).kind)
        assertTrue(s.state.value.config.sources.isEmpty())
    }

    @Test
    fun `google link is added once, named and normalized`() = runBlocking {
        val http = FakeCalHttp()
        val url = "https://calendar.google.com/calendar/ical/x%40gmail.com/private-abc/basic.ics"
        http.links[url] = HttpResult(
            200, emptyMap(),
            "BEGIN:VCALENDAR\r\nX-WR-CALNAME:Fußball Junioren\r\nBEGIN:VEVENT\r\nUID:t\r\nSUMMARY:Training\r\nDTSTART;TZID=Europe/Zurich:20261113T150000\r\nDTEND;TZID=Europe/Zurich:20261113T163000\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n",
        )
        val secrets = InMemorySecretStore()
        val s = service(http, secrets)
        assertEquals("Fußball Junioren", s.addLink("  webcal://calendar.google.com/calendar/ical/x%40gmail.com/private-abc/basic.ics ").getOrThrow())
        assertEquals("Fußball Junioren", s.addLink(url).getOrThrow())
        val src = s.state.value.config.sources.single()
        assertEquals("calendar.google.com", src.host)
        assertTrue(CalendarService.isGoogle(src.host))
        assertEquals(url, String(secrets.get("calendar." + src.id)!!))
        assertEquals(listOf("Training"), s.state.value.visible.map { it.title })

        assertTrue(s.addLink("ftp://nope").isFailure)
        http.links["https://example.org/kein.ics"] = HttpResult(200, emptyMap(), "<html>")
        assertEquals(CalHttpException.Kind.INVALID, (s.addLink("https://example.org/kein.ics").exceptionOrNull() as CalHttpException).kind)

        s.removeSource(src.id)
        assertNull(secrets.get("calendar." + src.id))
        assertTrue(s.state.value.visible.isEmpty())
    }

    @Test
    fun `masking and link normalisation`() {
        assertEquals("a•••@icloud.com", CalendarService.mask("anna@icloud.com"))
        assertEquals("https://p01.icloud.com/x", CalendarService.normalizeLink("webcal://p01.icloud.com/x"))
        assertNull(CalendarService.normalizeLink("calendar"))
        assertTrue(sameSite("caldav.icloud.com", "p52-caldav.icloud.com"))
        assertFalse(sameSite("caldav.icloud.com", "evil.example.com"))
    }
}
