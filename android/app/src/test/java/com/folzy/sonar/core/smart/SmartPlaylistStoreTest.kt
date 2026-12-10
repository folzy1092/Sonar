package com.folzy.sonar.core.smart

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.PlaylistStore
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Те же случаи, что `SmartStoreTests` в `ios/SonarTests/SmartRulesTests.swift`, плюс сырой JSON правил новой версии. */
class SmartPlaylistStoreTest {
    private lateinit var dir: File
    private lateinit var file: File
    private var clock = 1_000L
    private val direct = Executor { it.run() }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("smart-store").toFile()
        file = File(dir, "sub/smart.json")
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun store() = SmartPlaylistStore(file, direct) { clock }

    private fun track(n: Int) = Track(ref = "sc:$n", title = "T$n", artist = "A$n")

    @Test
    fun createUpdateDeleteAndPersist() {
        val store = store()
        assertNull(store.create("  ", SmartRules.blank), "пустое имя")
        assertNull(store.create("X", SmartRules(source = SmartSource.Playlist(""))), "неверные правила")
        assertTrue(store.lists.value.isEmpty())

        val template = SmartTemplate.all[1].rules
        val id = assertNotNull(store.create(" Топ ", template))
        assertTrue(id.startsWith("sm_"))
        assertEquals("Топ", store.list(id)?.name)
        assertEquals(template, store.list(id)?.parsed)

        clock = 2_000
        assertTrue(store.update(id, "Новое", SmartRules.blank))
        assertFalse(store.update(id, "", SmartRules.blank))
        assertFalse(store.update("sm_nope", "A", SmartRules.blank))

        val again = store()
        assertEquals("Новое", again.list(id)?.name)
        assertEquals(1_000L, again.list(id)?.createdAt)
        assertEquals(2_000L, again.list(id)?.updatedAt)
        assertEquals(SmartRules.blank, again.list(id)?.parsed)

        again.delete(id)
        assertTrue(store().lists.value.isEmpty())
    }

    @Test
    fun newestOnTop() {
        val store = store()
        val first = assertNotNull(store.create("Первый", SmartRules.blank))
        val second = assertNotNull(store.create("Второй", SmartRules.blank))
        assertEquals(listOf(second, first), store.lists.value.map { it.id })
        assertEquals(listOf(second, first), store().lists.value.map { it.id }, "порядок сохраняется")
    }

    @Test
    fun fileUsesDbColumnNamesAndKeepsNewerRulesRaw() {
        val future = """{"v":2,"source":{"kind":"liked"},"extra":{"a":1}}"""
        file.parentFile.mkdirs()
        file.writeText("""[{"id":"sm_x","name":"Из будущего","rules":$future,"created_at":5,"updated_at":6}]""")

        val store = store()
        val def = assertNotNull(store.list("sm_x"))
        assertNull(def.parsed, "эта версия правил не понимает")
        assertEquals(Json.parseToJsonElement(future), def.rules, "сырой JSON не теряется")

        val id = assertNotNull(store.create("Новый", SmartRules.blank))
        val saved = Json.parseToJsonElement(file.readText()).toString()
        assertTrue("\"created_at\":5" in saved && "\"updated_at\":6" in saved, saved)
        assertTrue("\"extra\":{\"a\":1}" in saved, "правила новой версии дописаны как были: $saved")
        assertNotNull(store.list(id))
    }

    @Test
    fun brokenFileStartsEmpty() {
        file.parentFile.mkdirs()
        file.writeText("не json")
        assertTrue(store().lists.value.isEmpty())
    }

    @Test
    fun runnerUsesPlaylistCreation() {
        val playlists = PlaylistStore(File(dir, "collections.json"), now = { clock }, writer = direct)
        val pid = assertNotNull(playlists.create("Мой", listOf(track(1), track(2))))
        val created = playlists.playlists.value.first { it.id == pid }.createdAt
        val rules = SmartRules(source = SmartSource.Playlist(pid), sort = SmartSort(SmartSortBy.Title, desc = true))
        val def = SmartPlaylistDef("sm_1", "X", SmartRulesJson.encode(rules), 0, 0)
        val none = SmartHistory(emptyList())

        val list = SmartSources.candidates(rules.source, emptyList(), emptyMap(), playlists.playlists.value, emptyMap(), none)
        assertEquals(listOf(created, created), list?.map { it.addedAt })
        val outcome = SmartSources.run(def, emptyList(), emptyMap(), playlists.playlists.value, emptyMap(), none, created)
        assertEquals(listOf("sc:2", "sc:1"), outcome.tracks.map { it.ref })
    }

    @Test
    fun constructorDoesNotReadAndEditBeforeLoadKeepsDiskData() {
        val seed = store()
        seed.create("Старый", SmartRules.blank)
        val seeded = seed.lists.value.single().id

        val queue = ArrayDeque<Runnable>()
        val lazy = SmartPlaylistStore(file, { queue.addLast(it) }) { clock }
        assertFalse(lazy.ready.value)
        assertTrue(lazy.lists.value.isEmpty(), "конструктор файл не читает")

        val fresh = assertNotNull(lazy.create("Новый", SmartRules.blank), "правка до конца чтения")
        assertTrue(lazy.ready.value)
        assertEquals(setOf(seeded, fresh), lazy.lists.value.map { it.id }.toSet(), "данные с диска не потеряны")

        while (queue.isNotEmpty()) queue.removeFirst().run()
        assertEquals(setOf(seeded, fresh), SmartPlaylistStore(file, direct) { clock }.lists.value.map { it.id }.toSet())
    }
}
