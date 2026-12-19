package com.folzy.sonar.playback.wave

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.text.TitleSplit

/**
 * Повторы исполнителей в волне (docs/WAVE_ARTIST_REPEATS.md) — порт `windows/src-tauri/src/wave_repeats.rs`.
 * **Менять во всех местах:** ПК `wave_repeats.rs`, iPhone `ios/Sonar/Playback/WaveRepeats.swift`; общий набор
 * примеров — `docs/fixtures/wave-repeats.tsv`.
 *
 * Лимиты разнообразия раньше смотрели только на главного артиста, и один исполнитель проходил в 7 из 10 треков — то
 * соавтором, то фитом, то в названии перезалива. Здесь — ключи повторов трека и окно по выданным трекам. Вкус,
 * «Никогда», пауза и лимит сессии остаются по `artistKey` — этот файл их не трогает.
 *
 * Правило обычной волны: в любом окне из [WINDOW] треков один исполнитель — не больше [CAP] раз, между появлениями —
 * не меньше [GAP] других треков. Не хватает кандидатов — сначала ослабляется интервал, потом лимит. Артист волны по
 * треку — вне правила. Регулярки — как в Rust; `(?i)` у нас `(?iu)` (регистр кириллицы).
 */
object WaveRepeats {
    const val WINDOW = 10
    const val CAP = 2
    const val GAP = 3

    /**
     * Пробел как `\s` в Rust и ICU (White_Space: в том числе U+00A0 и U+0085). У JVM `\s` — только ASCII, и «feat.» с
     * неразрывным пробелом не находился бы; на Android (ICU) то же выражение даёт тот же ответ.
     */
    private const val WS = """[\s\p{Z}\u0085]"""

    /** Явный фит в имени исполнителя: «Другой feat. OBLADAET», «A при участии B». */
    private val featName = Regex("""(?iu)$WS+(?:feat\.?|ft\.?|featuring|при$WS+участии)$WS+""")

    /** Фит в скобках названия: «Трек (feat. OBLADAET)». */
    private val featBracket = Regex("""(?iu)[(\[]$WS*(?:feat\.?|ft\.?|featuring|при$WS+участии)$WS+([^()\[\]]+?)$WS*[)\]]""")

    /** Фит в названии без скобок — только с точкой или полным словом: «Трек feat. OBLADAET». */
    private val featTail = Regex("""(?iu)$WS(?:feat\.|ft\.|featuring|при$WS+участии)$WS+(.+?)$WS*(?:$|[(\[]|$WS[-\x{2013}\x{2014}]$WS)""")

    /** Части составного имени — те же разделители, что `TrackText.firstArtist` и Rust `title_split::MULTI_ARTIST`. */
    private val multiArtist = Regex("""(?iu)$WS*,$WS*|$WS+(?:&|feat\.?|ft\.?|x\+?|\+|×|и|and|with|w/)$WS+""")

    /**
     * Ключи трека. [strong] — исполнитель точно есть в треке; [weak] — часть составного имени («kill me, obladaet» →
     * «obladaet»): совпадает только с чужим `strong`, так «Tyler, The Creator» не дробится, а неизвестные не склеиваются.
     */
    data class Keys(val strong: List<String> = emptyList(), val weak: List<String> = emptyList()) {
        /** Все ключи строкой для тестов: слабые — с `~`. */
        fun flat(): List<String> = strong + weak.map { "~$it" }

        val all: Set<String> get() = (strong + weak).toSet()

        companion object {
            val NONE = Keys()
        }
    }

    /** Насколько кандидат нарушает правило: [level] 0 — соблюдено, 1 — только интервал, 2 — лимит окна; потом штраф. */
    data class Cost(val level: Int = 0, val penalty: Int = 0) : Comparable<Cost> {
        override fun compareTo(other: Cost): Int = compareValuesBy(this, other, { it.level }, { it.penalty })
    }

    /** Диагностика порции — только в памяти устройства, никуда не отправляется. */
    data class Stats(val relaxedGap: Int = 0, val relaxedCap: Int = 0, val short: Int = 0, val blocked: Int = 0) {
        val relaxed: Boolean get() = relaxedGap + relaxedCap > 0
    }

    /** Как `char::is_alphanumeric` в Rust: Alphabetic или Numeric (Nd, Nl, No); `isLetterOrDigit` не знает «Ⅳ», «½», «²». */
    private fun isAlphanumeric(cp: Int): Boolean = Character.isAlphabetic(cp) ||
        Character.getType(cp).let { it == Character.DECIMAL_DIGIT_NUMBER.toInt() || it == Character.LETTER_NUMBER.toInt() || it == Character.OTHER_NUMBER.toInt() }

    private fun push(list: MutableList<String>, name: String) {
        val key = TitleSplit.fold(name.trim { it.isWhitespace() || it == ',' || it == '&' })
        if (key.codePoints().anyMatch(::isAlphanumeric) && key !in list) list += key
    }

    fun keys(reference: String, artist: String, artists: List<String>, title: String): Keys {
        val names = artists.filter { it.isNotBlank() }.toMutableList()
        if (names.isEmpty()) names += artist else names += featName.split(artist).drop(1)
        featBracket.findAll(title).forEach { m -> m.groups[1]?.value?.let(names::add) }
        featTail.find(title)?.groups?.get(1)?.value?.let(names::add)
        // перезалив SoundCloud / YouTube: настоящий артист из «АРТИСТ - ТРЕК» — по правилам показа и поиска текста
        if (reference.startsWith("sc:") || reference.startsWith("yt:")) {
            val real = TitleSplit.searchPair(artist, title).artist
            if (real.isNotBlank() && TitleSplit.fold(real) != TitleSplit.fold(artist)) names += real
        }
        val strong = mutableListOf<String>()
        for (name in names) for (part in featName.split(name)) push(strong, part)
        val weak = mutableListOf<String>()
        for (name in strong) {
            val parts = multiArtist.split(name).map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.size > 1) {
                for (p in parts) {
                    val k = TitleSplit.fold(p)
                    if (k !in strong) push(weak, k)
                }
            }
        }
        return Keys(strong, weak)
    }

    fun keys(track: Track): Keys = keys(track.ref, track.artist, track.artists.map { it.name }, track.title)

    private fun has(t: Keys, key: String) = key in t.strong || key in t.weak

    private fun sure(t: Keys, key: String) = key in t.strong

    /**
     * Окно повторов: ключи выданных треков (старые первыми; хватает последних `WINDOW - 1`) и ключи вне правила
     * (артист волны по треку). [on] = false — правило выключено (старое поведение, для симуляции «до»).
     */
    class Repeats(history: List<Keys> = emptyList(), val exempt: Set<String> = emptySet(), val on: Boolean = true) {
        val history: List<Keys> = history.takeLast(WINDOW - 1)

        /** Цена кандидата [cand] после истории и [chosen] (уже выбранных в этой порции, по порядку). */
        fun cost(chosen: List<Keys>, cand: Keys): Cost {
            if (!on) return Cost()
            val seq = history + chosen
            val recent = seq.takeLast(WINDOW - 1)
            var hits = 0
            var nearest = Int.MAX_VALUE
            for (key in cand.strong + cand.weak) {
                if (key in exempt) continue
                // часть составного имени считается, только если в окне этот исполнитель есть точно
                if (!sure(cand, key) && recent.none { sure(it, key) }) continue
                var count = 0
                for ((i, t) in recent.withIndex()) {
                    if (has(t, key)) {
                        count += 1
                        nearest = minOf(nearest, recent.size - i)
                    }
                }
                hits = maxOf(hits, count)
            }
            val gap = if (nearest <= GAP) GAP + 1 - nearest else 0
            val level = if (hits >= CAP) 2 else if (gap > 0) 1 else 0
            val penalty = (if (level == 2) hits * 4 else 0) + gap
            return Cost(level, penalty)
        }

        /** Чистый порядок по одному правилу: на место — кандидат с наименьшей ценой, при равной — выше по списку. */
        fun arrange(cands: List<Keys>, n: Int): List<Int> {
            val out = mutableListOf<Int>()
            while (out.size < n) {
                val chosen = out.map { cands[it] }
                val best = cands.indices.filter { it !in out }.minWithOrNull(compareBy({ cost(chosen, cands[it]) }, { it }))
                    ?: break
                out += best
            }
            return out
        }

        /** Сколько мест порции пришлось ослабить и почему. [rest] — кандидаты пула, что не попали в порцию. */
        fun audit(out: List<Keys>, rest: List<Keys>): Stats {
            var gap = 0
            var cap = 0
            var short = 0
            var blocked = 0
            for (i in out.indices) {
                val before = out.subList(0, i)
                when (cost(before, out[i]).level) {
                    0 -> continue
                    1 -> gap += 1
                    else -> cap += 1
                }
                if (rest.any { cost(before, it).level == 0 }) blocked += 1 else short += 1
            }
            return Stats(gap, cap, short, blocked)
        }
    }

    /** Нарушения правила в готовой последовательности начиная с места [from] — проверка порядка после перестановок. */
    fun violations(seq: List<Keys>, exempt: Set<String>, from: Int = 0): Int =
        (from until seq.size).count { i -> Repeats(seq.subList(0, i), exempt).cost(emptyList(), seq[i]).level > 0 }
}
