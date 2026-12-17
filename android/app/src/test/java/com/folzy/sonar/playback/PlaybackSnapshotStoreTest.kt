package com.folzy.sonar.playback

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test

// Файлы снимка очереди: две ячейки с суммой, атомарная запись, запоздалый номер, счётчик попыток, очистка.
class PlaybackSnapshotStoreTest {
    private lateinit var root: File
    private lateinit var store: PlaybackSnapshotStore
    private val errors = mutableListOf<String>()

    @Before
    fun setUp() {
        root = Files.createTempDirectory("snapshots").toFile()
        store = PlaybackSnapshotStore(File(root, "player")) { errors += it }
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun dirOf(account: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(account.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(File(root, "player"), hash)
    }

    @Test
    fun saveThenLoadReturnsCur() {
        assertTrue(store.save("a", 1, "one"))
        val load = store.load("a")
        assertEquals("one", load.cur)
        assertNull(load.prev)
        assertEquals(1L, load.curSeq)
        assertEquals(0, load.attempts)
    }

    @Test
    fun loadOfUnknownAccountIsEmptyAndLeavesNoFiles() {
        assertEquals(SnapshotLoad(null, null, null, 0), store.load("a"))
        assertFalse(File(root, "player").exists())
    }

    @Test
    fun accountsAreKeptInSeparateDirectoriesByHash() {
        store.save("a", 1, "a1")
        store.save("b", 1, "b1")
        assertTrue(File(dirOf("a"), "cur.json").isFile)
        assertEquals("b1", store.load("b").cur)
        assertEquals("a1", store.load("a").cur)
        assertFalse(File(root, "player").listFiles()!!.any { it.name == "a" || it.name == "b" }, "имя аккаунта в пути не светится")
    }

    @Test
    fun hasSnapshotSeesAnyCellOfThatAccountOnly() {
        assertFalse(store.hasSnapshot("a"))
        store.save("a", 1, "one")
        assertTrue(store.hasSnapshot("a"))
        assertFalse(store.hasSnapshot("b"))
        store.clear("a")
        assertFalse(store.hasSnapshot("a"))
    }

    @Test
    fun bodyWithNewlinesAndUnicodeSurvives() {
        val body = "{\"t\":\"строка\\nс переносом\"}\n\nхвост\n"
        store.save("a", 7, body)
        assertEquals(body, store.load("a").cur)
    }

    @Test
    fun lateSeqIsRejectedAndCurStays() {
        assertTrue(store.save("a", 5, "five"))
        assertFalse(store.save("a", 5, "same"))
        assertFalse(store.save("a", 3, "old"))
        val load = store.load("a")
        assertEquals("five", load.cur)
        assertNull(load.prev)
        assertEquals(5L, load.curSeq)
        assertEquals(5L, store.currentSeq("a"))
    }

    @Test
    fun secondSaveMovesCurToPrev() {
        store.save("a", 1, "one")
        store.save("a", 2, "two")
        store.save("a", 3, "three")
        val load = store.load("a")
        assertEquals("three", load.cur)
        assertEquals("two", load.prev)
        assertEquals(3L, load.curSeq)
    }

    @Test
    fun corruptedCurIsNullAndPrevIsGiven() {
        store.save("a", 1, "one")
        store.save("a", 2, "two")
        val cur = File(dirOf("a"), "cur.json")
        cur.writeText(cur.readText().replace("two", "tw0"))
        val load = store.load("a")
        assertNull(load.cur)
        assertNull(load.curSeq)
        assertEquals("one", load.prev)
        assertTrue(errors.any { it.contains("сумма") })
    }

    @Test
    fun truncatedAndGarbageCellsAreNull() {
        store.save("a", 1, "one")
        store.save("a", 2, "two")
        File(dirOf("a"), "cur.json").writeText("")
        File(dirOf("a"), "prev.json").writeText("garbage without breaks")
        val load = store.load("a")
        assertNull(load.cur)
        assertNull(load.prev)
    }

    @Test
    fun saveOverCorruptedCurKeepsValidPrev() {
        store.save("a", 1, "one")
        store.save("a", 2, "two")
        File(dirOf("a"), "cur.json").writeText("garbage")
        assertTrue(store.save("a", 3, "three"))
        val load = store.load("a")
        assertEquals("three", load.cur)
        assertEquals("one", load.prev, "битый cur в prev не затирает валидный")
    }

    @Test
    fun noTemporaryFilesLeftAfterSave() {
        store.save("a", 1, "one")
        store.save("a", 2, "two")
        store.load("a")
        assertTrue(dirOf("a").listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    @Test
    fun attemptsGrowOnEachLoadAndResetOnRestored() {
        store.save("a", 1, "one")
        assertEquals(listOf(0, 1, 2), (0..2).map { store.load("a").attempts })
        store.restored("a")
        assertEquals(0, store.load("a").attempts)
        assertEquals(1, store.load("a").attempts)
    }

    @Test
    fun attemptsAreKeptPerAccount() {
        store.save("a", 1, "a1")
        store.save("b", 1, "b1")
        store.load("a")
        store.load("a")
        assertEquals(2, store.load("a").attempts)
        assertEquals(0, store.load("b").attempts)
    }

    @Test
    fun attemptsSurviveRestartOfStore() {
        store.save("a", 1, "one")
        store.load("a")
        val again = PlaybackSnapshotStore(File(root, "player"))
        assertEquals(1, again.load("a").attempts)
        assertEquals("one", again.load("a").cur)
    }

    @Test
    fun clearByAccountDropsFilesAndCounter() {
        store.save("a", 1, "a1")
        store.save("b", 1, "b1")
        store.load("a")
        store.clear("a")
        assertEquals(SnapshotLoad(null, null, null, 0), store.load("a"), "счётчик попыток тоже стёрт")
        assertEquals("b1", store.load("b").cur)
        assertTrue(store.save("a", 1, "again"), "после очистки номер снова с единицы")
    }

    @Test
    fun clearAllDropsEveryAccount() {
        store.save("a", 1, "a1")
        store.save("b", 1, "b1")
        store.clearAll()
        assertEquals(SnapshotLoad(null, null, null, 0), store.load("a"))
        assertEquals(SnapshotLoad(null, null, null, 0), store.load("b"))
        store.clearAll()
        assertTrue(store.save("a", 1, "again"))
    }

    @Test
    fun oversizedBodyAndBadAccountAreRefused() {
        assertFalse(store.save("a", 1, "x".repeat(PlaybackSnapshotStore.MAX_BODY_BYTES + 1)))
        assertNull(store.load("a").cur)
        assertFailsWith<IllegalArgumentException> { store.save("", 1, "x") }
        assertFailsWith<IllegalArgumentException> { store.load("x".repeat(PlaybackSnapshotStore.MAX_ACCOUNT_LEN + 1)) }
    }

    @Test
    fun concurrentSavesKeepTheHighestSeq() {
        val threads = (1..8).map { t -> Thread { for (i in 1..25) store.save("a", (t * 100 + i).toLong(), "b-$t-$i") } }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        val load = store.load("a")
        assertEquals(825L, load.curSeq)
        assertEquals("b-8-25", load.cur)
    }
}
