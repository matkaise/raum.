package app.raum.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddLink
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Lan
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.raum.R
import app.raum.agent.AgentClient
import app.raum.agent.AgentServerPhase
import app.raum.agent.AgentServerState
import app.raum.agent.PairingStatus
import app.raum.i18n.Strings
import app.raum.panelapi.PanelApiService
import app.raum.security.AdminPinStore
import app.raum.security.AdminPinStore.VerifyResult
import app.raum.ui.appliance.PinEntryDialog
import app.raum.ui.components.RaumDialog
import app.raum.ui.components.formatAgo
import app.raum.ui.theme.LocalGlass
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import java.time.Duration
import java.time.Instant

/** Einstellungen → Home Assistant & Co. (lokale Schnittstelle). */
class PanelApiViewModel(
    private val api: PanelApiService,
    private val pins: AdminPinStore,
    private val strings: Strings,
) : ViewModel() {
    val enabled: StateFlow<Boolean> = api.isEnabled
    val server: StateFlow<AgentServerState> = api.state
    val clients: StateFlow<List<AgentClient>> = api.clients.clients
    val windowOpenUntil: StateFlow<Instant?> = api.pairing.openUntil
    val port: Int get() = PanelApiService.PORT

    val pinRequired: Boolean get() = pins.isSet
    fun verifyPin(pin: String): VerifyResult = pins.verify(pin)

    fun setEnabled(on: Boolean) = api.setEnabled(on)
    fun openPairing(replaceClientId: String? = null) = api.openPairing(strings.get(R.string.panel_api_default_name), replaceClientId)
    fun closePairing() = api.closePairing()
    fun disconnect(client: AgentClient) = api.disconnect(client.id)
}

/** Kurzstatus für die Kategorienliste. */
@Composable
fun panelApiSummary(vm: PanelApiViewModel = koinViewModel()): String {
    val on by vm.enabled.collectAsStateWithLifecycle()
    val clients by vm.clients.collectAsStateWithLifecycle()
    return when {
        !on -> stringResource(R.string.agents_summary_off)
        clients.isEmpty() -> stringResource(R.string.agents_summary_none)
        else -> stringResource(R.string.agents_summary_count, clients.size)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PanelApiSection(vm: PanelApiViewModel = koinViewModel()) {
    val g = LocalGlass.current
    val on by vm.enabled.collectAsStateWithLifecycle()
    val server by vm.server.collectAsStateWithLifecycle()
    val clients by vm.clients.collectAsStateWithLifecycle()
    val openUntil by vm.windowOpenUntil.collectAsStateWithLifecycle()

    var unlocked by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    var disconnecting by remember { mutableStateOf<AgentClient?>(null) }

    // Zugriff zu erlauben ist eine Freigabe nach außen – mit PIN, wenn eine festgelegt ist. Wegnehmen geht immer.
    fun guarded(action: () -> Unit) {
        if (vm.pinRequired && !unlocked) pending = action else action()
    }

    ServiceHero(
        Icons.Outlined.Lan, Color(0xFFD7ECFF), Color(0xFF1F6FB2),
        title = stringResource(R.string.panel_api_title),
        subtitle = stringResource(if (on) R.string.panel_api_subtitle_on else R.string.panel_api_subtitle_off),
        info = stringResource(R.string.panel_api_explain),
    ) {
        GlassSwitch(on) { v -> if (v) guarded { vm.setEnabled(true) } else vm.setEnabled(false) }
    }

    pending?.let { action ->
        PinEntryDialog(
            title = stringResource(R.string.panel_api_pin_title),
            onDismiss = { pending = null },
            onSubmit = vm::verifyPin,
            onSuccess = { unlocked = true; pending = null; action() },
        )
    }
    disconnecting?.let { c ->
        RaumDialog(
            title = stringResource(R.string.agents_disconnect_title, c.name),
            onDismiss = { disconnecting = null },
            width = 560.dp,
            confirmButton = { Button(onClick = { vm.disconnect(c); disconnecting = null }) { Text(stringResource(R.string.agents_disconnect)) } },
            dismissButton = { TextButton(onClick = { disconnecting = null }) { Text(stringResource(R.string.action_cancel)) } },
        ) { Text(stringResource(R.string.panel_api_disconnect_text)) }
    }

    if (!on) return

    Group(stringResource(R.string.agents_connect_title)) {
        val now by produceState(Instant.now(), openUntil) { while (true) { value = Instant.now(); delay(5_000) } }
        val windowOpen = openUntil?.isAfter(now) == true
        if (windowOpen) {
            Text(stringResource(R.string.panel_api_connect_steps), fontSize = 15.sp, color = g.soft)
            when (server.phase) {
                AgentServerPhase.RUNNING -> Text(
                    server.address.orEmpty(), fontSize = 34.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
                AgentServerPhase.PORT_BUSY -> Text(stringResource(R.string.agents_port_busy, vm.port), color = Color(0xFFB3261E), fontWeight = FontWeight.SemiBold)
                AgentServerPhase.NO_NETWORK -> Text(stringResource(R.string.agents_no_network), color = Color(0xFFB3261E), fontWeight = FontWeight.SemiBold)
                AgentServerPhase.OFF -> Unit
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                val minutes = Duration.between(now, openUntil).toMinutes().coerceAtLeast(0) + 1
                Text(stringResource(R.string.agents_window_open, minutes.toInt()), color = g.soft, modifier = Modifier.weight(1f))
                ActionPill(stringResource(R.string.agents_window_close), Icons.Outlined.Close) { vm.closePairing() }
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(stringResource(R.string.panel_api_connect_hint), fontSize = 15.sp, color = g.soft, modifier = Modifier.weight(1f))
                ActionPill(stringResource(R.string.panel_api_connect_button), Icons.Outlined.AddLink, primary = true) { guarded { vm.openPairing() } }
            }
        }
    }

    Group(stringResource(R.string.panel_api_connected_title)) {
        val now by produceState(Instant.now()) { while (true) { value = Instant.now(); delay(30_000) } }
        if (clients.isEmpty()) Text(stringResource(R.string.panel_api_none), color = g.soft)
        clients.forEachIndexed { i, c ->
            if (i > 0) HorizontalDivider(color = g.ink.copy(alpha = 0.08f))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(c.name, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                // „zuletzt gesehen“ wird höchstens einmal pro Minute gespeichert – Home Assistant fragt alle 15 s
                val active = c.lastSeenAtMs != null && Duration.between(Instant.ofEpochMilli(c.lastSeenAtMs), now) < ACTIVE_FOR
                Text(
                    when {
                        active -> stringResource(R.string.agents_active_now)
                        c.lastSeenAtMs != null -> stringResource(R.string.agents_last_active, formatAgo(Instant.ofEpochMilli(c.lastSeenAtMs)))
                        else -> stringResource(R.string.agents_never_active)
                    },
                    color = if (active) Color(0xFF2E8B4E) else g.soft, fontSize = 14.sp,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    ActionPill(stringResource(R.string.agents_reconnect), Icons.Outlined.Refresh) { guarded { vm.openPairing(replaceClientId = c.id) } }
                    ActionPill(stringResource(R.string.agents_disconnect), Icons.Outlined.LinkOff) { disconnecting = c }
                }
            }
        }
    }
}

private val ACTIVE_FOR: Duration = Duration.ofMinutes(3)

/** Kopplungsanfrage der lokalen Schnittstelle am Panel bestätigen – erscheint auf jedem Bildschirm. */
@Composable
fun PanelApiPairingDialog(api: PanelApiService = koinInject()) {
    val request by api.pairing.request.collectAsStateWithLifecycle()
    val replacing by api.pairing.replacing.collectAsStateWithLifecycle()
    val clients by api.clients.clients.collectAsStateWithLifecycle()
    val req = request?.takeIf { it.status == PairingStatus.WAITING } ?: return
    RaumDialog(
        title = stringResource(R.string.panel_api_pair_title),
        onDismiss = { api.pairing.deny() },
        width = 600.dp,
        confirmButton = { Button(onClick = { api.pairing.approve() }) { Text(stringResource(R.string.agent_pair_allow)) } },
        dismissButton = { TextButton(onClick = { api.pairing.deny() }) { Text(stringResource(R.string.agent_pair_deny)) } },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.panel_api_pair_text))
            Text(
                req.code.chunked(3).joinToString(" "), fontSize = 52.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 6.sp,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            replacing?.let { id -> clients.firstOrNull { it.id == id } }?.let { c ->
                Text(stringResource(R.string.agent_pair_reconnect_text, c.name))
            }
        }
    }
}
