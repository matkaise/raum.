package app.raum.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import app.raum.mova.HandoffPageTexts
import app.raum.platform.network.HandoffPhase
import app.raum.mova.MovaHandoff
import app.raum.mova.MovaHandoffPage
import app.raum.ui.components.QrCode
import app.raum.ui.household.rememberNow
import java.time.Duration
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Login
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.raum.R
import app.raum.mova.MovaException
import app.raum.mova.MovaMode
import app.raum.mova.MovaRegion
import app.raum.mova.MovaService
import app.raum.ui.household.hm
import app.raum.ui.theme.LocalGlass
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

@Composable
fun movaSummary(service: MovaService = koinInject()): String {
    val st by service.state.collectAsStateWithLifecycle()
    return when {
        st.mode == MovaMode.OFF -> stringResource(R.string.hc_mode_off)
        !st.signedIn -> stringResource(R.string.hc_not_signed_in)
        st.needsReauth -> stringResource(R.string.hc_link_reauth)
        else -> st.devices.joinToString(", ") { it.name }.ifBlank { stringResource(R.string.mova_signed_in) }
    }
}

@Composable
fun MovaSection(service: MovaService = koinInject()) {
    val st by service.state.collectAsStateWithLifecycle()
    val g = LocalGlass.current
    ServiceHero(
        Icons.Outlined.SmartToy, Color(0xFFEDE8FD), Color(0xFF5B47B0),
        stringResource(R.string.settings_mova), stringResource(R.string.mova_hero_sub),
        info = stringResource(R.string.mova_settings_explain),
    ) {
        Seg(listOf(MovaMode.OFF to stringResource(R.string.state_off), MovaMode.CLOUD to stringResource(R.string.state_on)), st.mode, Modifier.width(240.dp)) { service.setMode(it) }
    }
    if (st.mode != MovaMode.CLOUD) return

    if (st.signedIn && !st.needsReauth) {
        Group(stringResource(R.string.hc_account)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                IconDisk(Icons.Outlined.AccountCircle, g.ink.copy(alpha = 0.07f), g.ink, 48)
                Column(Modifier.weight(1f)) {
                    Text(st.account ?: stringResource(R.string.mova_signed_in), color = g.ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        listOfNotNull(
                            st.devices.joinToString(", ") { it.name }.ifBlank { null },
                            st.updatedAt?.let { stringResource(R.string.mova_updated) + " " + hm(it) },
                        ).joinToString(" · ").ifBlank { stringResource(R.string.mova_signed_in) },
                        color = g.soft, fontSize = 13.sp,
                    )
                }
                if (st.loading) CircularProgressIndicator(Modifier.size(22.dp), color = g.ink, strokeWidth = 2.dp)
                ActionPill(stringResource(R.string.hc_sign_out), onClick = service::signOut)
            }
            if (st.updatedAt != null && st.devices.isEmpty()) Text(stringResource(R.string.mova_no_devices), color = g.soft)
            st.error?.let { Text(stringResource(R.string.mova_error, it.detail ?: it.kind.name), color = Color(0xFFB3261E)) }
        }
    } else {
        // Standard: QR-Code fürs Handy; Eintippen am Panel als Ausweg (oder wenn kein Heimnetz da ist)
        var manual by remember { mutableStateOf(false) }
        Group(stringResource(R.string.hc_account), info = stringResource(R.string.mova_signin_explain)) {
            if (st.needsReauth) Text(stringResource(R.string.mova_reauth_explain), color = Color(0xFFB3261E))
            if (manual) MovaSignInForm(service) else PhoneSignIn(service) { manual = true }
            ActionPill(stringResource(if (manual) R.string.mova_phone_sign_in else R.string.mova_phone_manual), if (manual) Icons.Outlined.QrCode2 else Icons.Outlined.Keyboard) {
                manual = !manual
            }
        }
    }
}

/**
 * QR-Code: das Panel bietet 5 Minuten lang eine verschlüsselnde Anmeldeseite im Heimnetz an ([MovaHandoff]). Der Server
 * läuft im Dienst, damit das Handy nach Erfolg noch „Angemeldet“ sieht, auch wenn diese Ansicht schon gewechselt hat.
 */
@Composable
private fun PhoneSignIn(service: MovaService, onManual: () -> Unit) {
    val g = LocalGlass.current
    val context = LocalContext.current
    val template = remember { context.assets.open("mova_signin.html").bufferedReader().use { it.readText() } }
    val texts = HandoffPageTexts(
        lang = context.resources.configuration.locales[0].language,
        title = stringResource(R.string.mova_sign_in), intro = stringResource(R.string.mova_page_intro), region = stringResource(R.string.mova_region),
        regions = mapOf(
            MovaRegion.EU to stringResource(R.string.mova_region_eu), MovaRegion.US to stringResource(R.string.mova_region_us),
            MovaRegion.SG to stringResource(R.string.mova_region_sg), MovaRegion.CN to stringResource(R.string.mova_region_cn),
        ),
        email = stringResource(R.string.mova_email), password = stringResource(R.string.mova_password),
        lock = stringResource(R.string.mova_page_lock), google = stringResource(R.string.mova_page_google),
        busy = stringResource(R.string.mova_page_busy), ok = stringResource(R.string.mova_page_ok), fail = stringResource(R.string.mova_page_fail),
        expired = stringResource(R.string.mova_page_expired), noKey = stringResource(R.string.mova_page_nokey), net = stringResource(R.string.mova_page_net),
    )
    var round by remember { mutableIntStateOf(0) }
    val handoff = remember(round) {
        MovaHandoff(page = { MovaHandoffPage.render(template, texts) }, onCredentials = { c -> service.signIn(c.email, c.password, c.region) })
    }
    DisposableEffect(handoff) {
        val job = service.launch { handoff.run() }
        // Beim Verlassen schließen – außer während/direkt nach der Anmeldung (die Ansicht wechselt ja gerade deshalb);
        // dann schließt der Server nach ein paar Sekunden bzw. spätestens nach Ablauf selbst
        onDispose { if (handoff.state.value.phase != HandoffPhase.DONE && handoff.state.value.phase != HandoffPhase.SIGNING_IN) job?.cancel() }
    }
    val st by handoff.state.collectAsStateWithLifecycle()
    if (st.phase == HandoffPhase.NO_NETWORK) {
        Text(stringResource(R.string.mova_phone_no_network), color = g.soft)
        LaunchedEffect(Unit) { onManual() }
        return
    }
    Row(horizontalArrangement = Arrangement.spacedBy(28.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(240.dp).clip(RoundedCornerShape(20.dp)).background(Color.White).padding(12.dp), contentAlignment = Alignment.Center) {
            val url = st.url
            if (url != null && st.phase != HandoffPhase.EXPIRED) QrCode(url, Modifier.size(216.dp))
            else if (st.phase == HandoffPhase.STARTING) CircularProgressIndicator(Modifier.size(32.dp), color = Color(0xFF10131F), strokeWidth = 3.dp)
            else Icon(Icons.Outlined.QrCode2, null, Modifier.size(96.dp).alpha(0.25f), tint = Color(0xFF10131F))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.mova_phone_sign_in), color = g.ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            Text(stringResource(R.string.mova_phone_step1), color = g.ink, fontSize = 15.sp)
            Text(stringResource(R.string.mova_phone_step2), color = g.soft, fontSize = 15.sp)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                when (st.phase) {
                    HandoffPhase.WAITING, HandoffPhase.STARTING -> {
                        val now = rememberNow()
                        val left = st.expiresAt?.let { Duration.between(now, it).seconds.coerceAtLeast(0) } ?: 0
                        CircularProgressIndicator(Modifier.size(18.dp), color = g.ink, strokeWidth = 2.dp)
                        Text(stringResource(R.string.mova_phone_waiting, left / 60, left % 60), color = g.soft, fontSize = 14.sp)
                    }
                    HandoffPhase.SIGNING_IN -> {
                        CircularProgressIndicator(Modifier.size(18.dp), color = g.ink, strokeWidth = 2.dp)
                        Text(stringResource(R.string.mova_phone_signing), color = g.ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                    HandoffPhase.FAILED -> Text(
                        stringResource(R.string.mova_phone_failed) + (st.message?.let { " – $it" }.orEmpty()),
                        color = Color(0xFFB3261E), fontSize = 14.sp,
                    )
                    HandoffPhase.EXPIRED -> {
                        Text(stringResource(R.string.mova_phone_expired), color = g.soft, fontSize = 14.sp)
                        ActionPill(stringResource(R.string.mova_phone_new_code), Icons.Outlined.Refresh, primary = true) { round++ }
                    }
                    else -> {}
                }
            }
        }
    }
}

/**
 * Anmeldung mit E-Mail und Passwort des MOVAhome-Kontos. Eine eigene Login-Seite wie bei Grohe hat MOVA nicht; das
 * Passwort geht nur einmal an MOVA und bleibt nicht im Speicher (Feld wird nach dem Versuch geleert).
 */
@Composable
private fun MovaSignInForm(service: MovaService) {
    val g = LocalGlass.current
    val scope = rememberCoroutineScope()
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var region by remember { mutableStateOf(MovaRegion.EU) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val failed = stringResource(R.string.mova_signin_failed)

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        CardLabel(stringResource(R.string.mova_region))
        Seg(
            MovaRegion.entries.map {
                it to stringResource(
                    when (it) {
                        MovaRegion.EU -> R.string.mova_region_eu
                        MovaRegion.US -> R.string.mova_region_us
                        MovaRegion.SG -> R.string.mova_region_sg
                        MovaRegion.CN -> R.string.mova_region_cn
                    },
                )
            },
            region, Modifier.widthIn(max = 560.dp),
        ) { region = it }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                email, { email = it; error = null }, singleLine = true, enabled = !busy,
                label = { Text(stringResource(R.string.mova_email)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
                modifier = Modifier.widthIn(max = 320.dp).weight(1f).semantics { contentType = ContentType.EmailAddress },
            )
            OutlinedTextField(
                password, { password = it; error = null }, singleLine = true, enabled = !busy,
                label = { Text(stringResource(R.string.mova_password)) },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                modifier = Modifier.widthIn(max = 260.dp).weight(1f).semantics { contentType = ContentType.Password },
            )
        }
        error?.let { Text(it, color = Color(0xFFB3261E)) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ActionPill(stringResource(R.string.mova_sign_in), Icons.Outlined.Login, primary = true, enabled = !busy && email.isNotBlank() && password.isNotEmpty()) {
                busy = true
                scope.launch {
                    service.signIn(email, password, region)
                        .onSuccess { password = "" }
                        .onFailure { e ->
                            password = ""
                            error = failed + ((e as? MovaException)?.detail ?: e.message)?.let { " – $it" }.orEmpty()
                        }
                    busy = false
                }
            }
            if (busy) CircularProgressIndicator(Modifier.size(24.dp), color = g.ink, strokeWidth = 2.dp)
        }
    }
}
