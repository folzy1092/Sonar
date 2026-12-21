package com.folzy.sonar.core.account

import java.io.File
import kotlin.test.assertEquals
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Test

class PlaylistAccessTest {
    @Serializable
    private data class Example(
        val tier: String,
        val size: Int,
        val playable: Int,
        val space: Int?,
        val remove: List<Int> = emptyList(),
        val promoted: List<Int>? = null,
    )

    @Serializable
    private data class Vectors(val version: Int, val cases: List<Example>)

    @Test fun sharedOrder() {
        val data = File(requireNotNull(System.getProperty("sonar.playlistVectors"))).readText()
        val vectors = Json.decodeFromString<Vectors>(data)
        assertEquals(1, vectors.version)
        for (v in vectors.cases) {
            val ids = (1..v.size).filterNot { it in v.remove }.map { it.toString() }
            val access = PlaylistAccess(ids, PlaylistAccess.Mode.valueOf(v.tier.uppercase()))
            assertEquals(v.space, access.space)
            assertEquals(v.playable, access.playable)
            val active = ids.filter(access::allows)
            assertEquals(ids.take(v.playable), active)
            v.promoted?.let { assertEquals(it, active.map(String::toInt).filter { n -> n > 500 }) }
        }
    }
}
