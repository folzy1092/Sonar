package com.folzy.sonar.features.stats

import com.folzy.sonar.core.history.StatsBucket
import com.folzy.sonar.core.history.StatsPeriod
import com.folzy.sonar.core.stats.RecapPeriods
import com.folzy.sonar.core.stats.RecapRef
import com.folzy.sonar.ui.format.tn
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

// Чистая логика экрана «Статистика» и «Итогов» (подписи осей, длительность, список периодов) — порт кусков
// `StatsView.swift` и `RecapEntry.swift` iPhone, чтобы проверять без Compose. **Менять в обоих местах: iOS и Android.**

object StatsLogic {
    /** Ключ настройки открытого периода (docs/SETTINGS.md): `week` / `month` / `year` / `all`. */
    const val PERIOD_KEY = "stats.period"

    /** Дни недели и месяцы — ключи словаря (как `weekdayKeys` / `monthKeys` в `StatsView.swift`). */
    val WEEKDAY_KEYS = listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс")
    val MONTH_KEYS = listOf("янв", "фев", "мар", "апр", "май", "июн", "июл", "авг", "сен", "окт", "ноя", "дек")

    /** Месяцев в «Итогах» — не больше года назад: старее открываются через итоги года. */
    const val MAX_RECAP_MONTHS = 12

    private const val WEEK_DAYS = 7
    private const val DAY_LABEL_STEP = 5
    private const val MONTH_LABEL_STEP = 3
    private const val MONTHS_IN_YEAR = 12
    private const val MS_PER_HOUR = 3_600_000
    private const val MS_PER_MINUTE = 60_000.0
    private const val MIN_BAR = 0.0f

    fun raw(period: StatsPeriod): String = period.name.lowercase()

    /** Период из настройки; пусто или чужое — «Месяц». */
    fun periodOf(raw: String?): StatsPeriod = StatsPeriod.entries.firstOrNull { it.name.lowercase() == raw } ?: StatsPeriod.Month

    /** Название периода — ключ словаря. */
    fun periodTitleKey(period: StatsPeriod): String = when (period) {
        StatsPeriod.Week -> "Неделя"
        StatsPeriod.Month -> "Месяц"
        StatsPeriod.Year -> "Год"
        StatsPeriod.All -> "Всё время"
    }

    /** «3 часа» / «42 минуты» (часы — если есть хотя бы один целый), на языке интерфейса. */
    fun durationText(ms: Long): String {
        val hours = (ms / MS_PER_HOUR).toInt()
        if (hours > 0) return "$hours " + tn(hours, "час", "часа", "часов")
        val minutes = Math.round(ms / MS_PER_MINUTE).toInt()
        return "$minutes " + tn(minutes, "минута", "минуты", "минут")
    }

    /** Подпись выбранного столбика: «5 декабря» (день) или «декабрь 2026» (месяц), на языке [locale]. */
    fun bucketTitle(bucket: StatsBucket, zone: ZoneId, locale: Locale): String {
        val pattern = if (bucket.unit == StatsBucket.Unit.Day) "d MMMM" else "LLLL y"
        return DateTimeFormatter.ofPattern(pattern, locale).format(Instant.ofEpochMilli(bucket.start).atZone(zone))
    }

    /** Доля столбика от самого высокого (0–1); `top` ≤ 0 — пусто. */
    fun fraction(value: Long, top: Long): Float = if (top <= 0) MIN_BAR else (value.toFloat() / top).coerceIn(0f, 1f)

    /**
     * Подпись под столбиком: неделя — день недели, месяц — число через 5 (считая от последнего), год — месяц
     * (при длинном «всё время» — через три). [translate] — перевод ключа словаря.
     */
    fun axisLabel(bucket: StatsBucket, index: Int, count: Int, zone: ZoneId, translate: (String) -> String): String {
        val date = Instant.ofEpochMilli(bucket.start).atZone(zone).toLocalDate()
        return when {
            bucket.unit == StatsBucket.Unit.Day && count <= WEEK_DAYS -> translate(WEEKDAY_KEYS[date.dayOfWeek.value - 1])
            bucket.unit == StatsBucket.Unit.Day -> if ((count - 1 - index) % DAY_LABEL_STEP == 0) date.dayOfMonth.toString() else ""
            else -> {
                val label = translate(MONTH_KEYS[date.monthValue - 1])
                if (count > MONTHS_IN_YEAR && (count - 1 - index) % MONTH_LABEL_STEP != 0) "" else label
            }
        }
    }

    /** Кнопки «Итогов»: сначала годы, затем месяцы (не больше [MAX_RECAP_MONTHS]), свежие первыми. */
    fun recapChips(periods: RecapPeriods): List<RecapRef> =
        periods.years.map { it.ref } + periods.months.take(MAX_RECAP_MONTHS).map { it.ref }

    /** Подпись для чтения с экрана: «+5% к прошлому периоду». */
    fun deltaLabel(delta: Int, suffix: String): String = "${if (delta > 0) "+" else ""}$delta% $suffix"

    /** Бежать ли числу от нуля: системная шкала анимаций 0 («убрать анимации», «уменьшить движение») — показать итог сразу. */
    fun animatesCounts(animatorDurationScale: Float): Boolean = animatorDurationScale != 0f
}
