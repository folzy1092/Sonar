package com.folzy.sonar.core.library

import com.folzy.sonar.core.library.PlaylistCompare.Group
import com.folzy.sonar.core.library.PlaylistCompare.Input
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.PlaylistStore
import java.nio.file.Files
import java.util.concurrent.Executor
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test

class PlaylistCompareTest {
    private fun input(vararg refs: String) = Input("Список", refs.map { Track(it, "Песня", "Автор") }, false)

    @Test
    fun versionsAndOccurrencesPersistInANewList() {
        val a = input("sc:1", "sc:2", "sc:1", "sc:3", "sc:3")
        val b = input("sc:2", "sp:1", "sc:1", "sp:1", "sc:1")
        val distinct = PlaylistCompare(a, b, false)
        assertEquals(listOf("sc:1", "sc:2"), distinct[Group.Common].map { it.ref })
        assertEquals(listOf("sc:3"), distinct[Group.First].map { it.ref })
        assertEquals(listOf("sp:1"), distinct[Group.Second].map { it.ref })
        assertEquals(listOf("sc:1", "sc:2", "sc:3", "sp:1"), distinct[Group.Both].map { it.ref })
        val all = PlaylistCompare(a, b, true)
        assertEquals(listOf("sc:1", "sc:2", "sc:1"), all[Group.Common].map { it.ref })
        assertEquals(a.tracks + b.tracks, all[Group.Both])
        val folder = Files.createTempDirectory("compare-lists").toFile()
        try {
            fun store() = PlaylistStore(folder.resolve("lists.json"), writer = Executor { it.run() })
            val source = store()
            val left = assertNotNull(source.createSetCopy("А", a.tracks))
            val right = assertNotNull(source.createSetCopy("Б", b.tracks))
            val third = assertNotNull(source.createSetCopy("В", all[Group.Both]))
            val reopened = store()
            assertEquals(a.tracks, reopened.playlist(left)?.tracks)
            assertEquals(b.tracks, reopened.playlist(right)?.tracks)
            assertEquals(a.tracks + b.tracks, reopened.playlist(third)?.tracks)
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun limitBeforeDedupeAndEmptyList() {
        val a = Input("А", List(500) { Track("sc:1", "Песня", "Автор") } + input("sc:2").tracks, true)
        val b = input("sc:2")
        val result = PlaylistCompare(a, b, false)
        assertEquals(1, result.excluded)
        assertTrue(result[Group.Common].isEmpty())
        assertEquals(b.tracks, result[Group.Second])
        assertTrue(PlaylistCompare(input(), input(), true)[Group.Both].isEmpty())
    }
}
