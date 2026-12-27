package com.folzy.sonar.core.sync

import com.folzy.sonar.core.library.LibraryFolders
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/** Экземпляр привязан к одному серверу и слушателю вплоть до завершения текущего обмена. */
internal class FolderStore(
    initial: Map<String, String>,
    private val save: (Map<String, String?>) -> Boolean,
    private val notify: () -> Unit,
) {
    private val lock = Any()
    private val values = MutableStateFlow(initial.filter { LibraryFolders.valid(it.key, it.value) })
    val rows = values.asStateFlow()

    fun apply(edit: LibraryFolders.Edit): Boolean {
        val ok = synchronized(lock) {
            val updated = LibraryFolders(values.value).applying(edit) ?: return@synchronized false
            if (!save(edit.after)) return@synchronized false
            values.value = updated
            true
        }
        if (ok) notify()
        return ok
    }

    fun receive(key: String, value: String?): Boolean = synchronized(lock) {
        if (!LibraryFolders.valid(key, value.orEmpty())) return@synchronized false
        if (values.value[key] == value) return@synchronized true
        if (!save(mapOf(key to value))) return@synchronized false
        values.value = if (value != null) values.value + (key to value) else values.value - key
        true
    }
}

/** SyncEngine выбирает первый адаптер подходящего типа. Не заводим второй путь для setting. */
internal class FolderSync(private val folders: FolderStore, private val rest: SyncAdapter) : SyncAdapter {
    override val types = setOf("setting")
    override fun snapshot(journal: SyncJournalView) = rest.snapshot(journal) +
        folders.rows.value.map { (key, value) -> SyncKey("setting", key) to JsonPrimitive(value) }

    override fun apply(change: SyncChange, journal: SyncJournalView): Boolean {
        if (!change.key.startsWith(LibraryFolders.PREFIX)) return rest.apply(change, journal)
        if (change.type != "setting") return false
        return when (val value = change.value) {
            JsonNull -> folders.receive(change.key, null)
            is JsonPrimitive -> value.isString && folders.receive(change.key, value.content)
            else -> false
        }
    }
}
