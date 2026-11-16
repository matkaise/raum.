package app.raum.platform.network

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap

/**
 * Netz- und Uhrstatus für alles, was nach einem Neustart erst sinnvoll loslegen kann, wenn WLAN steht.
 *
 * Das Panel hat keine Uhrenbatterie: Es startet mit einer Uhrzeit Tage bis Wochen in der Vergangenheit und stellt
 * sie erst nach dem WLAN per NTP. Bis dahin scheitern oder verfälschen sich Anfragen (Ablaufzeiten von Tokens,
 * Gültigkeit von Matter-Zertifikaten), und das WLAN ist in den ersten Sekunden noch gar nicht verbunden.
 */
interface NetworkSignals {
    /** WLAN oder Ethernet verbunden – reicht für lokale Geräte (Matter, Sonos). */
    val lan: StateFlow<Boolean>
    /** Internet von Android geprüft erreichbar. */
    val internet: StateFlow<Boolean>
    /** Systemuhr plausibel: per NTP gestellt oder nicht vor der zuletzt gesehenen richtigen Zeit. */
    val clockTrusted: StateFlow<Boolean>
    /** Zählt hoch, sobald das Netz wiederkommt oder die Uhr gestellt wird – Wartende dürfen sofort neu versuchen. */
    val wake: StateFlow<Int>

    /** Für Tests und die Simulation: immer verbunden, nie ein Weckruf. */
    object AlwaysUp : NetworkSignals {
        private val up = MutableStateFlow(true)
        override val lan: StateFlow<Boolean> = up
        override val internet: StateFlow<Boolean> = up
        override val clockTrusted: StateFlow<Boolean> = up
        override val wake: StateFlow<Int> = MutableStateFlow(0)
    }
}

/**
 * Warten, bis Internet und eine plausible Uhr da sind – höchstens [timeoutMs]. Danach geht es trotzdem weiter:
 * raum. darf nie hängen bleiben, nur weil z. B. der Router kein Internet hat.
 */
suspend fun NetworkSignals.awaitInternet(timeoutMs: Long = 90_000): Boolean =
    withTimeoutOrNull(timeoutMs) { combine(internet, clockTrusted) { i, c -> i && c }.first { it } } ?: false

/**
 * Wie [awaitInternet], aber nur lokales Netz. Die Uhr spielt hier keine Rolle: Das Matter-SDK auf Android prüft
 * Zertifikate ohne Systemuhr (gegen die zuletzt bekannte gültige Zeit).
 */
suspend fun NetworkSignals.awaitLan(timeoutMs: Long = 45_000): Boolean =
    withTimeoutOrNull(timeoutMs) { lan.first { it } } ?: false

/** Wie `delay`, endet aber früher, sobald das Netz wiederkommt oder die Uhr gestellt wird. true = früh geweckt. */
suspend fun NetworkSignals.pause(ms: Long): Boolean {
    if (ms <= 0) return false
    val seen = wake.value
    return withTimeoutOrNull(ms) { wake.first { it != seen } } != null
}

/** Uhr-Plausibilität ohne Android, damit sie testbar ist. */
internal object ClockCheck {
    /** Toleranz: Die zuletzt gespeicherte Zeit darf etwas voraus sein (Speichern alle paar Minuten). */
    const val SLACK_MS = 10 * 60_000L

    fun trusted(nowMs: Long, lastGoodMs: Long, networkTimeKnown: Boolean): Boolean =
        networkTimeKnown || lastGoodMs <= 0 || nowMs >= lastGoodMs - SLACK_MS
}

class AndroidNetworkSignals(
    context: Context,
    scope: CoroutineScope,
    private val clock: Clock = Clock.systemUTC(),
) : NetworkSignals {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val networks = ConcurrentHashMap<Network, NetworkCapabilities>()

    private val _lan = MutableStateFlow(false)
    override val lan: StateFlow<Boolean> = _lan.asStateFlow()
    private val _internet = MutableStateFlow(false)
    override val internet: StateFlow<Boolean> = _internet.asStateFlow()
    private val _clockTrusted = MutableStateFlow(evaluateClock())
    override val clockTrusted: StateFlow<Boolean> = _clockTrusted.asStateFlow()
    private val _wake = MutableStateFlow(0)
    override val wake: StateFlow<Int> = _wake.asStateFlow()

    init {
        if (!_clockTrusted.value) Log.i(TAG, "Systemuhr liegt vor der zuletzt gesehenen Zeit – warte auf NTP")
        val cm = app.getSystemService(ConnectivityManager::class.java)
        runCatching {
            cm?.registerNetworkCallback(NetworkRequest.Builder().build(), object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { networks[network] = caps; recompute() }
                override fun onLost(network: Network) { networks.remove(network); recompute() }
            })
        }.onFailure { Log.w(TAG, "Netzwerkstatus nicht verfügbar", it); _lan.value = true; _internet.value = true }
        runCatching {
            ContextCompat.registerReceiver(
                app,
                object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = onClockChanged() },
                IntentFilter(Intent.ACTION_TIME_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
        // Richtige Zeit regelmäßig merken – Untergrenze für den nächsten Start
        scope.launch {
            while (true) {
                if (_clockTrusted.value) remember()
                delay(SAVE_MS)
            }
        }
    }

    private fun recompute() {
        val all = networks.values
        val lan = all.any { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) }
        val internet = all.any { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) }
        val gained = (lan && !_lan.value) || (internet && !_internet.value)
        _lan.value = lan
        _internet.value = internet
        // Mit dem Netz kommt meist auch die Uhrzeit – neu bewerten
        if (!_clockTrusted.value) onClockChanged()
        if (gained) {
            Log.i(TAG, "Netz da: lan=$lan internet=$internet")
            _wake.update { it + 1 }
        }
    }

    private fun onClockChanged() {
        val was = _clockTrusted.value
        val now = evaluateClock()
        _clockTrusted.value = now
        if (now) remember()
        if (now && !was) {
            Log.i(TAG, "Systemuhr gestellt")
            _wake.update { it + 1 }
        }
    }

    private fun evaluateClock(): Boolean =
        ClockCheck.trusted(clock.millis(), prefs.getLong(KEY_LAST_GOOD, 0), networkTimeKnown())

    /** Android 13+: Gibt es schon eine NTP-Zeit? Vorher wirft die Abfrage. */
    private fun networkTimeKnown(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && runCatching { SystemClock.currentNetworkTimeClock().millis() }.isSuccess

    private fun remember() {
        val now = clock.millis()
        if (now > prefs.getLong(KEY_LAST_GOOD, 0)) prefs.edit().putLong(KEY_LAST_GOOD, now).apply()
    }

    private companion object {
        const val TAG = "raum.network"
        const val PREFS = "raum_clock"
        const val KEY_LAST_GOOD = "last_good_ms"
        const val SAVE_MS = 5 * 60_000L
    }
}

/**
 * Wartezeit bis zur nächsten Abfrage eines Cloud-Dienstes. Ohne Fehler das normale Intervall; nach Fehlern rasch
 * wieder (15 s, 30 s, 60 s … bis zum Intervall); ist die Anmeldung abgelaufen, selten (das Refresh-Token kann nach
 * einer Störung wieder gelten – ein Versuch kostet nichts, die Seite zeigt solange „neu anmelden“).
 */
fun retryDelayMs(failures: Int, needsReauth: Boolean, intervalMs: Long): Long = when {
    needsReauth -> maxOf(intervalMs, 30 * 60_000L)
    failures <= 0 -> intervalMs
    else -> minOf(intervalMs, 15_000L shl (failures - 1).coerceAtMost(10))
}
