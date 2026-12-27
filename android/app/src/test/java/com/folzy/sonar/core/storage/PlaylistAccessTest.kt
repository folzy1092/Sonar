package com.folzy.sonar.core.storage

import java.io.File
import kotlin.test.assertEquals
import org.junit.Test

class PlaylistAccessTest {
    @Test
    fun originalPositionsBeforeOfflineSearchAndShuffle() {
        fun ids(txt: String) = if (txt == "-") emptyList() else txt.split(",").map { "row-$it" }
        val cases = File("../../docs/fixtures/playlist-access.tsv").readLines().filterNot { it.startsWith("#") }
        check(cases.size >= 17)
        for (line in cases) {
            val fields = line.split("\t")
            val gone = ids(fields[2])
            val saved = (1..fields[1].toInt()).map { "row-$it" }.filterNot { it in gone }
            val limit = when (fields[0]) { "free" -> 500; "deep" -> 2000; else -> null }
            val access = PlaylistAccess(saved, limit)
            val visible = ids(fields[3]).map(saved::indexOf)
            assertEquals(ids(fields[4]), access.queue(visible).map(saved::get), line)
            assertEquals(fields[5].toInt(), saved.count(access::allows), line)
            assertEquals(fields[6].toIntOrNull(), access.remaining, line)
        }
    }
}
