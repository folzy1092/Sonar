package com.folzy.sonar.playback.wave

import java.io.File
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WaveDiscoveryTest {
    @Test
    fun sharedFixture() {
        val rows = File("../../docs/fixtures/wave-discovery.tsv").readLines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertTrue(rows.isNotEmpty())
        for (row in rows) {
            val (key, n, known, novel, count) = row.split(" ")
            val expectedNovel = row.substringAfterLast(" ").toInt()
            val knownCount = known.toInt()
            val ranked = (0 until knownCount + novel.toInt()).map { i ->
                WaveDiscovery.Choice(i.toString(), i.toString(), null, i < knownCount, false, i in 1..3)
            }
            val out = WaveDiscovery.fromSetting(key).order(ranked, n.toInt(), emptyMap(), emptySet(), 2, 4, 4)
            assertEquals(count.toInt(), out.size, row)
            assertEquals(expectedNovel, out.count { it >= knownCount }, row)
            assertEquals(out.toSet().size, out.size, row)
        }
    }

    @Test
    fun freshBeforeBackfillAndConstraints() {
        val ranked = listOf(
            WaveDiscovery.Choice("a", "A", null, false, true, false),
            WaveDiscovery.Choice("a", "A", null, false, true, false),
            WaveDiscovery.Choice("b", "B", null, true, true, false),
            WaveDiscovery.Choice("c", "A", null, false, true, false),
            WaveDiscovery.Choice("d", "D", null, false, false, false),
            WaveDiscovery.Choice("e", "E", null, false, true, false),
            WaveDiscovery.Choice("f", "F", null, false, false, false),
        )
        assertEquals(listOf(2, 0, 4, 3, 6), WaveDiscovery.High.order(ranked, 10, mapOf("E" to 4), setOf("A"), 2, 4, 4))
    }
}
