package app.raum.data.preferences

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Gespeicherte Reihenfolge der Leisten (Navigation links, Haushalt, Musik, Geräte) – per langem Druck geändert. */
interface TabOrders {
    fun order(id: String): StateFlow<List<String>>
    fun setOrder(id: String, keys: List<String>)
}

class TabOrderStore(context: Context) : TabOrders {
    private val prefs = context.getSharedPreferences("raum_tab_order", Context.MODE_PRIVATE)
    private val flows = mutableMapOf<String, MutableStateFlow<List<String>>>()

    @Synchronized
    private fun flow(id: String) = flows.getOrPut(id) { MutableStateFlow(decode(prefs.getString(id, null))) }

    override fun order(id: String): StateFlow<List<String>> = flow(id).asStateFlow()

    override fun setOrder(id: String, keys: List<String>) {
        prefs.edit().putString(id, encode(keys)).apply()
        flow(id).value = keys
    }

    /** Werksreset / Übergabe: wieder die Standardreihenfolge. */
    @Synchronized
    fun clearAll() {
        prefs.edit().clear().apply()
        flows.values.forEach { it.value = emptyList() }
    }

    private companion object {
        // Schlüssel enthalten keine Zeilenumbrüche (IDs, Enum-Namen)
        fun encode(keys: List<String>) = keys.joinToString("\n")
        fun decode(s: String?) = s?.split("\n")?.filter { it.isNotEmpty() } ?: emptyList()
    }
}

/** [items] in der gespeicherten Reihenfolge; Unbekannte (neu dazugekommen) behalten ihren Platz relativ zueinander am Ende. */
fun <T> List<T>.inOrder(saved: List<String>, key: (T) -> String): List<T> {
    if (saved.isEmpty()) return this
    val pos = saved.withIndex().associate { (i, k) -> k to i }
    return sortedBy { pos[key(it)] ?: Int.MAX_VALUE }
}

/**
 * Neue Reihenfolge der sichtbaren Tasten [visible] in die gespeicherte [saved] einarbeiten: Ausgeblendete (z. B. „Musik“
 * ohne Lautsprecher) behalten ihren Platz, die sichtbaren füllen ihre bisherigen Plätze in der neuen Folge.
 */
fun mergeOrder(saved: List<String>, current: List<String>, visible: List<String>): List<String> {
    val base = saved + current.filter { it !in saved }
    val shown = visible.toSet()
    val next = visible.iterator()
    val merged = base.map { if (it in shown && next.hasNext()) next.next() else it }.filter { it !in shown || it in visible }
    // Sichtbare, die noch nirgends standen
    return (merged + visible.filter { it !in merged }).distinct()
}
