package app.raum.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.raum.data.preferences.TabOrders
import app.raum.data.preferences.inOrder
import app.raum.data.preferences.mergeOrder
import org.koin.compose.koinInject

/** Gespeicherte Reihenfolge einer Leiste: [sort] ordnet die Tasten, [reorder] merkt sich eine neue Folge. */
class TabOrder internal constructor(val saved: List<String>, private val save: (List<String>) -> Unit) {
    fun <T> sort(items: List<T>, key: (T) -> String): List<T> = items.inOrder(saved, key)

    /** [before] = sichtbare Tasten vor dem Ziehen, [after] = danach; Ausgeblendete behalten ihren Platz. */
    fun reorder(before: List<String>, after: List<String>) = save(mergeOrder(saved, before, after))
}

@Composable
fun rememberTabOrder(id: String, store: TabOrders = koinInject()): TabOrder {
    val saved by remember(id, store) { store.order(id) }.collectAsStateWithLifecycle()
    return TabOrder(saved) { store.setOrder(id, it) }
}
