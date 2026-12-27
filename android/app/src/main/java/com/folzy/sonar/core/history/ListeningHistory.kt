package com.folzy.sonar.core.history

import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt

internal data class DayPlay(val ref: String, val start: Long, val end: Long, val overlapMs: Long, val estimated: Boolean, val index: Int)
internal data class DaySession(val start: Long, val end: Long, val ms: Long, val plays: List<DayPlay>)
internal data class Rediscovery(val ref: String, val previous: LocalDate, val day: LocalDate)
internal data class ListeningSample(
    val first: LocalDate, val last: LocalDate, val plays: Int, val newArtists: Int, val repeats: Int,
) {
    val uniquePercent: Int? get() = if (plays == 0) null else (100.0 * (plays - repeats) / plays).roundToInt()
}

internal data class ListeningReport(
    val month: Map<LocalDate, Long>, val sessions: List<DaySession>, val samples: List<ListeningSample>,
    val rediscoveries: List<Rediscovery>, val period: ListeningPeriod,
)

internal object ListeningHistory {
    private const val SESSION_GAP = 30 * 60_000L
    private const val RETURN_DAYS = 30L

    private data class Interval(val index: Int, val start: Long, val end: Long, val estimated: Boolean)

    private fun intervals(rows: List<PlayRow>, estimates: Boolean) = buildList {
        for ((index, row) in rows.withIndex()) {
            if (row.spans.isEmpty() && estimates && row.ms > 0 && row.at < Long.MAX_VALUE - row.ms) {
                add(Interval(index, row.at, row.at + row.ms, true))
            }
            for (span in row.spans) {
                if (span.end > span.start) add(Interval(index, span.start, span.end, false))
            }
        }
    }.sortedBy { it.start }

    /** Для сводки старого формата каждая запись остаётся одной строкой. Считаем общую часть на первом деке. */
    fun measuredRows(rows: List<PlayRow>): List<PlayRow> {
        if (rows.none { it.spans.isNotEmpty() }) return rows
        val durations = LongArray(rows.size)
        var covered = Long.MIN_VALUE
        for (span in intervals(rows, estimates = false)) {
            durations[span.index] += (span.end - maxOf(covered, span.start)).coerceAtLeast(0)
            covered = maxOf(covered, span.end)
        }
        return rows.mapIndexed { i, row ->
            if (row.spans.isEmpty()) row else row.copy(ms = durations[i].coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }
    }

    /** Выбранный местный день завершает правый период. Оба периода считаются календарными днями, включая смену DST. */
    fun report(
        rows: List<PlayRow>, zone: ZoneId, selected: LocalDate, days: Int, now: Long,
    ): ListeningReport {
        require(days == 7 || days == 30 || days == 90)
        fun start(day: LocalDate) = day.atStartOfDay(zone).toInstant().toEpochMilli()
        fun day(at: Long) = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
        val first = selected.minusDays(days - 1L)
        val month = YearMonth.from(selected)
        val calendar = (1..month.lengthOfMonth()).associate { month.atDay(it) to 0L }.toMutableMap()
        val lower = start(minOf(first, month.atDay(1)))
        val daily = linkedMapOf<LocalDate, Long>()
        val upper = minOf(now, start(month.plusMonths(1).atDay(1)))
        val sessions = mutableListOf<DaySession>()
        var plays = mutableListOf<DayPlay>()
        var until = Long.MIN_VALUE
        var total = 0L
        fun finish() {
            if (plays.isNotEmpty()) sessions += DaySession(plays.first().start, until, total, plays)
            plays = mutableListOf()
            total = 0L
        }
        // Делим по границам местных дней, затем сливаем пересечения. Вложенный отрезок не укорачивает сессию.
        var covered = Long.MIN_VALUE
        for (span in intervals(rows, estimates = true)) {
            var cursor = maxOf(span.start, lower)
            val end = minOf(span.end, upper)
            while (cursor < end) {
                val date = day(cursor)
                val stop = minOf(end, start(date.plusDays(1)))
                if (stop <= cursor) break
                val added = (stop - maxOf(covered, cursor)).coerceAtLeast(0)
                if (date in calendar) calendar[date] = calendar.getValue(date) + added
                if (date in first..selected && added > 0) daily[date] = daily.getOrDefault(date, 0L) + added
                covered = maxOf(covered, stop)
                if (date == selected) {
                    if (plays.isNotEmpty() && cursor - until >= SESSION_GAP) finish()
                    plays += DayPlay(rows[span.index].ref, cursor, stop, stop - cursor - added, span.estimated, span.index)
                    total += added
                    until = maxOf(until, stop)
                }
                cursor = stop
            }
        }
        finish()

        val entries = mutableListOf<ListeningEntry>()
        val previous = first.minusDays(days.toLong())
        val known = mutableSetOf<String>()
        val lastPlay = mutableMapOf<String, LocalDate>()
        val returns = mutableListOf<Rediscovery>()
        val unique = listOf(mutableSetOf<String>(), mutableSetOf())
        val counts = IntArray(2)
        val artists = IntArray(2)
        for (row in rows.sortedBy { it.spans.firstOrNull()?.start ?: it.at }) {
            val at = row.spans.firstOrNull()?.start ?: row.at
            if (row.ms <= 0 || at > now) continue
            val date = day(at)
            if (date > selected) break
            val artist = row.artist.trim().lowercase()
            val fresh = artist.isNotEmpty() && known.add(artist)
            val last = lastPlay.put(row.ref, date)
            if (date < previous) continue
            val period = if (date < first) 0 else 1
            if (period == 1) entries += ListeningEntry(date, at, row)
            if (period == 1 && last != null && ChronoUnit.DAYS.between(last, date) >= RETURN_DAYS) {
                returns += Rediscovery(row.ref, last, date)
            }
            counts[period]++
            unique[period] += row.ref
            if (fresh) artists[period]++
        }
        val samples = listOf(previous, first).mapIndexed { i, date ->
            ListeningSample(date, date.plusDays(days - 1L), counts[i], artists[i], counts[i] - unique[i].size)
        }
        return ListeningReport(
            calendar, sessions, samples, returns.asReversed().distinctBy { it.ref },
            ListeningPeriod(first, selected, zone, entries, daily),
        )
    }
}
