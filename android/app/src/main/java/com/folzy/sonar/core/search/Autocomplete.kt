package com.folzy.sonar.core.search

import com.folzy.sonar.core.model.Track

// Подсказка-дописывание в поиске: набрал «Onda» — под полем чип «Onda Andar ↗». Порт `ios/Sonar/Core/Search/Autocomplete.swift`
// (на ПК — `windows/src/lib/autocomplete.ts`): те же источники, приоритет и раскладки — **менять во всех местах: iOS,
// Windows, Android.** Кандидаты — только то, что уже есть у пользователя: артисты Любимых → история поиска → недавнее.
// Без сети, на каждую букву — поиск по готовому списку. Тесты — `AutocompleteTest.kt`.
object Autocomplete {
    /** Подсказку показываем от стольких набранных символов. */
    const val MIN_TYPED = 2

    /** Кандидат длиннее — пропускаем. */
    const val MAX_CANDIDATE = 60

    data class Suggestion(
        /** Кандидат целиком, в регистре оригинала — им заменяется текст при принятии. */
        val full: String,
        /** Что дописать после набранного. При другой раскладке — пусто (показываем `full`). */
        val tail: String,
        /** Исправление или другая раскладка: «щтвф» → «Onda Andar»; при принятии заменяется весь текст. */
        val relayout: Boolean,
    )

    // кандидаты

    private fun artistNames(track: Track): List<String> {
        val names = track.artists.map { it.name }.filter { it.isNotEmpty() }
        return names.ifEmpty { listOf(track.artist) }
    }

    private class Count(val name: String, var n: Int, val first: Int)

    /** Артисты Любимых: у кого больше лайкнутых треков — выше; при равенстве — кто раньше в списке. */
    fun likedArtists(liked: List<Track>): List<String> {
        val counts = HashMap<String, Count>()
        liked.forEachIndexed { index, track ->
            for (raw in artistNames(track)) {
                val name = raw.trim()
                val key = name.lowercase()
                if (key.isEmpty()) continue
                val was = counts[key]
                if (was == null) counts[key] = Count(name, 1, index) else was.n += 1
            }
        }
        return counts.values.sortedWith(compareByDescending<Count> { it.n }.thenBy { it.first }).map { it.name }
    }

    /**
     * Один список по приоритету: Любимые → история поиска → недавнее (новые первыми). Без дублей (регистр не важен),
     * без пустых и длиннее `MAX_CANDIDATE`.
     */
    fun candidates(liked: List<Track>, history: List<String>, recent: List<Track>): List<String> {
        val all = likedArtists(liked) + history + recent.flatMap { artistNames(it) + it.title }
        val seen = HashSet<String>()
        val out = mutableListOf<String>()
        for (raw in all) {
            val text = raw.trim()
            if (text.isEmpty() || text.length > MAX_CANDIDATE) continue
            if (seen.add(text.lowercase())) out += text
        }
        return out
    }

    // подсказка

    private fun firstStarting(candidates: List<String>, typed: String): String? {
        val query = typed.lowercase()
        return candidates.firstOrNull { it.length > typed.length && it.lowercase().startsWith(query) }
    }

    /** Сначала дописывание по началу строки, затем исправление по целому имени. */
    fun suggest(candidates: List<String>, typed: String): Suggestion? {
        if (typed.trim().length < MIN_TYPED) return null
        val original = typed.lowercase()
        if (candidates.any { it.lowercase() == original }) return null
        firstStarting(candidates, typed)?.let { return Suggestion(it, it.drop(typed.length), relayout = false) }
        val layouts = listOf(Layout.cyrToEn(typed), Layout.enToRu(typed), Layout.enToUk(typed)).filter { it != original }
        for (alt in layouts) {
            candidates.firstOrNull { it.lowercase() == alt }?.let { return Suggestion(it, "", relayout = true) }
        }
        for (alt in layouts) {
            firstStarting(candidates, alt)?.let { return Suggestion(it, "", relayout = true) }
        }
        if (typed.length > MAX_CANDIDATE) return null
        val match = SearchMatch(typed, whole = true)
        var best = SearchMatch.NO_MATCH
        var suggestion: Suggestion? = null
        for (candidate in candidates) {
            val rank = match.rank(listOf(candidate))
            if (rank < 2) return null
            if (rank < best) {
                best = rank
                suggestion = Suggestion(candidate, "", relayout = true)
            }
        }
        return suggestion
    }

    // раскладка

    /** ЙЦУКЕН ↔ QWERTY, как `quick-core.ts`: русская, украинская (і ї є, ґ — на клавише г) и обратно. */
    object Layout {
        private const val EN = "`qwertyuiop[]asdfghjkl;'zxcvbnm,."
        private const val RU = "ёйцукенгшщзхъфывапролджэячсмитьбю"
        private const val UK = "'йцукенгшщзхїфівапролджєячсмитьбю"

        /** Первая запись для символа побеждает (как `uniquingKeysWith` в Swift). */
        private fun map(from: String, to: String): Map<Char, Char> {
            val out = LinkedHashMap<Char, Char>()
            from.zip(to).forEach { (a, b) -> out.putIfAbsent(a, b) }
            return out
        }

        private val enRu = map(EN, RU)
        private val enUk = map(EN, UK)

        // русские буквы перекрывают украинские на общих клавишах — как в Windows (они совпадают)
        private val cyrEn = map(UK, EN) + map(RU, EN) + mapOf('ґ' to 'u')

        private fun convert(text: String, table: Map<Char, Char>): String =
            text.lowercase().map { table[it] ?: it }.joinToString("")

        /** `ghbdtn` → `привет`. */
        fun enToRu(text: String): String = convert(text, enRu)

        /** `ghbdsn` → `привіт`. */
        fun enToUk(text: String): String = convert(text, enUk)

        /** `руддщ` → `hello`. */
        fun cyrToEn(text: String): String = convert(text, cyrEn)
    }
}
