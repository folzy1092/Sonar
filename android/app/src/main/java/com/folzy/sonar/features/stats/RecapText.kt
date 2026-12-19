package com.folzy.sonar.features.stats

import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.stats.RecapCard
import com.folzy.sonar.core.stats.RecapEngine
import com.folzy.sonar.core.stats.RecapKind
import com.folzy.sonar.core.stats.RecapRef
import com.folzy.sonar.ui.format.tn
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.math.abs

// Что написано на карточке итогов — порт `ios/Sonar/Features/Stats/RecapText.swift` (как ПК `lib/recap-text.ts`): надзаголовок,
// заголовок, большое число с подписью и строки под ним. Списки (топы, сервисы) и столбики часов карточка рисует сама.
// **Менять в обоих местах: iOS и Android.**

/** Текст карточки: [value] — большое число, [unit] — подпись к нему, [lines] — строки под ним. */
data class RecapCardText(
    val eyebrow: String,
    val title: String,
    val value: Int? = null,
    val unit: String = "",
    val lines: List<String> = emptyList(),
)

/** Подписи итогов на языке интерфейса — одни и те же для экрана и (когда появится) картинки. */
object RecapText {
    /** Месяцы в именительном падеже — один ключ словаря на все 12 (как на ПК). */
    private const val MONTHS = "Январь|Февраль|Март|Апрель|Май|Июнь|Июль|Август|Сентябрь|Октябрь|Ноябрь|Декабрь"
    private const val MONTH_SEPARATOR = '|'
    private const val HOURS_PER_DAY = 24
    private const val MS_PER_HOUR = 3_600_000
    private const val MS_PER_MINUTE = 60_000.0

    private fun locale(): Locale = Locale.forLanguageTag(I18n.lang.code)

    /** «Ноябрь 2026» или «2026». */
    fun periodTitle(ref: RecapRef): String {
        val month = ref.month
        if (ref.kind != RecapKind.Month || month == null) return ref.year.toString()
        val names = t(MONTHS).split(MONTH_SEPARATOR)
        return "${names.getOrElse(month - 1) { "" }} ${ref.year}"
    }

    /** «Итоги месяца» / «Итоги года». */
    fun kindTitle(ref: RecapRef): String = if (ref.kind == RecapKind.Year) t("Итоги года") else t("Итоги месяца")

    fun introLine(ref: RecapRef): String =
        if (ref.kind == RecapKind.Year) t("Твой год в музыке — листай карточки") else t("Твой месяц в музыке — листай карточки")

    /** Число с разделителями разрядов языка интерфейса. */
    fun number(n: Int): String = NumberFormat.getIntegerInstance(locale()).format(n)

    /** «3 ноября 2026» — [ms] — местная полночь дня, мс Unix. */
    fun dateLong(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).withLocale(locale())
            .format(Instant.ofEpochMilli(ms).atZone(zone).toLocalDate())

    fun duration(ms: Long): String {
        val hours = (ms / MS_PER_HOUR).toInt()
        if (hours > 0) return "${number(hours)} ${tn(hours, "час", "часа", "часов")}"
        val minutes = Math.round(ms / MS_PER_MINUTE).toInt()
        return "$minutes ${tn(minutes, "минута", "минуты", "минут")}"
    }

    fun tracks(n: Int): String = "${number(n)} ${tn(n, "трек", "трека", "треков")}"

    /** Имя сервиса из реестра (переведённое). */
    fun serviceTitle(id: ServiceID): String = t(ServiceRegistry.info(id).name)

    fun hourRange(hour: Int): String = "%02d:00–%02d:00".format(hour, (hour + 1) % HOURS_PER_DAY)

    /** Подпись части суток по любимому часу. */
    fun listener(hour: Int): String =
        listOf(t("Ночной слушатель"), t("Утренний слушатель"), t("Дневной слушатель"), t("Вечерний слушатель"))[RecapEngine.partOfDay(hour)]

    fun delta(value: Int?): String? {
        if (value == null || value == 0) return null
        return if (value > 0) {
            t("На {n}% больше, чем в прошлый раз", mapOf("n" to number(value)))
        } else {
            t("На {n}% меньше, чем в прошлый раз", mapOf("n" to number(abs(value))))
        }
    }

    fun card(card: RecapCard, ref: RecapRef): RecapCardText = when (card) {
        RecapCard.Intro -> RecapCardText(kindTitle(ref), periodTitle(ref), lines = listOf(introLine(ref)))
        is RecapCard.Minutes -> {
            val daysText = "${card.days} ${tn(card.days, "день", "дня", "дней")}"
            val playsText = "${number(card.plays)} ${tn(card.plays, "прослушивание", "прослушивания", "прослушиваний")}"
            RecapCardText(
                eyebrow = t("Время с музыкой"),
                title = "",
                value = card.minutes,
                unit = tn(card.minutes, "минута", "минуты", "минут"),
                lines = listOfNotNull(delta(card.delta), t("{days} с музыкой · {plays}", mapOf("days" to daysText, "plays" to playsText))),
            )
        }
        is RecapCard.Tracks -> RecapCardText(t("Топ-5 треков"), card.list.firstOrNull()?.track?.title.orEmpty())
        is RecapCard.Artists -> RecapCardText(t("Топ-5 артистов"), card.list.firstOrNull()?.name.orEmpty())
        is RecapCard.NewArtist -> RecapCardText(
            eyebrow = t("Новый артист"),
            title = card.artist.name,
            lines = listOf(t("Первое прослушивание — {date}", mapOf("date" to dateLong(card.firstPlayed))), duration(card.artist.ms)),
        )
        is RecapCard.Hour -> RecapCardText(t("Любимый час"), hourRange(card.hour), lines = listOf(listener(card.hour)))
        is RecapCard.Day -> RecapCardText(
            eyebrow = t("Самый длинный день"),
            title = dateLong(card.date),
            value = card.minutes,
            unit = tn(card.minutes, "минута", "минуты", "минут"),
            lines = listOf(t("{tracks} за день", mapOf("tracks" to tracks(card.plays)))),
        )
        is RecapCard.OnRepeat -> RecapCardText(
            eyebrow = t("На повторе"),
            title = card.track.track.title,
            value = card.count,
            unit = tn(card.count, "раз за день", "раза за день", "раз за день"),
            lines = listOf(card.track.track.artist, dateLong(card.date)),
        )
        is RecapCard.Services -> RecapCardText(
            eyebrow = t("Сервисы"),
            title = card.list.firstOrNull()?.let { serviceTitle(it.service) }.orEmpty(),
            lines = listOf(t("{pct}% времени — здесь", mapOf("pct" to (card.list.firstOrNull()?.pct ?: 0).toString()))),
        )
    }
}
