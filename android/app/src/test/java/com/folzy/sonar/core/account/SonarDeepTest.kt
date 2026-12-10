package com.folzy.sonar.core.account

import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** Sonar Deep на Android: цены как на ПК (`lib/subscription.ts`) и iPhone (`SonarDeepTests.swift`), ссылка на оплату, статус аккаунта. */
class SonarDeepTest {
    private fun price(plan: String, period: String): Int =
        SonarDeep.price(SonarDeep.plan(plan)!!, SonarDeep.periods.first { it.id == period })

    @Test
    fun monthIsFullPrice() {
        assertEquals(listOf(150, 285, 425, 570), SonarDeep.plans.map { SonarDeep.price(it, SonarDeep.periods[0]) })
    }

    @Test
    fun longerPeriodsGetDiscountRoundedDownToFiveRubles() {
        assertEquals(listOf(405, 765, 1350), listOf("3m", "6m", "12m").map { price("ping", it) })
        assertEquals(listOf(765, 1450, 2565), listOf("3m", "6m", "12m").map { price("echo", it) })
        assertEquals(listOf(1145, 2165, 3825), listOf("3m", "6m", "12m").map { price("pod", it) })
        assertEquals(listOf(1535, 2905, 5130), listOf("3m", "6m", "12m").map { price("fleet", it) })
    }

    @Test
    fun savedPercentFollowsTheFinalPrice() {
        val ping = SonarDeep.plan("ping")!!
        assertEquals(listOf(0, 10, 15, 25), SonarDeep.periods.map { SonarDeep.savedPercent(ping, it) })
    }

    @Test
    fun rubleFormatGroupsThousands() {
        assertEquals("150 ₽".replace(" ", " "), SonarDeep.rub(150))
        assertEquals("1 799 ₽", SonarDeep.rub(1799))
        assertEquals("5 130 ₽", SonarDeep.rub(5130))
    }

    @Test
    fun payUrlCarriesPlanPeriodAndUsername() {
        assertEquals("https://try-sonar.ru/pay?plan=echo&period=6m&u=folzy", SonarDeep.payUrl("echo", "6m", "@folzy "))
        assertEquals("https://try-sonar.ru/pay?plan=ping&period=1m", SonarDeep.payUrl("ping", "1m", null))
        assertEquals("https://try-sonar.ru/pay?plan=ping&period=1m", SonarDeep.payUrl("ping", "1m", "  "))
    }

    @Test
    fun seatsNoteTellsWhoGetsDeep() {
        assertEquals("Deep только для тебя", SonarDeep.seatsNote(1))
        assertTrue(SonarDeep.seatsNote(2).contains("одного друга"))
        assertTrue(SonarDeep.seatsNote(3).contains("двух друзей"))
        assertTrue(SonarDeep.seatsNote(4).contains("трёх друзей"))
        assertTrue(SonarDeep.seatsNote(6).contains("5"))
    }

    @Test
    fun periodLabelIsYearOrMonths() {
        assertEquals("1 год", SonarDeep.periodLabel(12))
        assertEquals("1 месяц", SonarDeep.periodLabel(1))
        assertEquals("3 месяца", SonarDeep.periodLabel(3))
        assertEquals("6 месяцев", SonarDeep.periodLabel(6))
    }

    @Test
    fun everyPlanHasPriceAndNameAndPerksAreNotEmpty() {
        assertEquals(listOf("ping", "echo", "pod", "fleet"), SonarDeep.plans.map { it.id })
        assertEquals(listOf(1, 2, 3, 4), SonarDeep.plans.map { it.seats })
        assertEquals(16, SonarDeep.perks.size)
        assertEquals(SonarDeep.perks.size, SonarDeep.perks.toSet().size)
        assertNull(SonarDeep.plan("nope"))
    }

    @Test
    fun ownerNickIsDevAlways() {
        for (nick in listOf("folzy", "Folzy", "@FOLZY ")) {
            val sub = SonarDeep.subscriptionOf(nick, null)
            assertEquals(SonarDeep.Tier.Dev, sub.tier, nick)
            assertTrue(sub.deep && sub.unlimited)
            assertNull(sub.until)
        }
    }

    @Test
    fun noServerSubscriptionIsFree() {
        val sub = SonarDeep.subscriptionOf("friend", null)
        assertEquals(SonarDeep.Tier.Free, sub.tier)
        assertFalse(sub.deep)
        assertEquals(SonarDeep.Tier.Free, SonarDeep.mine(null).tier)
    }

    @Test
    fun serverDeepIsDeepWithPlanSeatAndEnd() {
        val server = ServerSubscription(deep = true, plan = "pod", until = 2_000_000L, via = "seat", limits = true)
        val sub = SonarDeep.subscriptionOf("friend", server, now = 1_000_000L)
        assertEquals(SonarDeep.Tier.Deep, sub.tier)
        assertEquals("pod", sub.plan)
        assertEquals(2_000_000L, sub.until)
        assertTrue(sub.seat && sub.enforced)
    }

    @Test
    fun expiredServerDeepDoesNotCount() {
        val server = ServerSubscription(deep = true, plan = "ping", until = 1_000L, via = "own")
        assertEquals(SonarDeep.Tier.Free, SonarDeep.subscriptionOf("friend", server, now = 2_000L).tier)
        assertEquals(SonarDeep.Tier.Free, SonarDeep.subscriptionOf("friend", ServerSubscription(deep = false), now = 0L).tier)
    }

    @Test
    fun dateTextIsLongDate() {
        val text = SonarDeep.dateText(1_796_428_800_000L, Locale.forLanguageTag("ru"))
        assertTrue(text.contains("2026"), text)
        assertNotNull(text)
    }
}
