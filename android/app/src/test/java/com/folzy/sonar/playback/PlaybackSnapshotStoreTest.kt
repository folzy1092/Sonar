package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

    private fun queue(account: String, seq: Long, pos: Int): PlaybackSnapshot {
        val a = Track(ref = "sc:1", title = "A", artist = "X", durationMs = 100_000)
        val b = a.copy(ref = "sc:2", title = "B")
        return requireNotNull(PlaybackSnapshot.build(
            account, seq, 50, listOf(a, b, b), listOf(1, 0, 2), pos, 8_100, true, RepeatMode.All, "list",
            origins = QueueOrigins(manual = setOf(2), automatic = setOf(1)),
        ))
    }

    @Test
    fun interruptedRotationKeepsTheLastCompleteRowAndIgnoresTheTemporaryOne() {
        val before = queue("a", 200, 1)
        assertTrue(store.save("a", before.seq, PlaybackSnapshot.encode(before)))
        val folder = dirOf("a")
        // Процесс оборвался между переименованиями cur → prev и временного файла → cur.
        File(folder, "cur.json.tmp").writeText(PlaybackSnapshot.encode(queue("a", 201, 2)))
        assertTrue(File(folder, "cur.json").renameTo(File(folder, "prev.json")))
        val again = PlaybackSnapshotStore(File(root, "player"))
        assertEquals(before, PlaybackSnapshot.pick(again.load("a"), "a").snapshot)
        assertNull(PlaybackSnapshot.pick(again.load("b"), "b").snapshot)
        assertFalse(again.save("a", 199, "stale"))
    }

    @Test
    fun interruptedGuestAdoptionIsOnlyResumedByItsDestination() {
        val guest = queue("local", 20, 2)
        assertTrue(store.save("local", guest.seq, PlaybackSnapshot.encode(guest)))
        // Процесс оборвался после переноса в папку слушателя и до замены account в теле.
        val target = dirOf("a")
        assertTrue(target.mkdirs())
        assertTrue(dirOf("local").renameTo(File(target, "from-local")))
        val again = PlaybackSnapshotStore(File(root, "player"))
        assertFalse(again.hasSnapshot("local"))
        assertFalse(again.hasSnapshot("b"))
        assertTrue(again.hasSnapshot("a"))
        val adopted = requireNotNull(PlaybackSnapshot.pick(again.load("a"), "a").snapshot)
        assertEquals(guest.copy(account = "a", seq = adopted.seq), adopted)
        assertTrue(adopted.seq > guest.seq)
        assertFalse(File(target, "from-local").exists())
        again.restored("a")
        assertEquals(adopted, PlaybackSnapshot.pick(again.load("a"), "a").snapshot)
    }

    @Test
    fun committedGuestAdoptionIsNotRotatedAgainAfterCrashDuringCleanup() {
        val old = queue("a", 500, 0)
        val guest = queue("local", 20, 2)
        val adopted = guest.copy(account = "a", seq = 501)
        assertTrue(store.save("a", old.seq, PlaybackSnapshot.encode(old)))
        assertTrue(store.save("a", adopted.seq, PlaybackSnapshot.encode(adopted)))
        assertTrue(store.save("local", guest.seq, PlaybackSnapshot.encode(guest)))
        // cur уже переименован. Процесс завершился до удаления гостевых ячеек.
        val staged = File(dirOf("a"), "from-local")
        assertTrue(dirOf("local").renameTo(staged))
        val again = PlaybackSnapshotStore(File(root, "player"))
        val load = again.load("a")
        assertEquals(adopted, PlaybackSnapshot.pick(load, "a").snapshot)
        assertEquals(old, PlaybackSnapshot.parse(load.prev, "a"))
        assertFalse(staged.exists())
        assertFalse(again.hasSnapshot("local"))
    }

    @Test
    fun pendingGuestFilesCannotReplaceNewerCommittedPersonalQueue() {
        val guest = queue("local", 20, 2)
        val recent = queue("a", 22, 1)
        assertTrue(store.save("local", guest.seq, PlaybackSnapshot.encode(guest)))
        assertTrue(store.save("a", recent.seq, PlaybackSnapshot.encode(recent)))
        val staged = File(dirOf("a"), "from-local")
        assertTrue(dirOf("local").renameTo(staged))
        File(staged, "target-seq").writeText("21")
        // При первом сохранении не удалось удалить остатки. Затем пользователь сменил строку.
        val again = PlaybackSnapshotStore(File(root, "player"))
        assertEquals(recent, PlaybackSnapshot.pick(again.load("a"), "a").snapshot)
        assertFalse(staged.exists())
    }

    @Test
    fun secondGuestQueueForSameDestinationCannotBeLeftForAnotherAccount() {
        val prior = queue("local", 10, 0)
        assertTrue(store.save("local", prior.seq, PlaybackSnapshot.encode(prior)))
        val dest = dirOf("a")
        assertTrue(dest.mkdirs())
        assertTrue(dirOf("local").renameTo(File(dest, "from-local")))
        val next = queue("local", 21, 2)
        assertTrue(store.save("local", next.seq, PlaybackSnapshot.encode(next)))
        val again = PlaybackSnapshotStore(File(root, "player"))
        again.adoptLocal("a")
        assertFalse(again.hasSnapshot("local"))
        val loaded = again.load("a")
        assertEquals(next.copy(account = "a", seq = 22), PlaybackSnapshot.pick(loaded, "a").snapshot)
        assertEquals(prior.copy(account = "a", seq = 11), PlaybackSnapshot.parse(loaded.prev, "a"))
        again.adoptLocal("b")
        assertFalse(again.hasSnapshot("b"))
    }

    @Test
    fun detachedSignOutAndAdoptionDoNotRunAfterTheNewQueueWrite() {
        val tasks = ArrayDeque<() -> Unit>()
        val poster = PlaybackCommands.poster
        val done = CountDownLatch(1)
        val old = queue("local", 10, 1)
        val current = queue("b", 500, 2)
        try {
            assertTrue(store.save("local", old.seq, PlaybackSnapshot.encode(old)))
            PlaybackCommands.poster = { tasks.addLast(it) }
            PlaybackCommands.adoptAccount { error("Первый вход уже устарел") }
            PlaybackCommands.forgetQueue { store.enqueue { store.clearAll() } }
            PlaybackCommands.adoptAccount { store.enqueue { store.adoptLocal("b") } }
            while (tasks.isNotEmpty()) tasks.removeFirst().invoke()
            store.enqueue {
                store.save("b", current.seq, PlaybackSnapshot.encode(current))
                done.countDown()
            }
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertFalse(store.hasSnapshot("local"))
            val loaded = store.load("b")
            assertNull(loaded.prev)
            assertEquals(current, PlaybackSnapshot.pick(loaded, "b").snapshot)
        } finally {
            PlaybackCommands.poster = poster
        }
    }

    @Test
    fun adoptionKeepsPriorPersonalSlotAcrossClockRollbackAndRejectsAnotherOwner() {
        val old = queue("a", 500, 0)
        val guest = queue("local", 10, 1)
        assertTrue(store.save("a", old.seq, PlaybackSnapshot.encode(old)))
        assertTrue(store.save("local", guest.seq, PlaybackSnapshot.encode(guest)))
        store.adoptLocal("a")
        val again = PlaybackSnapshotStore(File(root, "player"))
        val loaded = again.load("a")
        assertEquals(guest.copy(account = "a", seq = 501), PlaybackSnapshot.pick(loaded, "a").snapshot)
        assertEquals(old, PlaybackSnapshot.pick(again.load("a"), "a").snapshot)
        assertFalse(again.hasSnapshot("local"))
        assertNull(PlaybackSnapshot.pick(loaded, "b").snapshot)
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
