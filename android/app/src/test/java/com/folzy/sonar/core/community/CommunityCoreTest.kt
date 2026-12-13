package com.folzy.sonar.core.community

import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test

// Зеркало `CommunityCoreTests` (iPhone) и `community.test.ts` (ПК): правила менять во всех местах.
class CommunityCoreTest {
    private fun row(pos: Int, name: String, hours: Double = 1.0, extra: String = "") =
        """{"pos":$pos,"user":{"username":"$name","display_name":"${name.uppercase()}","avatar_url":"https://a/$name.png","deep":true$extra},"hours":$hours,"plays":7}"""

    @Test
    fun parsesListenersAndKeepsServerPositions() {
        val raw = """{"period":"month","scope":"friends","updated_at":1800000000000,"items":[${row(1, "ann", 12.5)},${row(2, "bob")}],"me":{"pos":9,"hours":0.4,"plays":3}}"""
        val l = assertNotNull(CommunityCore.parseListeners(raw))
        assertEquals(CommunityPeriod.Month, l.period)
        assertEquals(CommunityScope.Friends, l.scope)
        assertEquals(1_800_000_000_000L, l.updatedAt)
        assertEquals(listOf(1, 2), l.items.map { it.pos })
        assertEquals(ListenerUser("ann", "ANN", "https://a/ann.png", true), l.items[0].user)
        assertEquals(12.5, l.items[0].hours, 0.0)
        assertEquals(7, l.items[0].plays)
        assertEquals(ListenerMe(9, 0.4, 3), l.me)
    }

    @Test
    fun listenersFallbacksForGarbage() {
        val raw = """{"period":"year","scope":"x","items":[5,{"pos":1},{"user":{"username":""}},
            {"user":{"username":"ann","display_name":"","avatar_url":""},"hours":"3","plays":true},
            {"user":{"username":"bob"},"pos":"2","hours":1e300,"plays":1e300}]}"""
        val l = assertNotNull(CommunityCore.parseListeners(raw))
        assertEquals(CommunityPeriod.Week, l.period)
        assertEquals(CommunityScope.All, l.scope)
        assertNull(l.me)
        assertEquals(listOf("ann", "bob"), l.items.map { it.user.username })
        // имя пустое — ник; аватар пустой — нет; часы-строка и плей-булево — ноль; места нет — по порядку
        assertEquals(ListenerRow(1, ListenerUser("ann", "ann", null, false), 0.0, 0), l.items[0])
        assertEquals(2, l.items[1].pos)
        assertEquals(Int.MAX_VALUE, l.items[1].plays)
    }

    @Test
    fun notAnObjectIsNull() {
        assertNull(CommunityCore.parseListeners("[]"))
        assertNull(CommunityCore.parseListeners("не json"))
        assertEquals(emptyList(), CommunityCore.parsePlaylists("[]"))
    }

    @Test
    fun parsesPlaylistsSkippingCodeless() {
        val raw = """{"items":[
            {"code":"abc","kind":"album","title":"","owner":{"username":"ann","display_name":"Анна"},"track_count":12,"covers":["a","b","c","d","e",1],"opens":4,"saves":2},
            {"title":"без кода"},
            {"code":"xyz","kind":"playlist","title":"Мой","owner":{"username":null},"track_count":1,"covers":null}]}"""
        val cards = CommunityCore.parsePlaylists(raw)
        assertEquals(listOf("abc", "xyz"), cards.map { it.code })
        assertEquals(SharedPlaylistCard("abc", true, "abc", ListenerUser("ann", "Анна", null, false), 12, listOf("a", "b", "c", "d"), 4, 2), cards[0])
        assertEquals(false, cards[1].album)
        assertNull(cards[1].owner)
        assertEquals(emptyList(), cards[1].covers)
    }

    @Test
    fun ownFooterOnlyWhenIAmNotShown() {
        val l = CommunityCore.parseListeners("""{"items":[${row(1, "ann")},${row(2, "me")}],"me":{"pos":2,"hours":1,"plays":1}}""")!!
        assertNull(CommunityCore.ownFooter(l, "me", 10))
        assertNotNull(CommunityCore.ownFooter(l, "me", 1))
        assertNull(CommunityCore.ownFooter(l.copy(me = null), "me", 1))
    }

    @Test
    fun shareIsClampedAndSafeForZeroLeader() {
        assertEquals(0.5, CommunityCore.share(5.0, 10.0), 0.0)
        assertEquals(1.0, CommunityCore.share(50.0, 10.0), 0.0)
        assertEquals(0.0, CommunityCore.share(-1.0, 10.0), 0.0)
        assertEquals(0.0, CommunityCore.share(5.0, 0.0), 0.0)
    }

    @Test
    fun barWidthKeepsTwoRadiiAndStaysInside() {
        assertEquals(100.0, CommunityCore.barWidth(0.5, 200.0, 3.0), 0.0)
        assertEquals(3.0, CommunityCore.barWidth(0.0, 200.0, 3.0), 0.0)
        assertEquals(3.0, CommunityCore.barWidth(0.001, 200.0, 3.0), 0.0)
        assertEquals(200.0, CommunityCore.barWidth(1.0, 200.0, 3.0), 0.0)
        assertEquals(2.0, CommunityCore.barWidth(1.0, 2.0, 3.0), 0.0)
        assertEquals(0.0, CommunityCore.barWidth(0.5, -5.0, 3.0), 0.0)
    }

    @Test
    fun hoursLabelRules() {
        assertEquals("12.5", CommunityCore.hoursLabel(12.5, Locale.US))
        assertEquals("0", CommunityCore.hoursLabel(0.0, Locale.US))
        assertEquals("< 0.1", CommunityCore.hoursLabel(0.04, Locale.US))
        assertEquals("1,234", CommunityCore.hoursLabel(1234.4, Locale.US))
        assertEquals("100", CommunityCore.hoursLabel(100.0, Locale.US))
        assertEquals("12,5", CommunityCore.hoursLabel(12.5, Locale.GERMANY))
    }

    @Test
    fun enumsKeepTranslationKeysAndRawValues() {
        assertEquals(listOf("Неделя", "Месяц", "Всё время"), CommunityPeriod.entries.map { it.title })
        assertEquals(listOf("week", "month", "all"), CommunityPeriod.entries.map { it.raw })
        assertEquals(listOf("Друзья", "Весь Sonar"), CommunityScope.entries.map { it.title })
    }
}
