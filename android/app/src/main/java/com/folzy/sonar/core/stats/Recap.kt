package com.folzy.sonar.core.stats

import com.folzy.sonar.core.history.ArtistStat
import com.folzy.sonar.core.history.TrackStat
import com.folzy.sonar.core.model.ServiceID
import java.time.LocalDate
import java.time.ZoneId

// Итоги месяца и года — порт `ios/Sonar/Core/Stats/Recap.swift` (там — порт Windows `store/recap.rs` и `lib/recap-core.ts`)
// по журналу прослушиваний (`core/history/PlayLog.kt`). **Менять в обоих местах: iOS и Android (и ПК).** Отличия от Swift:
// время — миллисекунды Unix, а `Date` / `Calendar` — `Long` и `ZoneId` (по умолчанию местный пояс; тесты передают UTC);
// «местная полночь дня» — тоже мс Unix. Подсчёт — `RecapEngine.kt`, цвета — `RecapColors.kt`.

enum class RecapKind { Month, Year }

/** Полуоткрытый отрезок времени `[start, end)`, мс Unix. */
data class RecapSpan(val start: Long, val end: Long) {
    operator fun contains(at: Long): Boolean = at >= start && at < end
}

/** Какие итоги: месяц ([month] 1–12) или год ([month] = null). */
data class RecapRef(val kind: RecapKind, val year: Int, val month: Int?) {
    /** Ключ итогов — для `stats.recap_seen` и имени картинки, как на ПК: `month-2026-11`, `year-2026`. */
    val id: String
        get() {
            val m = month
            if (kind != RecapKind.Month || m == null) return "year-$year"
            return "month-$year-${if (m < 10) "0" else ""}$m"
        }

    /** Прошлый такой же период — для «к прошлому разу». */
    val previous: RecapRef
        get() {
            val m = month
            if (kind != RecapKind.Month || m == null) return RecapRef.year(year - 1)
            return if (m == 1) RecapRef.month(year - 1, 12) else RecapRef.month(year, m - 1)
        }

    /** С местной полуночи первого дня до местной полуночи после последнего; null — не удалось посчитать. */
    fun interval(zone: ZoneId): RecapSpan? = runCatching {
        val first = LocalDate.of(year, if (kind == RecapKind.Month) month ?: 1 else 1, 1)
        val next = if (kind == RecapKind.Month) first.plusMonths(1) else first.plusYears(1)
        RecapSpan(startOf(first, zone), startOf(next, zone))
    }.getOrNull()

    companion object {
        fun month(year: Int, month: Int) = RecapRef(RecapKind.Month, year, month)

        fun year(year: Int) = RecapRef(RecapKind.Year, year, null)

        /** Местная полночь дня, мс Unix. */
        fun startOf(day: LocalDate, zone: ZoneId): Long = day.atStartOfDay(zone).toInstant().toEpochMilli()
    }
}

/** Период, за который есть прослушивания. */
data class RecapPeriod(val ref: RecapRef, val totalMs: Long)

data class RecapPeriods(
    /** Новые сверху. */
    val months: List<RecapPeriod> = emptyList(),
    val years: List<RecapPeriod> = emptyList(),
) {
    val isEmpty: Boolean get() = months.isEmpty() && years.isEmpty()
}

data class RecapNewArtist(
    val artist: ArtistStat,
    /** Местная полночь дня первого прослушивания, мс Unix. */
    val firstPlayed: Long,
)

data class RecapDay(
    /** Местная полночь дня, мс Unix. */
    val date: Long,
    val ms: Long,
    val plays: Int,
)

data class RecapRepeat(
    val track: TrackStat,
    /** Сколько раз за день. */
    val count: Int,
    /** Местная полночь дня, мс Unix. */
    val date: Long,
)

data class RecapServiceShare(
    val service: ServiceID,
    val ms: Long,
    /** Целые проценты, в сумме ровно 100. */
    val pct: Int,
)

data class Recap(
    val ref: RecapRef,
    val totalMs: Long = 0,
    val plays: Int = 0,
    val tracks: Int = 0,
    val artists: Int = 0,
    /** Дней, когда слушал. */
    val activeDays: Int = 0,
    /** К прошлому такому же периоду, % (null — сравнивать не с чем). */
    val deltaPct: Int? = null,
    val topTracks: List<TrackStat> = emptyList(),
    val topArtists: List<ArtistStat> = emptyList(),
    val newArtist: RecapNewArtist? = null,
    /** Время по часам суток (24 значения, мс). */
    val hours: List<Long> = List(HOURS) { 0L },
    val peakHour: Int? = null,
    val longestDay: RecapDay? = null,
    val repeatTrack: RecapRepeat? = null,
    val services: List<RecapServiceShare> = emptyList(),
) {
    companion object {
        const val HOURS = 24
    }
}

/** Карточка итогов; без данных карточки нет. [id] — вид карточки, как `kind` на ПК (имя картинки, ключ листания). */
sealed interface RecapCard {
    val id: String

    data object Intro : RecapCard {
        override val id = "intro"
    }

    data class Minutes(val minutes: Int, val delta: Int?, val days: Int, val plays: Int) : RecapCard {
        override val id = "minutes"
    }

    data class Tracks(val list: List<TrackStat>) : RecapCard {
        override val id = "tracks"
    }

    data class Artists(val list: List<ArtistStat>) : RecapCard {
        override val id = "artists"
    }

    data class NewArtist(val artist: ArtistStat, val firstPlayed: Long) : RecapCard {
        override val id = "new_artist"
    }

    data class Hour(val hour: Int, val hours: List<Long>) : RecapCard {
        override val id = "hour"
    }

    data class Day(val date: Long, val minutes: Int, val plays: Int) : RecapCard {
        override val id = "day"
    }

    data class OnRepeat(val track: TrackStat, val count: Int, val date: Long) : RecapCard {
        override val id = "repeat"
    }

    data class Services(val list: List<RecapServiceShare>) : RecapCard {
        override val id = "services"
    }
}
