package com.folzy.sonar.core.search

import com.folzy.sonar.core.model.Track

/**
 * Общий порядок с windows/src/lib/search-match.ts. Сравниваем с уже полученными именами.
 * Одна подготовка запроса на весь список, без внешнего словаря или подмены запроса к сервису.
 */
internal class SearchMatch(query: String, private val whole: Boolean = false) {
    private val raw = normalize(query)
    private val tokens = words(raw)
    private val text = tokens.joinToString(" ")
    private val single = raw.length == 1 && tokens.size == 1
    private val directOnly = raw.length !in 2..120 || tokens.size > 12
    private val layouts = if (directOnly) emptyList() else with(Autocomplete.Layout) {
        listOf(enToRu(raw), enToUk(raw), cyrToEn(raw)).map(::normalize).distinct()
            .filter { it.isNotEmpty() && it != raw }.map(::words).filter { it.isNotEmpty() }
    }
    private val layoutNames = layouts.map { it.joinToString(" ") }
    private val roman = if (directOnly) emptyList() else tokens.map(::latin)
    private val romanText = roman.joinToString(" ")
    private val canRomanize = roman.all { it.isNotEmpty() } && roman.sumOf { it.length } >= 3
    private val cyrillicQuery = text.any { it in spelling }

    fun rank(track: Track): Int = rank(listOf(track.title, track.artist, track.album?.title.orEmpty()))

    fun rank(fields: List<String>): Int {
        if (tokens.isEmpty()) return if (raw.isNotEmpty() && fields.any { normalize(it) == raw }) 0 else NO_MATCH
        if (single) {
            var best = NO_MATCH
            fields.forEachIndexed { index, field ->
                val name = field.lowercase().replace('ё', 'е')
                if (raw in name) {
                    if (words(name) == tokens) return if (index == 0) 0 else 1
                    if (!whole) best = 2
                }
            }
            return best
        }

        val names = fields.map { words(it).joinToString(" ") }
        if (names.firstOrNull() == text) return 0
        if (text in names) return 1
        if (!whole && tokens.all { word -> names.any { word in it } }) return 2
        if (directOnly) return NO_MATCH
        if (layoutNames.any { it in names }) return 3
        val aliases = if (canRomanize && (cyrillicQuery || names.any { name -> name.any { it in spelling } })) {
            names.map(::latin)
        } else emptyList()
        if (romanText in aliases) return 4
        if (!whole && layouts.any { variant -> variant.all { word -> names.any { word in it } } }) return 5
        if (!whole && roman.all { word -> aliases.any { word in it } }) return 6
        if (tokens.size == 1 && names.any { ' ' !in it && typo(text, it) }) return 7
        if (whole && names.size == 1 && tokens.size != names[0].count { it == ' ' } + 1) return NO_MATCH
        if (near(tokens, names)) return 8
        if (aliases.isNotEmpty() && near(roman, aliases)) return 9
        return NO_MATCH
    }

    /** Во всём запросе допускаем одну ошибку. Подсказку сравниваем целиком и по порядку. */
    private fun near(query: List<String>, names: List<String>): Boolean {
        val options = names.flatMap { it.split(' ') }
        var changed = false
        for ((index, word) in query.withIndex()) {
            val exact = if (whole) word == options.getOrNull(index) else word in options
            if (exact) continue
            if (changed) return false
            changed = true
            if (whole) {
                if (!typo(word, options.getOrNull(index) ?: return false)) return false
            } else if (options.none { typo(word, it) }) return false
        }
        return true
    }

    /** Полки сервиса малы. Равные совпадения и неизвестные имена сохраняют порядок провайдера. */
    fun <T> order(items: List<T>, fields: (T) -> List<String>): List<T> =
        items.map { it to rank(fields(it)) }.sortedBy { it.second }.map { it.first }

    /**
     * Лимит применяется после сравнения. В каждом ранге достаточно первых limit разных ref.
     * Совпадение в конце может вытеснить ранний дубль. При равном ранге сохраняем порядок.
     */
    fun tracks(
        list: List<Track>,
        local: Boolean,
        limit: Int = Int.MAX_VALUE,
        available: (String) -> Boolean = { true },
        checkActive: () -> Unit = {},
    ): List<Track> {
        if (limit <= 0) return emptyList()
        val groups = Array(RANKS + 1) { linkedMapOf<String, Track>() }
        for ((i, track) in list.withIndex()) {
            if (i % 64 == 0) checkActive()
            val score = rank(track)
            if (local && score == NO_MATCH) continue
            val group = groups[score.coerceAtMost(RANKS)]
            // Проверка файла нужна только для строки, способной попасть в выдачу.
            if (group.size < limit && track.ref !in group && available(track.ref)) group[track.ref] = track
            if (score == 0 && group.size >= limit) break
        }
        checkActive()
        val result = linkedMapOf<String, Track>()
        for (group in groups) {
            for ((ref, track) in group) {
                result.putIfAbsent(ref, track)
                if (result.size >= limit) return result.values.toList()
            }
        }
        return result.values.toList()
    }

    companion object {
        const val NO_MATCH = 100
        const val RANKS = 10
        private val whitespace = Regex("[\\s\\p{Z}\\uFEFF]+")
        private val word = Regex("[\\p{L}\\p{N}]+")
        private val number = Regex("\\p{N}")
        private val spelling = "абвгдежзийклмнопрстуфхцчшщъыьэюяіїєґ".toList().zip(
            listOf(
                "a", "b", "v", "g", "d", "e", "zh", "z", "i", "y", "k", "l", "m", "n", "o", "p",
                "r", "s", "t", "u", "f", "kh", "ts", "ch", "sh", "shch", "", "y", "", "e", "yu", "ya",
                "i", "yi", "ye", "g",
            ),
        ).toMap()

        private fun normalize(value: String) = value.lowercase().replace('ё', 'е').replace(whitespace, " ").trim()

        private fun words(value: String) =
            word.findAll(value.lowercase().replace('ё', 'е')).map { it.value }.toList()

        private fun latin(value: String): String {
            if (value.none { it in spelling }) return value
            return buildString {
                for ((i, letter) in value.withIndex()) {
                    if ((letter == 'ь' || letter == 'ъ') && value.getOrNull(i + 1) == 'е') append('y')
                    else append(spelling[letter] ?: letter)
                }
            }
        }

        private fun typo(a: String, b: String): Boolean {
            if (a.length !in 4..64 || b.length < 4 || kotlin.math.abs(a.length - b.length) > 1 ||
                number.containsMatchIn(a) || number.containsMatchIn(b)
            ) return false
            var i = 0
            while (i < minOf(a.length, b.length) && a[i] == b[i]) i++
            if (a.length < b.length) return a.regionMatches(i, b, i + 1, a.length - i)
            if (a.length > b.length) return a.regionMatches(i + 1, b, i, b.length - i)
            return i == a.length || a.regionMatches(i + 1, b, i + 1, a.length - i - 1) ||
                (i + 1 < a.length && a[i + 1] == b[i] && a[i] == b[i + 1] &&
                    a.regionMatches(i + 2, b, i + 2, a.length - i - 2))
        }
    }
}
