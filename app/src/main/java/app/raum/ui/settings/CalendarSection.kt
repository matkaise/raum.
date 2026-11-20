package app.raum.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.raum.R
import app.raum.calendar.CalHttpException
import app.raum.calendar.CalMeta
import app.raum.calendar.CalSourceKind
import app.raum.calendar.CalSourceMeta
import app.raum.calendar.CalendarHandoff
import app.raum.calendar.CalendarHandoffPage
import app.raum.calendar.CalendarPageTexts
import app.raum.calendar.CalendarPayload
import app.raum.calendar.CalendarService
import app.raum.calendar.CalendarState
import app.raum.calendar.HandoffMode
import app.raum.calendar.PersonColors
import app.raum.platform.network.HandoffPhase
import app.raum.ui.calendar.Ink
import app.raum.ui.calendar.tintDot
import app.raum.ui.calendar.tintFill
import app.raum.ui.calendar.personFill
import app.raum.ui.components.QrCode
import app.raum.ui.components.RaumDialog
import app.raum.ui.household.hm
import app.raum.ui.household.rememberNow
import app.raum.ui.theme.LocalGlass
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import java.time.Duration

/** Was hinzugefügt wird – iCloud-Konto, Google-Link oder anderer Link (beide als Link). */
private enum class AddChoice { ICLOUD, GOOGLE, OTHER }

@Composable
fun calendarSummary(service: CalendarService = koinInject()): String {
    val st by service.state.collectAsStateWithLifecycle()
    val src = st.config.sources.filter { it.enabled }
    if (src.isEmpty()) return stringResource(R.string.cal_status_off)
    return listOfNotNull(
        "iCloud".takeIf { src.any { it.kind == CalSourceKind.ICLOUD } },
        "Google".takeIf { src.any { it.kind == CalSourceKind.LINK && CalendarService.isGoogle(it.host) } },
        stringResource(R.string.cal_other_links).takeIf { src.any { it.kind == CalSourceKind.LINK && !CalendarService.isGoogle(it.host) } },
    ).joinToString(" · ")
}

@Composable
fun CalendarSection(service: CalendarService = koinInject()) {
    val st by service.state.collectAsStateWithLifecycle()
    val g = LocalGlass.current
    var adding by remember { mutableStateOf<AddChoice?>(null) }
    var editing by remember { mutableStateOf<String?>(null) }

    ServiceHero(
        Icons.Outlined.CalendarMonth, Color(0xFFE3EEFB), Color(0xFF3A78C2),
        stringResource(R.string.settings_calendar), stringResource(R.string.cal_hero_sub),
        info = stringResource(R.string.cal_settings_explain),
    ) {
        if (st.config.sources.isNotEmpty()) ActionPill(stringResource(R.string.cal_add_source), Icons.Outlined.Add) { adding = AddChoice.GOOGLE }
    }

    if (st.config.sources.isEmpty()) {
        // Noch nichts verbunden: Auswahl und QR-Code gleich hier
        Group(stringResource(R.string.cal_connect_title)) { ConnectPanel(service, AddChoice.ICLOUD, onDone = {}) }
        return
    }

    Group(stringResource(R.string.cal_sources)) {
        val icloud = st.config.sources.filter { it.kind == CalSourceKind.ICLOUD }
        val google = st.config.sources.filter { it.kind == CalSourceKind.LINK && CalendarService.isGoogle(it.host) }
        val other = st.config.sources.filter { it.kind == CalSourceKind.LINK && !CalendarService.isGoogle(it.host) }
        icloud.forEach { s ->
            SourceRow(
                Icons.Outlined.Cloud, Color(0xFFE3EEFB), Color(0xFF3A78C2), stringResource(R.string.cal_icloud),
                listOf(s.label, stringResource(R.string.cal_app_password)), st, listOf(s), service,
                actions = {
                    if (st.status[s.id]?.error == CalHttpException.Kind.AUTH) ActionPill(stringResource(R.string.cal_reconnect), primary = true) { adding = AddChoice.ICLOUD }
                    ActionPill(stringResource(R.string.cal_remove)) { service.removeSource(s.id) }
                },
            )
        }
        if (google.isNotEmpty()) SourceRow(
            Icons.Outlined.CalendarMonth, Color(0xFFE2F4E7), Color(0xFF2F8A55), stringResource(R.string.cal_google),
            listOf(pluralStringResource(R.plurals.cal_links_count, google.size, google.size)), st, google, service,
        )
        if (other.isNotEmpty()) SourceRow(
            Icons.Outlined.Link, Color(0xFFEDEBF4), Color(0xFF6D6372), stringResource(R.string.cal_other_links),
            listOf(pluralStringResource(R.plurals.cal_links_count, other.size, other.size)), st, other, service,
        )
    }

    Group(stringResource(R.string.cal_calendars), trailing = { Text(stringResource(R.string.cal_person_hint), color = g.soft, fontSize = 13.sp) }) {
        val ordered = st.config.sources.flatMap { s -> st.config.calendars.filter { it.sourceId == s.id } }
        ordered.forEachIndexed { i, cal ->
            if (i > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(g.ink.copy(alpha = 0.08f)))
            CalendarRow(st, cal, service, onEdit = { editing = cal.id })
        }
    }

    adding?.let { choice ->
        RaumDialog(
            title = stringResource(R.string.cal_connect_title), onDismiss = { adding = null }, width = 1040.dp,
            confirmButton = { TextButton(onClick = { adding = null }) { Text(stringResource(R.string.action_done)) } },
        ) { ConnectPanel(service, choice, onDone = { adding = null }) }
    }
    editing?.let { id -> st.calendar(id)?.let { cal -> CalendarDialog(st, cal, service) { editing = null } } ?: run { editing = null } }
}

@Composable
private fun SourceRow(
    icon: ImageVector, bg: Color, fg: Color, title: String, details: List<String>, st: CalendarState, sources: List<CalSourceMeta>,
    service: CalendarService, actions: @Composable () -> Unit = {},
) {
    val g = LocalGlass.current
    val status = sources.mapNotNull { st.status[it.id] }
    val updated = status.mapNotNull { it.updatedAt }.maxOrNull()
    val error = status.firstNotNullOfOrNull { it.error }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        IconDisk(icon, bg, fg, 44)
        Column(Modifier.weight(1f)) {
            Text(title, color = g.ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            val sub = details + listOfNotNull(updated?.let { stringResource(R.string.cal_updated, hm(it)) })
            Text(sub.joinToString(" · "), color = g.soft, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            error?.let {
                Text(
                    stringResource(
                        when (it) {
                            CalHttpException.Kind.AUTH -> R.string.cal_error_auth
                            CalHttpException.Kind.NOT_FOUND, CalHttpException.Kind.INVALID -> R.string.cal_error_link
                            else -> R.string.cal_error_network
                        },
                    ),
                    color = Color(0xFFB3261E), fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                )
            }
        }
        if (st.loading) CircularProgressIndicator(Modifier.size(20.dp), color = g.ink, strokeWidth = 2.dp)
        actions()
        GlassSwitch(sources.all { it.enabled }) { on -> sources.forEach { service.setSourceEnabled(it.id, on) } }
    }
}

@Composable
private fun CalendarRow(st: CalendarState, cal: CalMeta, service: CalendarService, onEdit: () -> Unit) {
    val g = LocalGlass.current
    val src = st.source(cal.sourceId)
    val person = st.person(cal.personId)
    val srcName = when {
        src?.kind == CalSourceKind.ICLOUD -> "iCloud"
        CalendarService.isGoogle(src?.host) -> "Google"
        else -> src?.host
    }
    Row(Modifier.height(54.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        // Farbpunkt: antippen = Farbe ändern
        Box(
            Modifier.size(40.dp).clip(CircleShape).clickable(enabled = cal.enabled, onClickLabel = stringResource(R.string.cal_color), onClick = onEdit),
            contentAlignment = Alignment.Center,
        ) { Box(Modifier.size(22.dp).clip(CircleShape).background(if (cal.enabled) tintDot(st.tintOf(cal)) else g.ink.copy(alpha = 0.25f))) }
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Text(cal.name, color = g.ink.copy(alpha = if (cal.enabled) 1f else 0.6f), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Text(
                listOfNotNull(srcName, stringResource(R.string.cal_hidden).takeUnless { cal.enabled }).joinToString(" · ", prefix = "  · "),
                color = g.soft, fontSize = 13.sp, maxLines = 1,
            )
        }
        if (cal.enabled) {
            Row(
                Modifier.height(40.dp).clip(RoundedCornerShape(20.dp)).background(g.ink.copy(alpha = 0.07f)).clickable(onClick = onEdit).padding(start = 6.dp, end = 14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(Modifier.size(28.dp).clip(CircleShape).background(personFill(person)), contentAlignment = Alignment.Center) {
                    if (person != null) Text(person.name.take(1).uppercase(), color = Ink, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                Text(person?.name ?: stringResource(R.string.cal_everyone), color = g.ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        if (src?.kind == CalSourceKind.LINK) {
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(g.ink.copy(alpha = 0.07f)).clickable { service.removeSource(src.id) },
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Outlined.Close, stringResource(R.string.cal_remove), Modifier.size(18.dp), tint = g.ink) }
        }
        GlassSwitch(cal.enabled) { service.setCalendarEnabled(cal.id, it) }
    }
}

/** Ein Kalender: eigene Farbe und wem er gehört. */
@Composable
private fun CalendarDialog(st: CalendarState, cal: CalMeta, service: CalendarService, onDismiss: () -> Unit) {
    val g = LocalGlass.current
    var name by remember { mutableStateOf("") }
    RaumDialog(
        title = cal.name, onDismiss = onDismiss, width = 680.dp,
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_done)) } },
    ) {
        Text(stringResource(R.string.cal_color), color = g.soft, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            // Automatisch = Farbe der Person (bzw. „Alle“)
            val auto = st.person(cal.personId)?.color
            Row(
                Modifier.height(48.dp).clip(RoundedCornerShape(24.dp)).background(if (cal.tint == null) g.ink else g.ink.copy(alpha = 0.07f))
                    .clickable { service.setCalendarTint(cal.id, null) }.padding(start = 8.dp, end = 16.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(Modifier.size(32.dp).clip(CircleShape).background(tintFill(auto)))
                Text(stringResource(R.string.cal_color_auto), color = if (cal.tint == null) onInk() else g.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
            (0 until PersonColors.COUNT).forEach { i ->
                val on = cal.tint == i
                Box(
                    Modifier.size(48.dp).clip(CircleShape).background(if (on) g.ink else Color.Transparent).clickable { service.setCalendarTint(cal.id, i) }.padding(4.dp)
                        .clip(CircleShape).background(tintFill(i)),
                    contentAlignment = Alignment.Center,
                ) { if (on) Icon(Icons.Outlined.Check, null, Modifier.size(20.dp), tint = Ink) }
            }
        }
        Text(stringResource(R.string.cal_belongs_to), color = g.soft, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PersonChoice(null, null, cal.personId == null) { service.setCalendarPerson(cal.id, null) }
            st.config.people.forEach { p ->
                PersonChoice(p, p.name, cal.personId == p.id, onRemove = { service.removePerson(p.id) }) { service.setCalendarPerson(cal.id, p.id) }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(
                name, { name = it.take(24) }, singleLine = true, label = { Text(stringResource(R.string.cal_new_person)) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), modifier = Modifier.weight(1f),
            )
            ActionPill(stringResource(R.string.cal_add), Icons.Outlined.Add, primary = true, enabled = name.isNotBlank()) {
                service.addPerson(name)?.let { service.setCalendarPerson(cal.id, it) }
                name = ""
            }
        }
    }
}

@Composable
private fun PersonChoice(p: app.raum.calendar.CalPerson?, name: String?, selected: Boolean, onRemove: (() -> Unit)? = null, onPick: () -> Unit) {
    val g = LocalGlass.current
    Row(
        Modifier.height(48.dp).clip(RoundedCornerShape(24.dp)).background(if (selected) g.ink else g.ink.copy(alpha = 0.07f)).clickable(onClick = onPick)
            .padding(start = 8.dp, end = if (onRemove != null) 4.dp else 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(32.dp).clip(CircleShape).background(personFill(p)), contentAlignment = Alignment.Center) {
            if (p != null) Text(p.name.take(1).uppercase(), color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        Text(name ?: stringResource(R.string.cal_everyone), color = if (selected) onInk() else g.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        onRemove?.let {
            Box(Modifier.size(40.dp).clip(CircleShape).clickable(onClick = it), contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.Close, stringResource(R.string.cal_delete_person, name.orEmpty()), Modifier.size(16.dp), tint = if (selected) onInk() else g.soft)
            }
        }
    }
}

// ------------------------------------------------------------------------------------------------
// Verbinden: Quelle wählen, QR-Code fürs Handy, Eintippen als Ausweg
// ------------------------------------------------------------------------------------------------

@Composable
private fun ConnectPanel(service: CalendarService, initial: AddChoice, onDone: () -> Unit) {
    var choice by remember { mutableStateOf(initial) }
    var manual by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ChoiceCard(Icons.Outlined.Cloud, Color(0xFF3A78C2), stringResource(R.string.cal_icloud), stringResource(R.string.cal_icloud_choice), choice == AddChoice.ICLOUD, Modifier.weight(1f)) { choice = AddChoice.ICLOUD }
            ChoiceCard(Icons.Outlined.CalendarMonth, Color(0xFF2F8A55), stringResource(R.string.cal_google), stringResource(R.string.cal_google_choice), choice == AddChoice.GOOGLE, Modifier.weight(1f)) { choice = AddChoice.GOOGLE }
            ChoiceCard(Icons.Outlined.Link, Color(0xFF6D6372), stringResource(R.string.cal_other_link), stringResource(R.string.cal_link_choice), choice == AddChoice.OTHER, Modifier.weight(1f)) { choice = AddChoice.OTHER }
        }
        androidx.compose.runtime.key(choice) {
            if (manual) ManualEntry(service, choice, onDone) else PhoneConnect(service, choice, onDone, onManual = { manual = true })
        }
        ActionPill(stringResource(if (manual) R.string.cal_use_phone else R.string.cal_type_here), if (manual) Icons.Outlined.QrCode2 else Icons.Outlined.Keyboard) { manual = !manual }
    }
}

@Composable
private fun ChoiceCard(icon: ImageVector, accent: Color, title: String, sub: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val g = LocalGlass.current
    Row(
        modifier.height(84.dp).clip(RoundedCornerShape(24.dp)).background(if (selected) g.ink else g.ink.copy(alpha = 0.06f)).clickable(onClick = onClick).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(44.dp).clip(CircleShape).background(if (selected) accent else Color.White), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(22.dp), tint = if (selected) Color.White else Ink)
        }
        Column {
            Text(title, color = if (selected) onInk() else g.ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(sub, color = if (selected) onInk().copy(alpha = 0.72f) else g.soft, fontSize = 13.sp, lineHeight = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

private data class Steps(val t1: Int, val s1: Int, val t2: Int, val s2: Int, val t3: Int, val s3: Int, val lock: Int)

private fun steps(c: AddChoice) = when (c) {
    AddChoice.ICLOUD -> Steps(R.string.cal_icloud_step1_t, R.string.cal_icloud_step1_s, R.string.cal_icloud_step2_t, R.string.cal_icloud_step2_s, R.string.cal_icloud_step3_t, R.string.cal_icloud_step3_s, R.string.cal_icloud_lock)
    AddChoice.GOOGLE -> Steps(R.string.cal_google_step1_t, R.string.cal_google_step1_s, R.string.cal_google_step2_t, R.string.cal_google_step2_s, R.string.cal_link_step3_t, R.string.cal_link_step3_s, R.string.cal_google_lock)
    AddChoice.OTHER -> Steps(R.string.cal_link_step1_t, R.string.cal_link_step1_s, R.string.cal_link_step2_t, R.string.cal_link_step2_s, R.string.cal_link_step3_t, R.string.cal_link_step3_s, R.string.cal_link_lock)
}

/** Fehlertext für Handy und Panel. */
@Composable
private fun errorTexts(): (Throwable) -> String {
    val auth = stringResource(R.string.cal_err_auth_msg)
    val link = stringResource(R.string.cal_err_link_msg)
    val invalid = stringResource(R.string.cal_err_invalid_msg)
    val net = stringResource(R.string.cal_err_network_msg)
    return { e ->
        when ((e as? CalHttpException)?.kind) {
            CalHttpException.Kind.AUTH -> auth
            CalHttpException.Kind.NOT_FOUND -> link
            CalHttpException.Kind.INVALID, CalHttpException.Kind.TOO_LARGE -> invalid
            else -> net
        }
    }
}

private suspend fun submit(service: CalendarService, p: CalendarPayload): Result<Unit> = when (p) {
    is CalendarPayload.ICloud -> service.connectICloud(p.appleId, p.password).map { }
    is CalendarPayload.Link -> service.addLink(p.url).map { }
}

@Composable
private fun PhoneConnect(service: CalendarService, choice: AddChoice, onDone: () -> Unit, onManual: () -> Unit) {
    val g = LocalGlass.current
    val context = LocalContext.current
    val template = remember { context.assets.open(CalendarHandoffPage.ASSET).bufferedReader().use { it.readText() } }
    val mode = if (choice == AddChoice.ICLOUD) HandoffMode.ICLOUD else HandoffMode.LINK
    val s = steps(choice)
    val texts = CalendarPageTexts(
        lang = context.resources.configuration.locales[0].language,
        title = stringResource(if (choice == AddChoice.ICLOUD) R.string.cal_icloud else if (choice == AddChoice.GOOGLE) R.string.cal_google else R.string.cal_other_link),
        intro = stringResource(if (mode == HandoffMode.ICLOUD) R.string.cal_page_intro_icloud else R.string.cal_page_intro_link),
        step1 = stringResource(s.t1) + " – " + stringResource(s.s1), step2 = stringResource(s.t2) + " – " + stringResource(s.s2), step3 = stringResource(s.t3),
        user = stringResource(R.string.cal_apple_id), password = stringResource(R.string.cal_app_password_field), link = stringResource(R.string.cal_link_field),
        submit = stringResource(if (mode == HandoffMode.ICLOUD) R.string.cal_connect else R.string.cal_add), lock = stringResource(s.lock),
        busy = stringResource(R.string.cal_page_busy), ok = stringResource(if (mode == HandoffMode.ICLOUD) R.string.cal_page_ok_icloud else R.string.cal_page_ok_link),
        fail = stringResource(R.string.cal_page_fail), expired = stringResource(R.string.cal_page_expired), noKey = stringResource(R.string.cal_page_nokey), net = stringResource(R.string.cal_page_net),
    )
    val errors = errorTexts()
    var round by remember { mutableIntStateOf(0) }
    val handoff = remember(round, choice) {
        CalendarHandoff(mode, page = { CalendarHandoffPage.render(template, texts, mode) }, onPayload = { submit(service, it) }, errorText = errors)
    }
    DisposableEffect(handoff) {
        val job = service.launch { handoff.run(CalendarHandoff.LIFETIME_MS) }
        onDispose { if (handoff.state.value.phase != HandoffPhase.DONE && handoff.state.value.phase != HandoffPhase.SIGNING_IN) job?.cancel() }
    }
    val st by handoff.state.collectAsStateWithLifecycle()
    LaunchedEffect(st.phase) { if (st.phase == HandoffPhase.DONE) { delay(1_500); onDone() } }
    if (st.phase == HandoffPhase.NO_NETWORK) {
        Text(stringResource(R.string.cal_no_network), color = g.soft)
        LaunchedEffect(Unit) { onManual() }
        return
    }
    Row(horizontalArrangement = Arrangement.spacedBy(32.dp), verticalAlignment = Alignment.Top) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(240.dp).clip(RoundedCornerShape(24.dp)).background(Color.White).padding(12.dp), contentAlignment = Alignment.Center) {
                val url = st.url
                if (url != null && st.phase != HandoffPhase.EXPIRED) QrCode(url, Modifier.size(216.dp))
                else if (st.phase == HandoffPhase.STARTING) CircularProgressIndicator(Modifier.size(32.dp), color = Ink, strokeWidth = 3.dp)
                else Icon(Icons.Outlined.QrCode2, null, Modifier.size(96.dp).alpha(0.25f), tint = Ink)
            }
            Text(stringResource(R.string.cal_scan), color = g.ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Text(stringResource(R.string.cal_same_wifi), color = g.soft, fontSize = 14.sp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            CardLabel(stringResource(R.string.cal_how))
            Step(1, stringResource(s.t1), stringResource(s.s1))
            Step(2, stringResource(s.t2), stringResource(s.s2))
            Step(3, stringResource(s.t3), stringResource(s.s3))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(g.ink.copy(alpha = 0.05f)).padding(14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (st.phase) {
                    HandoffPhase.WAITING, HandoffPhase.STARTING -> {
                        val now = rememberNow()
                        val left = st.expiresAt?.let { Duration.between(now, it).seconds.coerceAtLeast(0) } ?: 0
                        CircularProgressIndicator(Modifier.size(22.dp), color = Color(0xFF3A78C2), strokeWidth = 3.dp)
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.cal_waiting, left / 60, left % 60), color = g.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            if (st.done > 0) Text(pluralStringResource(R.plurals.cal_links_added, st.done, st.done), color = Color(0xFF2E8B4E), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            else LockLine(stringResource(s.lock))
                        }
                    }
                    HandoffPhase.SIGNING_IN -> {
                        CircularProgressIndicator(Modifier.size(22.dp), color = g.ink, strokeWidth = 3.dp)
                        Text(stringResource(R.string.cal_working), color = g.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    }
                    HandoffPhase.DONE -> Text(stringResource(R.string.cal_connected_ok), color = Color(0xFF2E8B4E), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    HandoffPhase.FAILED -> {
                        Text(stringResource(R.string.cal_failed) + (st.message?.let { " – $it" }.orEmpty()), color = Color(0xFFB3261E), fontSize = 15.sp, modifier = Modifier.weight(1f))
                        ActionPill(stringResource(R.string.cal_new_code), Icons.Outlined.Refresh) { round++ }
                    }
                    HandoffPhase.EXPIRED -> {
                        Text(stringResource(R.string.cal_expired), color = g.soft, fontSize = 15.sp, modifier = Modifier.weight(1f))
                        ActionPill(stringResource(R.string.cal_new_code), Icons.Outlined.Refresh, primary = true) { round++ }
                    }
                    HandoffPhase.NO_NETWORK -> {}
                }
            }
        }
    }
}

@Composable
private fun LockLine(text: String) {
    val g = LocalGlass.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(Icons.Outlined.Lock, null, Modifier.size(14.dp), tint = g.soft)
        Text(text, color = g.soft, fontSize = 13.sp, lineHeight = 17.sp)
    }
}

@Composable
private fun Step(n: Int, title: String, sub: String) {
    val g = LocalGlass.current
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.Top) {
        Box(Modifier.size(34.dp).clip(CircleShape).background(g.ink), contentAlignment = Alignment.Center) {
            Text(n.toString(), color = onInk(), fontSize = 15.sp, fontWeight = FontWeight.Bold)
        }
        Column {
            Text(title, color = g.ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Text(sub, color = g.soft, fontSize = 14.sp, lineHeight = 19.sp)
        }
    }
}

/** Ausweg ohne Handy: am Panel eintippen (App-Passwort) oder einfügen (Link). */
@Composable
private fun ManualEntry(service: CalendarService, choice: AddChoice, onDone: () -> Unit) {
    val g = LocalGlass.current
    val scope = rememberCoroutineScope()
    var user by remember { mutableStateOf("") }
    var pw by remember { mutableStateOf("") }
    var link by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var added by remember { mutableIntStateOf(0) }
    val errors = errorTexts()
    val s = steps(choice)
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Step(1, stringResource(s.t1), stringResource(s.s1))
        if (choice == AddChoice.ICLOUD) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    user, { user = it; error = null }, singleLine = true, enabled = !busy, label = { Text(stringResource(R.string.cal_apple_id)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next), modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    pw, { pw = it; error = null }, singleLine = true, enabled = !busy, label = { Text(stringResource(R.string.cal_app_password_field)) },
                    placeholder = { Text("xxxx-xxxx-xxxx-xxxx") }, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done), modifier = Modifier.weight(1f),
                )
            }
        } else {
            OutlinedTextField(
                link, { link = it; error = null }, enabled = !busy, label = { Text(stringResource(R.string.cal_link_field)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done), modifier = Modifier.fillMaxWidth().widthIn(max = 900.dp),
            )
        }
        error?.let { Text(it, color = Color(0xFFB3261E)) }
        if (added > 0) Text(pluralStringResource(R.plurals.cal_links_added, added, added), color = Color(0xFF2E8B4E), fontWeight = FontWeight.SemiBold)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val ready = if (choice == AddChoice.ICLOUD) user.isNotBlank() && pw.isNotBlank() else link.isNotBlank()
            ActionPill(stringResource(if (choice == AddChoice.ICLOUD) R.string.cal_connect else R.string.cal_add), primary = true, enabled = ready && !busy) {
                busy = true
                scope.launch {
                    val r = if (choice == AddChoice.ICLOUD) service.connectICloud(user, pw).map { } else service.addLink(link).map { }
                    pw = ""
                    r.onSuccess { if (choice == AddChoice.ICLOUD) onDone() else { link = ""; added++ } }.onFailure { error = errors(it) }
                    busy = false
                }
            }
            if (busy) CircularProgressIndicator(Modifier.size(24.dp), color = g.ink, strokeWidth = 2.dp)
        }
        LockLine(stringResource(s.lock))
    }
}
