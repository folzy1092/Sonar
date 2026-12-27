package com.folzy.sonar.core.library

import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

class EditionsTest {
    private fun row(ref: String, title: String, artist: String = "Север") = Track(ref, title, artist)

    @Test fun repeatedRefIsOneRecordingButItsRowsRemainIntact() {
        val a = row("sc:1", "Поля 1")
        val rows = listOf(a, a.copy(), row("ym:1", "Поля 1 (Guest Remix)"), row("sp:1", "Поля 1 – Live 2024"),
            row("yt:1", "Поля 1 (Remastered 2000) [Radio Edit]"), row("sc:2", "Поля 2"), row("sc:3", "Поля 1", "Юг"))
        val before = rows.map { it.copy() }
        assertEquals(listOf("sc:1", "ym:1", "sp:1", "yt:1"), Editions.groups(rows, emptySet()).groups.single().items.map { it.ref })
        assertEquals(before, rows)
        assertEquals("Live Forever", Editions.title("Live Forever"))
        assertEquals("Вечер (часть 2)", Editions.title("Вечер (часть 2)"))
        assertEquals(1, Editions.groups(listOf(row("sc:8", "Ёлка"), row("sc:9", "елка (демо)")), emptySet()).groups.size)
    }

    @Test fun distinctPairCannotUniteThroughAThirdRecording() {
        val a = row("sc:1", "Берег")
        val b = row("ym:1", "Берег (Live)")
        val c = row("sp:2", "Берег (Acoustic)")
        val separate = setOf(Editions.pair(b.ref, a.ref), "invalid", "[]")
        for (rows in listOf(listOf(a,b,c), listOf(c,a,b), listOf(b,c,a))) {
            val result = Editions.groups(rows, separate)
            assertEquals(listOf(a to b), result.separated)
            assertTrue(result.groups.none { a in it.items && b in it.items })
            assertEquals(rows, Editions.groups(rows, emptySet()).groups.single().items)
        }
        assertTrue(Editions.groups(listOf(a,c), separate).separated.isEmpty())
    }
}
