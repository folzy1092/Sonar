package com.folzy.sonar.ui.format

import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.Lang
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.abs

// Числа и слова при числе для экранов. Порт `I18n.plural` / `ruPlural` / `plPlural` (`ios/Sonar/Core/I18n/I18n.swift`),
// `CompactNumber` (`Core/Library/ArtistPageCore.swift`), `TrackRow.time` и `tracksCount` (iOS) — менять в обоих местах.
// Лежит в ui/, а не в core/i18n: ядро словарей в этом шаге не трогали, при случае плюрал уедет туда.

/** Слово при числе: `plural(5, "трек", "трека", "треков")` → «треков» / «tracks» / «треків» / «utworów». */
object Plural {
    /** Русское правило: 0 — одна форма, 1 — две, 2 — три. */
    fun ruIndex(n: Int): Int {
        val a = abs(n) % 100
        val b = a % 10
        if (a in 11..19) return 2
        if (b in 2..4) return 1
        return if (b == 1) 0 else 2
    }

    /** Польское правило: 0 — 1, 1 — 2–4 (кроме 12–14), 2 — остальное. */
    fun plIndex(n: Int): Int {
        val a = abs(n)
        if (a == 1) return 0
        val b = a % 10
        val c = a % 100
        return if (b in 2..4 && (c < 12 || c > 14)) 1 else 2
    }

    /**
     * Перевод ключа «один|два|много» берётся из словаря как есть; нет перевода — русская форма. Две формы в переводе
     * (en, es, de) — «один» и «остальные».
     */
    fun choose(n: Int, one: String, few: String, many: String, lang: Lang, translate: (String) -> String): String {
        val ru = listOf(one, few, many)[ruIndex(n)]
        if (lang == Lang.Ru) return ru
        val key = "$one|$few|$many"
        val raw = translate(key)
        if (raw == key) return ru
        val forms = raw.split('|')
        if (forms.size == 2) return if (abs(n) == 1) forms[0] else forms[1]
        val index = if (lang == Lang.Pl) plIndex(n) else ruIndex(n)
        return forms.getOrElse(index) { forms.last() }
    }
}

/** `tn(5, "трек", "трека", "треков")` — слово при числе на языке интерфейса. */
fun tn(n: Int, one: String, few: String, many: String): String =
    Plural.choose(n, one, few, many, I18n.lang) { I18n.translate(it) }

/** «221 трек» / «8 треков» — на языке интерфейса. */
fun tracksCount(n: Int): String = "$n " + tn(n, "трек", "трека", "треков")

/** Число коротко, до одной цифры после запятой, на языке Sonar: ru «109,3 тыс.», en «109.3K». Как ПК `lib/format.ts` `compact`. */
object CompactNumber {
    private class Style(val separator: Char, val suffixes: List<String>)

    private const val NBSP = ' '

    // тысячи, миллионы, миллиарды (short-формы ICU)
    private val styles = mapOf(
        Lang.Ru to Style(',', listOf("${NBSP}тыс.", "${NBSP}млн", "${NBSP}млрд")),
        Lang.En to Style('.', listOf("K", "M", "B")),
        Lang.Uk to Style(',', listOf("${NBSP}тис.", "${NBSP}млн", "${NBSP}млрд")),
        Lang.Es to Style(',', listOf("${NBSP}mil", "${NBSP}M", "${NBSP}mil${NBSP}M")),
        Lang.De to Style(',', listOf("${NBSP}Tsd.", "${NBSP}Mio.", "${NBSP}Mrd.")),
        Lang.Pl to Style(',', listOf("${NBSP}tys.", "${NBSP}mln", "${NBSP}mld")),
    )

    fun format(n: Int, lang: Lang): String {
        val style = styles.getValue(lang)
        val sign = if (n < 0) "-" else ""
        var unit = -1
        var value = BigDecimal(abs(n.toLong()))
        // 999 999 → «1 млн», а не «1000 тыс.»: после округления переходим к следующему разряду
        while (unit < style.suffixes.size - 1 && (value >= THOUSAND || (unit >= 0 && rounded(value) >= THOUSAND))) {
            value = value.divide(THOUSAND)
            unit++
        }
        val shown = if (unit < 0) value.setScale(0) else rounded(value)
        val text = shown.stripTrailingZeros().toPlainString().replace('.', style.separator)
        return sign + text + if (unit < 0) "" else style.suffixes[unit]
    }

    private val THOUSAND = BigDecimal(1000)

    private fun rounded(value: BigDecimal): BigDecimal = value.setScale(1, RoundingMode.HALF_EVEN)
}

/** Длительность трека: `3:05`; минуты не режем часами, как iOS `TrackRow.time`. */
fun formatDuration(ms: Int): String {
    val seconds = maxOf(0, ms / 1000)
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}
