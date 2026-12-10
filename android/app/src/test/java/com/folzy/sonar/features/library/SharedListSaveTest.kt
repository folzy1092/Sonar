package com.folzy.sonar.features.library

import com.folzy.sonar.core.share.SharedItem
import com.folzy.sonar.core.share.SharedSnapshot
import com.folzy.sonar.core.storage.PlaylistStore
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import org.junit.After
import org.junit.Before
import org.junit.Test

/** «В мои плейлисты» для плейлиста по ссылке (`SaveToMine.save` iPhone): что создаётся и что будет при втором нажатии. */
class SharedListSaveTest {
    private lateinit var dir: File
    private val direct = Executor { it.run() }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("shared-list-save").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun store() = PlaylistStore(File(dir, "collections.json"), writer = direct)

    private fun snapshot(name: String = "Ночь", count: Int = 3) = SharedSnapshot(
        kind = "playlist",
        name = name,
        tracks = (1..count).map { SharedItem("sc:$it", "T$it", "A$it", durationMs = 1000 * it) },
    )

    @Test
    fun `first save makes a copy with the link as source and all tracks`() {
        val store = store()
        val saved = assertIs<SharedSaved.Created>(SharedListSave.save(store, snapshot(), "Ab3xY9z", "копия"))
        val created = store.playlist(saved.id)!!
        assertEquals("Ночь (копия)", created.name)
        assertEquals("Ночь (копия)", saved.name)
        assertEquals("sonar:p/Ab3xY9z", created.sourceRef)
        assertEquals(listOf("sc:1", "sc:2", "sc:3"), created.tracks.map { it.ref })
        assertEquals(listOf(1000, 2000, 3000), created.tracks.map { it.durationMs })
    }

    @Test
    fun `saving the same link again does not make a second copy`() {
        val store = store()
        val first = assertIs<SharedSaved.Created>(SharedListSave.save(store, snapshot(), "Ab3xY9z", "копия"))
        val second = assertIs<SharedSaved.Already>(SharedListSave.save(store, snapshot(), "Ab3xY9z", "копия"))
        assertEquals(first.id, second.id)
        assertEquals(1, store.playlists.value.size)
    }

    @Test
    fun `another link with the same name gets a numbered copy`() {
        val store = store()
        SharedListSave.save(store, snapshot(), "Ab3xY9z", "копия")
        val other = assertIs<SharedSaved.Created>(SharedListSave.save(store, snapshot(), "Cd4zW8y", "копия"))
        assertEquals("Ночь (копия 2)", other.name)
        assertEquals("sonar:p/Cd4zW8y", store.playlist(other.id)!!.sourceRef)
    }

    @Test
    fun `extra copy has no source so the first copy still answers for the link`() {
        val store = store()
        val first = assertIs<SharedSaved.Created>(SharedListSave.save(store, snapshot(), "Ab3xY9z", "копия"))
        val extra = SharedListSave.extraCopy(store, snapshot(), "копия")!!
        assertEquals("Ночь (копия 2)", extra.name)
        assertNull(store.playlist(extra.id)!!.sourceRef)
        assertEquals(3, store.playlist(extra.id)!!.tracks.size)
        assertEquals(first.id, assertIs<SharedSaved.Already>(SharedListSave.save(store, snapshot(), "Ab3xY9z", "копия")).id)
    }

    @Test
    fun `nothing to save makes no playlist`() {
        val store = store()
        assertNull(SharedListSave.save(store, snapshot(count = 0), "Ab3xY9z", "копия"))
        assertNull(SharedListSave.extraCopy(store, snapshot(count = 0), "копия"))
        assertEquals(0, store.playlists.value.size)
    }
}
