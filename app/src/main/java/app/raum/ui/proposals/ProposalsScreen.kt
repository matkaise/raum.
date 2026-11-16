package app.raum.ui.proposals

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.raum.R
import app.raum.agent.AgentService
import app.raum.agent.ProposalWarning
import app.raum.ui.components.RaumDialog
import app.raum.ui.components.formatAgo
import app.raum.ui.overview.SkyChip
import app.raum.ui.theme.LocalGlass
import app.raum.ui.theme.SkyText
import app.raum.ui.theme.SkyTextSoft
import app.raum.ui.theme.SkyTextStyle
import app.raum.ui.theme.glass
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel

/** Vorschläge der KI-Assistenten: jeder in Klartext, mit Warnungen; nichts gilt, bevor hier übernommen. */
@Composable
fun ProposalsScreen(onClose: () -> Unit, vm: ProposalsViewModel = koinViewModel()) {
    val items by vm.items.collectAsStateWithLifecycle()
    val stale by vm.stale.collectAsStateWithLifecycle()

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 8.dp, end = 24.dp, top = 30.dp, bottom = 32.dp),
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Box(
                Modifier.size(56.dp).clip(RoundedCornerShape(28.dp)).background(Color.White.copy(alpha = 0.16f)).clickable(onClick = onClose),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.action_back), tint = SkyText) }
            Text(stringResource(R.string.proposals_title), style = SkyTextStyle, color = SkyText, fontSize = 56.sp, fontWeight = FontWeight.Light, letterSpacing = (-1.5).sp, lineHeight = 58.sp)
        }
        Spacer(Modifier.height(28.dp))
        if (items.isEmpty()) {
            Text(
                stringResource(R.string.proposals_empty), style = SkyTextStyle, color = SkyTextSoft, fontSize = 20.sp,
                modifier = Modifier.padding(start = 12.dp, top = 40.dp).widthIn(max = 720.dp),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            items.forEach { item -> ProposalCard(item, onApply = { vm.apply(item) }, onTry = { vm.tryOut(item) }, onReject = { vm.reject(item) }) }
        }
    }

    stale?.let { item ->
        RaumDialog(
            title = stringResource(R.string.proposal_stale_title),
            onDismiss = vm::dismissStale,
            width = 560.dp,
            confirmButton = { Button(onClick = { vm.apply(item, force = true) }) { Text(stringResource(R.string.proposal_apply_anyway)) } },
            dismissButton = { TextButton(onClick = vm::dismissStale) { Text(stringResource(R.string.action_cancel)) } },
        ) { Text(stringResource(R.string.proposal_stale_text, item.name)) }
    }
}

@Composable
private fun ProposalCard(item: ProposalItem, onApply: () -> Unit, onTry: () -> Unit, onReject: () -> Unit) {
    val g = LocalGlass.current
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(28.dp), g.glass, g.edge).padding(horizontal = 22.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(stringResource(item.kindRes).uppercase(), color = g.soft, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp)
        Text(item.name, color = g.ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
        Text(stringResource(R.string.proposals_from, item.clientName, formatAgo(item.createdAt)), color = g.soft, fontSize = 14.sp)

        item.before?.let { lines ->
            Label(stringResource(R.string.proposal_before))
            lines.forEach { Text(it, color = g.soft, fontSize = 16.sp) }
        }
        if (item.after.isNotEmpty()) {
            if (item.before != null) Label(stringResource(R.string.proposal_after))
            item.after.forEach { Text(it, color = g.ink, fontSize = 17.sp) }
        }

        val warnings = item.warnings.map { w ->
            when (w) {
                ProposalWarning.LOOP -> stringResource(R.string.proposal_warn_loop)
                ProposalWarning.CLIMATE -> stringResource(R.string.proposal_warn_climate)
                ProposalWarning.COVERS_AT_NIGHT -> stringResource(R.string.proposal_warn_covers_night)
                ProposalWarning.USED_BY_AUTOMATIONS -> stringResource(R.string.proposal_warn_used_by)
                ProposalWarning.DELETES -> stringResource(R.string.proposal_warn_deletes, item.name)
            }
        } + listOfNotNull(
            if (item.stale) stringResource(R.string.proposal_stale_title) else null,
            if (item.missing) stringResource(R.string.proposal_missing) else null,
        )
        warnings.forEach { w ->
            Row(
                Modifier.clip(RoundedCornerShape(16.dp)).background(Color(0xFFFFBE6E).copy(alpha = 0.22f)).padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(Icons.Outlined.WarningAmber, null, Modifier.size(20.dp), tint = Color(0xFF8A5A12))
                Text(w, color = g.ink, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }
        }

        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            app.raum.ui.settings.ActionPill(stringResource(R.string.proposal_apply), Icons.Outlined.Check, primary = true, enabled = !item.missing, onClick = onApply)
            if (item.canTry) app.raum.ui.settings.ActionPill(stringResource(R.string.proposal_try), Icons.Outlined.PlayArrow, onClick = onTry)
            app.raum.ui.settings.ActionPill(stringResource(R.string.proposal_reject), Icons.Outlined.Close, onClick = onReject)
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(text.uppercase(), color = LocalGlass.current.soft, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp, modifier = Modifier.padding(top = 6.dp))
}

/** Klickbarer Hinweis „2 Vorschläge vom KI-Assistenten“ – in Übersicht, Szenen und Abläufen. */
@Composable
fun ProposalsChip(count: Int, onClick: () -> Unit, short: Boolean = false) {
    if (count <= 0) return
    Box(Modifier.clip(RoundedCornerShape(50)).clickable(onClick = onClick)) {
        SkyChip(
            Icons.Outlined.AutoAwesome, Color(0xFFD9CCFF),
            pluralStringResource(if (short) R.plurals.notice_proposals_short else R.plurals.notice_proposals, count, count), height = 40,
        )
    }
}

/** Kopplungsanfrage am Panel bestätigen – erscheint auf jedem Bildschirm, solange das Fenster offen ist. */
@Composable
fun AgentPairingDialog(agents: AgentService = koinInject()) {
    val request by agents.pairing.request.collectAsStateWithLifecycle()
    val replacing by agents.pairing.replacing.collectAsStateWithLifecycle()
    val clients by agents.clients.clients.collectAsStateWithLifecycle()
    val req = request?.takeIf { it.status == app.raum.agent.PairingStatus.WAITING } ?: return
    RaumDialog(
        title = stringResource(R.string.agent_pair_title),
        onDismiss = { agents.pairing.deny() },
        width = 600.dp,
        confirmButton = { Button(onClick = { agents.pairing.approve() }) { Text(stringResource(R.string.agent_pair_allow)) } },
        dismissButton = { TextButton(onClick = { agents.pairing.deny() }) { Text(stringResource(R.string.agent_pair_deny)) } },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.agent_pair_text))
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
