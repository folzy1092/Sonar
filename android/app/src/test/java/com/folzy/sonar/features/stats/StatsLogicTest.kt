package com.folzy.sonar.features.stats

import com.folzy.sonar.core.history.StatsBucket
import com.folzy.sonar.core.history.StatsPeriod
import com.folzy.sonar.core.stats.RecapPeriod
import com.folzy.sonar.core.stats.RecapPeriods
import com.folzy.sonar.core.stats.RecapRef
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlin.test.assertEquals
import org.junit.Test

class StatsLogicTest {
    private val utc: ZoneId = ZoneOffset.UTC

    private fun day(date: LocalDate, ms: Int = 0) =
        StatsBucket(date.atStartOfDay(utc).toInstant().toEpochMilli(), StatsBucket.Unit.Day, ms.toLong())

    private fun month(year: Int, month: Int) =
        StatsBucket(LocalDate.of(year, month, 1).atStartOfDay(utc).toInstant().toEpochMilli(), StatsBucket.Unit.Month, 0)

    private val same: (String) -> String = { it }

    @Test
    fun `period is read from its setting and falls back to month`() {
        assertEquals(StatsPeriod.Week, StatsLogic.periodOf("week"))
        assertEquals(StatsPeriod.All, StatsLogic.periodOf("all"))
        assertEquals(StatsPeriod.Month, StatsLogic.periodOf(null))
        assertEquals(StatsPeriod.Month, StatsLogic.periodOf(""))
        assertEquals(StatsPeriod.Month, StatsLogic.periodOf("day"))
        StatsPeriod.entries.forEach { assertEquals(it, StatsLogic.periodOf(StatsLogic.raw(it))) }
        assertEquals(listOf("week", "month", "year", "all"), StatsPeriod.entries.map(StatsLogic::raw))
    }

    @Test
    fun `duration is shown in hours when there is a whole hour and in rounded minutes otherwise`() {
        assertEquals("1 час", StatsLogic.durationText(3_600_000))
        assertEquals("2 часа", StatsLogic.durationText(2 * 3_600_000L + 59 * 60_000))
        assertEquals("5 часов", StatsLogic.durationText(5 * 3_600_000L))
        assertEquals("1 минута", StatsLogic.durationText(60_000))
        assertEquals("2 минуты", StatsLogic.durationText(90_000))
        assertEquals("0 минут", StatsLogic.durationText(0))
        assertEquals("59 минут", StatsLogic.durationText(59 * 60_000L + 20_000))
    }

    @Test
    fun `bar fraction is share of the tallest bar and never leaves 0 to 1`() {
        assertEquals(0.5f, StatsLogic.fraction(5, 10))
        assertEquals(1f, StatsLogic.fraction(10, 10))
        assertEquals(1f, StatsLogic.fraction(20, 10))
        assertEquals(0f, StatsLogic.fraction(0, 10))
        assertEquals(0f, StatsLogic.fraction(5, 0))
    }

    @Test
    fun `week axis shows the weekday names`() {
        val monday = LocalDate.of(2026, 11, 16)
        val week = (0 until 7).map { day(monday.plusDays(it.toLong())) }

        val labels = week.mapIndexed { i, b -> StatsLogic.axisLabel(b, i, week.size, utc, same) }

        assertEquals(listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс"), labels)
    }

    @Test
    fun `month axis shows the day number every fifth bar counting from the last`() {
        val last = LocalDate.of(2026, 11, 17)
        val days = (0 until 30).map { day(last.minusDays((29 - it).toLong())) }

        val labels = days.mapIndexed { i, b -> StatsLogic.axisLabel(b, i, days.size, utc, same) }

        assertEquals("17", labels[29])
        assertEquals("12", labels[24])
        assertEquals("", labels[28])
        assertEquals(6, labels.count { it.isNotEmpty() })
    }

    @Test
    fun `year axis shows every month and a long all-time axis every third`() {
        val year = (0 until 12).map { month(2026, it + 1) }
        val all = (0 until 24).map { month(2025 + it / 12, it % 12 + 1) }

        assertEquals(StatsLogic.MONTH_KEYS, year.mapIndexed { i, b -> StatsLogic.axisLabel(b, i, 12, utc, same) })
        val labels = all.mapIndexed { i, b -> StatsLogic.axisLabel(b, i, 24, utc, same) }
        assertEquals("дек", labels[23])
        assertEquals("сен", labels[20])
        assertEquals("", labels[22])
        assertEquals(8, labels.count { it.isNotEmpty() })
    }

    @Test
    fun `axis labels go through the translation`() {
        val label = StatsLogic.axisLabel(month(2026, 1), 0, 12, utc) { "<$it>" }

        assertEquals("<янв>", label)
    }

    @Test
    fun `chosen bar is titled with a day or a month in the language`() {
        val locale = Locale.forLanguageTag("ru")

        assertEquals("5 декабря", StatsLogic.bucketTitle(day(LocalDate.of(2026, 12, 5)), utc, locale))
        assertEquals("декабрь 2026", StatsLogic.bucketTitle(month(2026, 12), utc, locale))
        assertEquals("5 December", StatsLogic.bucketTitle(day(LocalDate.of(2026, 12, 5)), utc, Locale.ENGLISH))
    }

    @Test
    fun `recap chips list years first then at most twelve fresh months`() {
        val months = (1..14).map { RecapPeriod(RecapRef.month(2026 - (it - 1) / 12, 13 - ((it - 1) % 12 + 1)), 1) }
        val years = listOf(RecapPeriod(RecapRef.year(2026), 1), RecapPeriod(RecapRef.year(2025), 1))

        val chips = StatsLogic.recapChips(RecapPeriods(months, years))

        assertEquals(2 + StatsLogic.MAX_RECAP_MONTHS, chips.size)
        assertEquals(listOf(RecapRef.year(2026), RecapRef.year(2025)), chips.take(2))
        assertEquals(months.first().ref, chips[2])
        assertEquals(months[11].ref, chips.last())
        assertEquals(emptyList(), StatsLogic.recapChips(RecapPeriods()))
    }

    @Test
    fun `delta label carries the sign for growth only`() {
        assertEquals("+5% к прошлому периоду", StatsLogic.deltaLabel(5, "к прошлому периоду"))
        assertEquals("-12% x", StatsLogic.deltaLabel(-12, "x"))
        assertEquals("0% x", StatsLogic.deltaLabel(0, "x"))
    }

    @Test
    fun `counts run only while system animations are on`() {
        assertEquals(true, StatsLogic.animatesCounts(1f))
        assertEquals(true, StatsLogic.animatesCounts(0.5f))
        assertEquals(false, StatsLogic.animatesCounts(0f))
    }
}
