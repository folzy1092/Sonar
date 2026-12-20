package com.folzy.sonar.core.stats

import com.folzy.sonar.core.history.ArtistStat
import com.folzy.sonar.core.history.PlayRow
import com.folzy.sonar.core.history.StatsEngine
import com.folzy.sonar.core.history.TrackStat
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

// Подсчёт итогов — порт `RecapEngine` из `ios/Sonar/Core/Stats/Recap.swift`: минуты, топ-5 треков и артистов, новый артист,
// любимый час, самый длинный день, трек на повторе, доли сервисов; какие карточки показать и когда звать на Главной.
// **Менять в обоих местах: iOS и Android (и ПК).** Чистые функции — `now` и часовой пояс приходят параметрами.

object RecapEngine {
    /** Сколько позиций в топах карточек. */
    const val TOP_N = 5

    /** Кандидатов в топ треков с запасом: трека без сохранённых данных нет в карточке. */
    const val TOP_CANDIDATES = 10

    /** «Трек на повторе» — не меньше стольких прослушиваний за один день. */
    const val MIN_REPEAT = 3

    /** На Главной зовём, только если за период наслушано хотя бы столько. */
    const val MIN_INVITE_MS = 30 * 60_000L

    /** Первые дни месяца, когда на Главной приглашение на итоги прошлого месяца. */
    const val INVITE_DAYS = 7

    /** Сколько последних итогов помнит `stats.recap_seen`. */
    const val MAX_SEEN = 24

    /** Ключ настройки `stats.recap_seen` (docs/SETTINGS.md). */
    const val SEEN_KEY = "stats.recap_seen"

    private const val DECEMBER = 12
    private const val MS_PER_MINUTE = 60_000.0
    private const val PART_HOURS = 6
    private const val DAY_HOURS = 24
    private const val SEEN_SEPARATOR = ','

    data class TrackTotal(val ref: String, val plays: Int, val ms: Long)

    data class ArtistTotal(val name: String, val ms: Long, val plays: Int)

    private data class PlayTotal(var ms: Long = 0L, var plays: Int = 0)

    private data class RepeatKey(val ref: String, val day: LocalDate)

    private data class RepeatTotal(var count: Int = 0, var ms: Long = 0L)

    // ---- Подсчёт ----

    /** Итоги периода по журналу. [tracks] — сохранённые треки (название, обложка, артисты). */
    fun compute(
        rows: List<PlayRow>,
        tracks: Map<String, Track>,
        ref: RecapRef,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Recap {
        val span = ref.interval(zone) ?: return Recap(ref)
        val inPeriod = rows.filter { it.at in span }.sortedBy { it.at }
        val totalMs = inPeriod.sumOf { it.ms.toLong() }
        val prev = ref.previous.interval(zone)?.let { p -> rows.filter { it.at in p }.sumOf { it.ms.toLong() } } ?: 0L
        val deltaPct = if (prev > 0) StatsEngine.roundHalfAway((totalMs - prev).toDouble() / prev * 100) else null

        val hours = LongArray(Recap.HOURS)
        for (row in inPeriod) hours[localTime(row.at, zone).hour] += row.ms
        val trackList = trackTotals(inPeriod)
        val artistList = artistTotals(inPeriod)
        val faces = StatsEngine.artistFaces(tracks)
        val face = { a: ArtistTotal ->
            val f = faces[a.name.lowercase()]
            ArtistStat(a.name, f?.ref, f?.avatarUrl, a.ms, a.plays)
        }
        val hourList = hours.toList()

        return Recap(
            ref = ref,
            totalMs = totalMs,
            plays = inPeriod.size,
            tracks = trackList.size,
            artists = artistList.size,
            activeDays = inPeriod.mapTo(HashSet()) { localTime(it.at, zone).toLocalDate() }.size,
            deltaPct = deltaPct,
            topTracks = trackList.take(TOP_CANDIDATES)
                .mapNotNull { item -> tracks[item.ref]?.let { TrackStat(it, item.plays, item.ms) } }
                .take(TOP_N),
            topArtists = artistList.take(TOP_N).map(face),
            newArtist = newArtist(inPeriod, artistList, rows, span.start, zone)?.let { RecapNewArtist(face(it.first), it.second) },
            hours = hourList,
            peakHour = peakHour(hourList),
            longestDay = longestDay(inPeriod, zone),
            repeatTrack = repeatTrack(inPeriod, tracks, zone),
            services = serviceShares(inPeriod),
        )
    }

    /** Треки периода по числу прослушиваний (при равенстве — по времени, потом по ref). */
    fun trackTotals(rows: List<PlayRow>): List<TrackTotal> {
        val by = HashMap<String, PlayTotal>()
        for (row in rows) {
            val e = by.getOrPut(row.ref) { PlayTotal() }
            e.plays += 1
            e.ms += row.ms
        }
        return by.map { (ref, e) -> TrackTotal(ref, e.plays, e.ms) }
            .sortedWith(compareByDescending<TrackTotal> { it.plays }.thenByDescending { it.ms }.thenBy { it.ref })
    }

    /** Артисты периода по времени; без учёта регистра, имя — как в первой записи. Пустые имена не считаем. */
    fun artistTotals(rows: List<PlayRow>): List<ArtistTotal> {
        val by = LinkedHashMap<String, ArtistTotal>()
        for (row in rows) {
            if (row.artist.trim().isEmpty()) continue
            val key = row.artist.lowercase()
            val e = by[key] ?: ArtistTotal(row.artist, 0, 0)
            by[key] = ArtistTotal(e.name, e.ms + row.ms, e.plays + 1)
        }
        return by.values.sortedWith(compareByDescending<ArtistTotal> { it.ms }.thenByDescending { it.plays }.thenBy { it.name })
    }

    /** Любимый час — больше всего времени (при равенстве — более ранний); тишина — null. */
    fun peakHour(hours: List<Long>): Int? {
        val max = hours.maxOrNull() ?: return null
        return if (max > 0) hours.indexOf(max) else null
    }

    /** Самый длинный день по времени (при равенстве — более ранний). */
    fun longestDay(rows: List<PlayRow>, zone: ZoneId): RecapDay? {
        val by = HashMap<LocalDate, PlayTotal>()
        for (row in rows) {
            val e = by.getOrPut(localTime(row.at, zone).toLocalDate()) { PlayTotal() }
            e.ms += row.ms
            e.plays += 1
        }
        val best = by.entries.filter { it.value.ms > 0 }
            .maxWithOrNull(compareBy<Map.Entry<LocalDate, PlayTotal>> { it.value.ms }.thenByDescending { it.key }) ?: return null
        return RecapDay(RecapRef.startOf(best.key, zone), best.value.ms, best.value.plays)
    }

    /**
     * Трек на повторе: больше всего прослушиваний за один день (не меньше [MIN_REPEAT]), лучший из тех, что сохранены.
     * При равенстве — больше времени, раньше день, меньше ref.
     */
    fun repeatTrack(rows: List<PlayRow>, tracks: Map<String, Track>, zone: ZoneId): RecapRepeat? {
        val by = HashMap<RepeatKey, RepeatTotal>()
        for (row in rows) {
            val e = by.getOrPut(RepeatKey(row.ref, localTime(row.at, zone).toLocalDate())) { RepeatTotal() }
            e.count += 1
            e.ms += row.ms
        }
        val best = by.entries.filter { it.value.count >= MIN_REPEAT }.sortedWith(
            compareByDescending<Map.Entry<RepeatKey, RepeatTotal>> { it.value.count }
                .thenByDescending { it.value.ms }
                .thenBy { it.key.day }
                .thenBy { it.key.ref },
        )
        for (item in best) {
            val track = tracks[item.key.ref] ?: continue
            return RecapRepeat(
                TrackStat(track, item.value.count, item.value.ms),
                item.value.count,
                RecapRef.startOf(item.key.day, zone),
            )
        }
        return null
    }

    /**
     * Новый артист: больше всего времени среди тех, кого до периода не слушал. Без истории до периода — null (иначе
     * «новыми» были бы все). Второе в паре — местная полночь дня первого прослушивания.
     */
    fun newArtist(
        inPeriod: List<PlayRow>,
        artists: List<ArtistTotal>,
        rows: List<PlayRow>,
        before: Long,
        zone: ZoneId,
    ): Pair<ArtistTotal, Long>? {
        val known = rows.asSequence().filter { it.at < before }.mapTo(HashSet()) { it.artist.lowercase() }
        if (known.isEmpty()) return null
        val found = artists.firstOrNull { it.name.lowercase() !in known } ?: return null
        val key = found.name.lowercase()
        val first = inPeriod.firstOrNull { it.artist.lowercase() == key } ?: return null
        return found to RecapRef.startOf(localTime(first.at, zone).toLocalDate(), zone)
    }

    /** Доли сервисов по времени — id из реестра; ref без сервиса не считаем. */
    fun serviceShares(rows: List<PlayRow>): List<RecapServiceShare> {
        val by = HashMap<ServiceID, Long>()
        for (row in rows) {
            val id = ServiceRegistry.serviceOf(row.ref) ?: continue
            by[id] = (by[id] ?: 0L) + row.ms
        }
        val list = by.entries.filter { it.value > 0 }
            .sortedWith(compareByDescending<Map.Entry<ServiceID, Long>> { it.value }.thenBy { it.key.raw })
        val pct = percents(list.map { it.value })
        return list.zip(pct).map { (e, p) -> RecapServiceShare(e.key, e.value, p) }
    }

    /** Проценты методом наибольшего остатка: целые, в сумме ровно 100. */
    fun percents(values: List<Long>): List<Int> {
        val total = values.sum()
        if (total <= 0) return values.map { 0 }
        val out = values.map { (it * 100L / total).toInt() }.toMutableList()
        var rest = 100 - out.sum()
        val order = values.indices.sortedWith { a, b ->
            val ra = values[a] * 100L % total
            val rb = values[b] * 100L % total
            if (ra != rb) rb.compareTo(ra) else a.compareTo(b)
        }
        for (i in order) {
            if (rest <= 0) break
            out[i] += 1
            rest -= 1
        }
        return out
    }

    // ---- Периоды и приглашение ----

    /** Месяцы и годы, за которые есть прослушивания (новые сверху), — для «Итогов» в Статистике и Главной. */
    fun periods(rows: List<PlayRow>, now: Long, zone: ZoneId = ZoneId.systemDefault()): RecapPeriods {
        val months = HashMap<RecapRef, Long>()
        val years = HashMap<Int, Long>()
        for (row in rows) {
            if (row.at > now) continue
            val day = localTime(row.at, zone)
            val ref = RecapRef.month(day.year, day.monthValue)
            months[ref] = (months[ref] ?: 0L) + row.ms
            years[day.year] = (years[day.year] ?: 0L) + row.ms
        }
        return RecapPeriods(
            months = months.map { RecapPeriod(it.key, it.value) }
                .sortedWith(compareByDescending<RecapPeriod> { it.ref.year }.thenByDescending { it.ref.month ?: 0 }),
            years = years.map { RecapPeriod(RecapRef.year(it.key), it.value) }.sortedByDescending { it.ref.year },
        )
    }

    /** Открытые или скрытые итоги из `stats.recap_seen`: id через запятую, старые первыми (как ПК `seenIds`). */
    fun seenIds(raw: String?): List<String> =
        (raw ?: "").split(SEEN_SEPARATOR).map { it.trim() }.filter { it.isNotEmpty() }

    /** Новое значение `stats.recap_seen` с [id] в конце: без повторов, не больше [MAX_SEEN] последних. */
    fun markSeen(raw: String?, id: String): String =
        (seenIds(raw).filter { it != id } + id).takeLast(MAX_SEEN).joinToString(SEEN_SEPARATOR.toString())

    /**
     * Кандидаты на Главной по порядку: весь декабрь — итоги года (в первые дни — ещё и ноябрь); первые [INVITE_DAYS] дней
     * месяца — прошлый месяц, в начале января — сначала прошлый год.
     */
    fun inviteCandidates(year: Int, month: Int, day: Int): List<RecapRef> {
        val early = day <= INVITE_DAYS
        if (month == DECEMBER) {
            return if (early) listOf(RecapRef.year(year), RecapRef.month(year, month - 1)) else listOf(RecapRef.year(year))
        }
        if (!early) return emptyList()
        return if (month == 1) listOf(RecapRef.year(year - 1), RecapRef.month(year - 1, DECEMBER)) else listOf(RecapRef.month(year, month - 1))
    }

    /**
     * Какие итоги звать на Главной: первый кандидат, которого ещё не открывали и не скрывали и за который наслушано хотя бы
     * [MIN_INVITE_MS]; иначе null. [seen] — значение `stats.recap_seen`.
     */
    fun invite(now: Long, periods: RecapPeriods, seen: String?, zone: ZoneId = ZoneId.systemDefault()): RecapRef? {
        val today = localTime(now, zone)
        val done = seenIds(seen).toSet()
        return inviteCandidates(today.year, today.monthValue, today.dayOfMonth).firstOrNull { ref ->
            if (ref.id in done) return@firstOrNull false
            val list = if (ref.kind == RecapKind.Year) periods.years else periods.months
            val period = list.firstOrNull { it.ref == ref } ?: return@firstOrNull false
            period.totalMs >= MIN_INVITE_MS
        }
    }

    // ---- Карточки ----

    /** Карточки по порядку; без данных карточки нет. Совсем пусто — пустой список. */
    fun cards(r: Recap): List<RecapCard> {
        if (r.totalMs <= 0) return emptyList()
        val minutes = { ms: Long -> StatsEngine.roundHalfAway(ms / MS_PER_MINUTE) }
        return listOfNotNull(
            RecapCard.Intro,
            RecapCard.Minutes(minutes(r.totalMs), r.deltaPct, r.activeDays, r.plays),
            if (r.topTracks.isEmpty()) null else RecapCard.Tracks(r.topTracks),
            if (r.topArtists.isEmpty()) null else RecapCard.Artists(r.topArtists),
            r.newArtist?.let { RecapCard.NewArtist(it.artist, it.firstPlayed) },
            r.peakHour?.let { RecapCard.Hour(it, r.hours) },
            r.longestDay?.let { RecapCard.Day(it.date, minutes(it.ms), it.plays) },
            r.repeatTrack?.let { RecapCard.OnRepeat(it.track, it.count, it.date) },
            if (r.services.isEmpty()) null else RecapCard.Services(r.services),
        )
    }

    /** Обложка, от которой берутся цвета итогов: первый трек топа, иначе трек на повторе. */
    fun coverUrl(r: Recap): String? =
        r.topTracks.firstNotNullOfOrNull { it.track.coverUrl } ?: r.repeatTrack?.track?.track?.coverUrl

    /** Часть суток по часу: 0 — ночь (0–5), 1 — утро (6–11), 2 — день (12–17), 3 — вечер (18–23). */
    fun partOfDay(hour: Int): Int = ((hour % DAY_HOURS) + DAY_HOURS) % DAY_HOURS / PART_HOURS

    private fun localTime(at: Long, zone: ZoneId) = Instant.ofEpochMilli(at).atZone(zone)
}
