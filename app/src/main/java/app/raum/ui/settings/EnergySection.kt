package app.raum.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.raum.R
import app.raum.energy.EnergyService
import app.raum.energy.LocalEndpoint
import app.raum.thread.LocalHttp
import org.koin.compose.koinInject

@Composable
fun energySummary(service: EnergyService = koinInject()): String {
    val st by service.state.collectAsStateWithLifecycle()
    return when {
        !st.active -> stringResource(R.string.hc_mode_off)
        else -> listOfNotNull(
            if (st.wallboxConfigured) stringResource(R.string.energy_settings_wallbox_short) else null,
            if (st.meterConfigured) stringResource(R.string.energy_settings_meter_short) else null,
        ).joinToString(" · ")
    }
}

/** Nur http:// zu einer Adresse im Heimnetz (IP-Literal oder Name, der lokal auflöst – geprüft beim Abruf). */
private fun valid(url: String): Boolean {
    if (url.isBlank()) return true
    val ep = LocalEndpoint.parse(url) ?: return false
    val literal = Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(ep.host)
    return !literal || runCatching { LocalHttp.isLocal(java.net.InetAddress.getByName(ep.host)) }.getOrDefault(false)
}

@Composable
fun EnergySection(service: EnergyService = koinInject()) {
    val st by service.state.collectAsStateWithLifecycle()
    val settings = service.settings

    ServiceHero(
        Icons.Outlined.Bolt, Color(0xFFE3F5EA), Color(0xFF1F6B42),
        stringResource(R.string.settings_energy), stringResource(R.string.energy_hero_sub),
        info = stringResource(R.string.energy_settings_explain),
    ) {}

    UrlGroup(
        stringResource(R.string.energy_wallbox_url), stringResource(R.string.energy_wallbox_url_explain), settings.wallboxUrl.collectAsStateWithLifecycle().value,
        status = when {
            !st.wallboxConfigured -> null
            st.wallbox != null && !st.wallboxError -> stringResource(R.string.energy_conn_ok)
            st.wallboxError -> stringResource(R.string.energy_conn_error)
            else -> null
        },
        problem = st.wallboxError,
        placeholder = "http://192.168.1.10:5678/webhook/wallbox",
    ) { settings.setWallboxUrl(it); service.refresh() }

    UrlGroup(
        stringResource(R.string.energy_meter_url), stringResource(R.string.energy_meter_url_explain), settings.meterUrl.collectAsStateWithLifecycle().value,
        status = when {
            !st.meterConfigured -> null
            st.meterError -> stringResource(R.string.energy_conn_error)
            st.meter.isNotEmpty() -> stringResource(R.string.energy_conn_ok)
            else -> null
        },
        problem = st.meterError,
        placeholder = "http://192.168.1.10:8787/api/dashboard",
    ) { settings.setMeterUrl(it) }

    Group(stringResource(R.string.energy_car_name)) {
        var name by remember { mutableStateOf(settings.carName.value) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(name, { name = it }, singleLine = true, placeholder = { Text(stringResource(R.string.energy_car_default)) }, modifier = Modifier.widthIn(max = 360.dp).weight(1f, fill = false))
            ActionPill(stringResource(R.string.action_save), enabled = name.trim() != settings.carName.value) { settings.setCarName(name) }
        }
    }
}

@Composable
private fun UrlGroup(title: String, info: String, current: String, status: String?, problem: Boolean, placeholder: String, onSave: (String) -> Unit) {
    Group(title, info = info) {
        var input by remember(current) { mutableStateOf(current) }
        var invalid by remember { mutableStateOf(false) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(
                input, { input = it; invalid = false }, singleLine = true, isError = invalid,
                placeholder = { Text(placeholder) },
                supportingText = if (invalid) { { Text(stringResource(R.string.energy_url_invalid)) } } else null,
                modifier = Modifier.widthIn(max = 520.dp).weight(1f, fill = false),
            )
            ActionPill(stringResource(R.string.action_save), enabled = input.trim() != current) {
                if (valid(input)) onSave(input.trim()) else invalid = true
            }
        }
        status?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = if (problem) Color(0xFFB3261E) else MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth()) }
    }
}
