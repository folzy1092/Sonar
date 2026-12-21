package com.folzy.sonar.core.community

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class CommunityEqTest {
    private val a = CommunityEqOwner("https://a.example/api", "one", 1)
    private val b = CommunityEqOwner("https://a.example/api", "two", 2)
    private val anotherServer = a.copy(server = "https://b.example/api")
    private val flat = List(12) { 0.0 }
    private fun copy(digit: Char, gains: List<Double> = flat) =
        CommunityEqSnapshot(digit.toString().repeat(32), "Night", gains)

    @Test fun unicodeNameIsNormalizedAndMeasuredInCodePoints() {
        assertEquals("Café", CommunityEqRules.name(" \u0085Cafe\u0301\u00A0 "))
        val emoji = "🎛"
        assertEquals(emoji.repeat(24), CommunityEqRules.name(emoji.repeat(24)))
        assertNull(CommunityEqRules.name(emoji.repeat(25)))
        for (invalid in listOf("", " \t ", "a\nq", "a\u202Eq", "a\u2066q", "a\u2028z", "a\uD800z")) {
            assertNull("invalid name was accepted", CommunityEqRules.name(invalid))
        }
    }

    @Test fun publishRejectsOutOfRangeNonFiniteAndWrongBandCount() {
        assertNotNull(CommunityEqPublish.create("A", listOf(-12.0, 12.0) + List(10) { 0.0 }))
        for (bad in listOf(-12.0001, 12.0001, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertNull(CommunityEqPublish.create("A", listOf(bad) + List(11) { 0.0 }))
        }
        assertNull(CommunityEqPublish.create("A", List(11) { 0.0 }))
        assertNull(CommunityEqPublish.create("A", List(13) { 0.0 }))
    }

    @Test fun publishIsOnlyNameAndGainsAndDoesNotMutateDraft() {
        val editable = flat.toMutableList()
        val publish = CommunityEqPublish.create("  A  ", editable)!!
        editable[1] = 9.0
        assertEquals("A", publish.name)
        assertEquals(flat, publish.gains)
        val wire = Json.encodeToString(publish)
        assertTrue(wire.startsWith("{\"name\":\"A\",\"gains\":"))
        assertFalse(wire.contains("id"))
    }

    @Test fun savesByIdNotNameAndKeepsFirstCopyOnRestart() {
        val disk = mutableMapOf("audio.eq_presets" to "my private settings")
        fun shelf() = CommunityEqShelf({ disk[it] }, { key, value -> disk[key] = value })
        val first = copy('a')
        val next = copy('b', flat.map { 3.0 })
        val initial = shelf()
        assertTrue(initial.add(a, first))
        assertTrue(initial.add(a, next))
        assertFalse(initial.add(a, first.copy(gains = next.gains)))
        assertEquals(2L, initial.revision.value)
        assertEquals(listOf(next, first), shelf().list(a.copy(generation = 9)))
        assertEquals("my private settings", disk["audio.eq_presets"])
    }

    @Test fun separatesUsersAndServersAndLeavesPreexistingCopyIntact() {
        val disk = mutableMapOf<String, String>()
        val shelf = CommunityEqShelf({ disk[it] }, { key, value -> disk[key] = value })
        assertTrue(shelf.add(a, copy('a')))
        assertEquals(emptyList<CommunityEqSnapshot>(), shelf.list(b))
        assertEquals(emptyList<CommunityEqSnapshot>(), shelf.list(anotherServer))
        assertTrue(shelf.add(b, copy('b')))
        assertEquals(listOf(copy('a')), shelf.list(a.copy(generation = 3)))
        assertEquals(listOf(copy('b')), shelf.list(b))
    }

    @Test fun corruptStoredInputAndInvalidIdsCannotReachTheEditor() {
        val shelf = CommunityEqShelf({ "not JSON" }, { _, _ -> error("invalid payload tried to write") })
        assertTrue(shelf.list(a).isEmpty())
        assertFalse(shelf.add(a, copy('z')))
        assertFalse(shelf.add(a, copy('a', List(12) { 23.0 })))
        assertFalse(shelf.add(a, copy('a').copy(name = " Bad ")))
    }

    @Test fun readsWireAndKeepsCursorOpaque() {
        val id = "a".repeat(32)
        val json = """{"items":[{"id":"$id","name":"Night","gains":${Json.encodeToString(flat)},"version":1,"author_display_name":"Alpha","is_mine":true,"created_at":58}],"next_before":"opaque.+%/"}"""
        val page = Json.decodeFromString<CommunityEqPage>(json)
        val item = page.items.single()
        assertEquals("opaque.+%/", page.nextBefore)
        assertEquals("Alpha", item.author)
        assertTrue(item.mine)
        assertEquals(58L, item.createdAt)
        assertEquals(copy('a'), item.snapshot())
        assertNull(item.copy(version = 2).snapshot())
    }
}
