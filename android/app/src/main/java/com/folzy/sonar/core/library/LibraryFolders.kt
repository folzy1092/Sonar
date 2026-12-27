package com.folzy.sonar.core.library

import java.util.UUID

/** Нормализация только для чтения. Порядок прихода полей при синхронизации не влияет на дерево. */
internal class LibraryFolders(val rows: Map<String, String>) {
    data class Item(val id: String, val folder: Boolean)
    data class Edit(val before: Map<String, String>, val after: Map<String, String>) {
        fun undo() = Edit(after, before)
    }

    val names = mutableMapOf<String, String>()
    val parents = mutableMapOf<String, String>()
    val playlists = mutableMapOf<String, String>()

    init {
        for ((key, value) in rows) {
            if (value.isEmpty() || !valid(key, value)) continue
            when {
                key.startsWith(NAME) -> names[key.removePrefix(NAME)] = value
                key.startsWith(PARENT) -> parents[key.removePrefix(PARENT)] = value
                key.startsWith(PLAYLIST) -> playlists[key.removePrefix(PLAYLIST)] = value
            }
        }
        parents.entries.removeAll { (id, parent) -> id !in names || parent !in names }
        playlists.entries.removeAll { it.value !in names }
        val done = hashSetOf<String>()
        for (start in names.keys) {
            if (start in done) continue
            val path = linkedMapOf<String, Int>()
            var cursor: String? = start
            while (cursor != null && cursor !in done) {
                val index = path[cursor]
                if (index != null) {
                    parents.remove(path.keys.drop(index).min())
                    break
                }
                path[cursor] = path.size
                cursor = parents[cursor]
            }
            done.addAll(path.keys)
        }
    }

    fun children(parent: String?) = names.keys.filter { parents[it] == parent }
        .sortedWith(compareBy<String> { names.getValue(it).lowercase() }.thenBy { it })

    fun canMove(item: Item, to: String?): Boolean {
        if (to != null && to !in names) return false
        if (!item.folder) return playlistKey.matches(item.id)
        if (item.id !in names) return false
        var at = to
        while (at != null) {
            if (at == item.id) return false
            at = parents[at]
        }
        return true
    }

    private fun edit(changes: Map<String, String>): Edit? {
        if (!changes.all { (key, value) -> valid(key, value) }) return null
        val before = changes.keys.associateWith { rows[it].orEmpty() }
        return if (before == changes) null else Edit(before, changes)
    }

    fun create(name: String, parent: String?, id: String = UUID.randomUUID().toString()): Edit? {
        val clean = name.trim()
        if (clean.isEmpty() || NAME + id in rows || parent != null && parent !in names) return null
        return edit(mapOf(NAME + id to clean, PARENT + id to parent.orEmpty()))
    }

    fun remove(id: String) = if (id !in names) null else edit(mapOf(NAME + id to ""))
    fun rename(id: String, name: String) = if (id !in names || name.isBlank()) null else edit(mapOf(NAME + id to name.trim()))

    fun move(item: Item, to: String?): Edit? {
        if (!canMove(item, to)) return null
        val key = if (item.folder) PARENT else PLAYLIST
        if ((if (item.folder) parents else playlists)[item.id] == to) return null
        return edit(mapOf(key + item.id to to.orEmpty()))
    }

    fun applying(edit: Edit): Map<String, String>? {
        if (edit.before.keys != edit.after.keys || edit.before.any { rows[it.key].orEmpty() != it.value }) return null
        for ((key, value) in edit.after) {
            if (!valid(key, value)) return null
            if (key.startsWith(NAME)) continue
            if (value.isNotEmpty() && value !in names) return null
            if (key.startsWith(PARENT)) {
                val id = key.removePrefix(PARENT)
                if (NAME + id !in edit.after && !canMove(Item(id, true), value.ifEmpty { null })) return null
            }
        }
        return rows + edit.after
    }

    companion object {
        const val PREFIX = "library.folders.v1."
        const val NAME = PREFIX + "name."
        const val PARENT = PREFIX + "parent."
        const val PLAYLIST = PREFIX + "playlist."
        private val playlistKey = Regex("[a-zA-Z0-9_:-]{1,128}")
        private fun uuid(value: String) = value.length == 36 && runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

        fun valid(key: String, value: String): Boolean = when {
            key.startsWith(NAME) -> uuid(key.removePrefix(NAME)) && value == value.trim() &&
                value.codePointCount(0, value.length) <= 120 && value.none { it.isISOControl() || it.category == CharCategory.FORMAT }
            key.startsWith(PARENT) -> uuid(key.removePrefix(PARENT)) && (value.isEmpty() || uuid(value))
            key.startsWith(PLAYLIST) -> playlistKey.matches(key.removePrefix(PLAYLIST)) && (value.isEmpty() || uuid(value))
            else -> false
        }
    }
}
