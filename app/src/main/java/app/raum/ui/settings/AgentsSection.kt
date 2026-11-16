package app.raum.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddLink
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RateReview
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.raum.R
import app.raum.agent.AgentClient
import app.raum.agent.AgentServerPhase
import app.raum.ui.appliance.PinEntryDialog
import app.raum.ui.components.RaumDialog
import app.raum.ui.components.formatAgo
import app.raum.ui.theme.LocalGlass
import kotlinx.coroutines.delay
import org.koin.compose.viewmodel.koinViewModel
import java.time.Duration
import java.time.Instant

/** Kurzstatus für die Kategorienliste. */
@Composable
fun agentsSummary(vm: AgentsViewModel = koinViewModel()): String {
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
fun AgentsSection(onOpenProposals: () -> Unit, vm: AgentsViewModel = koinViewModel()) {
    val g = LocalGlass.current
    val on by vm.enabled.collectAsStateWithLifecycle()
    val server by vm.server.collectAsStateWithLifecycle()
    val clients by vm.clients.collectAsStateWithLifecycle()
    val active by vm.active.collectAsStateWithLifecycle()
    val openUntil by vm.windowOpenUntil.collectAsStateWithLifecycle()
    val proposals by vm.proposals.collectAsStateWithLifecycle()

    var unlocked by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    var disconnecting by remember { mutableStateOf<AgentClient?>(null) }

    // Zugriff zu erlauben ist eine Freigabe nach außen – mit PIN, wenn eine festgelegt ist. Wegnehmen geht immer.
    fun guarded(action: () -> Unit) {
        if (vm.pinRequired && !unlocked) pending = action else action()
    }

    ServiceHero(
        Icons.Outlined.AutoAwesome, Color(0xFFE6DEFF), Color(0xFF5B47B0),
        title = stringResource(R.string.agents_title),
        subtitle = stringResource(if (on) R.string.agents_subtitle_on else R.string.agents_subtitle_off),
        info = stringResource(R.string.agents_explain),
    ) {
        GlassSwitch(on) { v -> if (v) guarded { vm.setEnabled(true) } else vm.setEnabled(false) }
    }

    // --- Dialoge --------------------------------------------------------------------------
    pending?.let { action ->
        PinEntryDialog(
            title = stringResource(R.string.agents_pin_title),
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
        ) { Text(stringResource(R.string.agents_disconnect_text)) }
    }

    // Ausgeschaltet: nur der Schalter (die Dialoge oben braucht es auch dann – PIN zum Einschalten)
    if (!on) return

    // --- Verbinden ------------------------------------------------------------------------
    Group(stringResource(R.string.agents_connect_title)) {
        val now by produceState(Instant.now(), openUntil) { while (true) { value = Instant.now(); delay(5_000) } }
        val windowOpen = openUntil?.isAfter(now) == true
        if (windowOpen) {
            Text(stringResource(R.string.agents_connect_steps), fontSize = 15.sp, color = g.soft)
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
                Text(stringResource(R.string.agents_connect_hint), fontSize = 15.sp, color = g.soft, modifier = Modifier.weight(1f))
                ActionPill(stringResource(R.string.agents_connect_button), Icons.Outlined.AddLink, primary = true) { guarded { vm.openPairing() } }
            }
        }
    }

    // --- Verbundene Assistenten -----------------------------------------------------------
    Group(stringResource(R.string.agents_connected_title)) {
        if (clients.isEmpty()) Text(stringResource(R.string.agents_none), color = g.soft)
        clients.forEachIndexed { i, c ->
            if (i > 0) HorizontalDivider(color = g.ink.copy(alpha = 0.08f))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(c.name, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    when {
                        c.id in active -> stringResource(R.string.agents_active_now)
                        c.lastSeenAtMs != null -> stringResource(R.string.agents_last_active, formatAgo(Instant.ofEpochMilli(c.lastSeenAtMs)))
                        else -> stringResource(R.string.agents_never_active)
                    },
                    color = if (c.id in active) Color(0xFF2E8B4E) else g.soft, fontSize = 14.sp,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(stringResource(R.string.agents_may_run_scenes), fontSize = 15.sp)
                        GlassSwitch(c.mayRunScenes) { v -> if (v) guarded { vm.setMayRunScenes(c, true) } else vm.setMayRunScenes(c, false) }
                        InfoButton(stringResource(R.string.agents_may_run_scenes_info))
                    }
                    ActionPill(stringResource(R.string.agents_reconnect), Icons.Outlined.Refresh) { guarded { vm.openPairing(replaceClientId = c.id) } }
                    ActionPill(stringResource(R.string.agents_disconnect), Icons.Outlined.LinkOff) { disconnecting = c }
                }
            }
        }
    }

    // --- Vorschläge -----------------------------------------------------------------------
    Group(stringResource(R.string.agents_proposals_title)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(
                if (proposals.isEmpty()) stringResource(R.string.agents_proposals_none)
                else pluralStringResource(R.plurals.notice_proposals, proposals.size, proposals.size),
                modifier = Modifier.weight(1f), fontSize = 15.sp,
            )
            if (proposals.isNotEmpty()) ActionPill(stringResource(R.string.agents_proposals_review), Icons.Outlined.RateReview, primary = true, onClick = onOpenProposals)
        }
    }

}
