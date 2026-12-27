package com.folzy.sonar.core.library

import com.folzy.sonar.core.model.Track
import java.text.Normalizer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Зеркало windows/src/lib/library-editions.ts. Объединяем только разные ref и только для показа. */
internal object Editions {
    private val version = Regex("""(?:^|[\s,./-])(?:remix|rmx|mix|edit|live|acoustic|unplugged|instrumental|demo|remaster(?:ed)?|radio edit|sped up|slowed|reverb|karaoke|ремикс|акустика|лайв|инструментал|концертная версия|версия|демо)(?:$|[\s,./-])""", RegexOption.IGNORE_CASE)
    private val suffix = Regex("""(?:\s*\(([^()]+)\)|\s*\[([^\[\]]+)]|\s+[–—-]\s+(.+))$""")
    private val spaces = Regex("""\s+""")

    fun title(text: String): String {
        var name = text.trim()
        while (name.isNotEmpty()) {
            val match = suffix.find(name) ?: break
            val tag = match.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: break
            if (match.range.first == 0 || !version.containsMatchIn(tag)) break
            name = name.substring(0, match.range.first).trim()
        }
        return name
    }

    private fun normalized(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase()
        .replace('ё', 'е').trim().replace(spaces, " ")

    fun pair(a: String, b: String) = Json.encodeToString(listOf(a, b).sorted())

    data class Group(val name: String, val items: List<Track>)
    data class Results(val groups: List<Group>, val separated: List<Pair<Track, Track>>)

    fun groups(tracks: List<Track>, separate: Set<String>): Results {
        val source = tracks.distinctBy { it.ref }.associateBy { it.ref }
        val blocked = mutableMapOf<String, MutableSet<String>>()
        val detached = separate.mapNotNull { key ->
            val pair = runCatching { Json.decodeFromString<List<String>>(key) }.getOrNull() ?: return@mapNotNull null
            if (pair.size != 2 || pair[0] == pair[1]) return@mapNotNull null
            val a = source[pair[0]] ?: return@mapNotNull null
            val b = source[pair[1]] ?: return@mapNotNull null
            blocked.getOrPut(a.ref) { hashSetOf() }.add(b.ref)
            blocked.getOrPut(b.ref) { hashSetOf() }.add(a.ref)
            a to b
        }
        val buckets = linkedMapOf<Pair<String, String>, MutableList<MutableList<Track>>>()
        for (row in source.values) {
            val artist = normalized(row.artist)
            val title = normalized(title(row.title))
            if (artist.isEmpty() || title.isEmpty()) continue
            val groups = buckets.getOrPut(artist to title) { mutableListOf() }
            val excluded = blocked[row.ref]
            val group = groups.firstOrNull { items -> excluded == null || items.none { it.ref in excluded } }
            if (group == null) groups.add(mutableListOf(row)) else group.add(row)
        }
        return Results(buckets.values.flatten().filter { it.size > 1 }.map { Group(title(it.first().title), it) }, detached)
    }
}
