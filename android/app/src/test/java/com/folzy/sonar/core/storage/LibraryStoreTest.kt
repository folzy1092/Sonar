package com.folzy.sonar.core.storage

import android.database.SQLException
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import org.junit.Test

class LibraryStoreTest {
    /** Память вместо `library.sqlite`: Robolectric в проекте нет, логика хранилища от SQLite не зависит. */
    private class MemoryPersistence(
        var stored: Loaded? = Loaded(Rows()),
        var saveOk: Boolean = true,
    ) : LibraryPersistence {
        var saves = 0

        override fun load(): Loaded? = stored

        override fun save(rows: Rows): Boolean {
            saves++
            if (saveOk) stored = Loaded(rows)
            return saveOk
        }
    }

    private class MemoryLegacy(var json: String?) : LegacyLikesSource {
        override fun read(): String? = json

        override fun clear() {
            json = null
        }
    }

    private class MemoryBackup(var rows: Rows? = null, var writeOk: Boolean = true) : LibraryBackup {
        var writes = 0

        override fun read(): Rows? = rows

        override fun write(rows: Rows): Boolean {
            writes++
            if (writeOk) this.rows = rows
            return writeOk
        }

        override fun delete() {
            rows = null
        }
    }

    private var time = 1_000L
    private val logs = mutableListOf<String>()

    private fun track(id: String, cover: String? = null, durationMs: Int = 0) =
        Track(ref = "sc:$id", title = "T$id", artist = "A$id", coverUrl = cover, durationMs = durationMs)

    private fun store(
        persistence: LibraryPersistence? = MemoryPersistence(),
        legacy: LegacyLikesSource? = null,
        backup: LibraryBackup? = null,
    ) = LibraryStore(
        persistence = persistence,
        legacy = legacy,
        backup = backup,
        writeDispatcher = Dispatchers.Unconfined,
        log = { logs += it },
        clock = { time },
    )

    private fun LibraryStore.refs(): List<String> = liked.value.map { it.ref }

    @Test
    fun freeLikesLimitIsIndependentOfRestoreAndKeepsExistingTracks() {
        val s = store()
        var refusals = 0
        s.likesFull = { refusals++ }
        val seed = (1..499).map { track(it.toString()) }
        assertEquals(499, s.addLikes(seed + seed))
        s.testingFree = { true }
        assertEquals(null, s.addLikes(listOf(track("a"), track("b"))))
        assertEquals(1, s.addLikes(listOf(track("a"), track("a"))))
        assertFalse(s.toggleLike(track("b")))
        assertEquals(2, refusals)
        val removed = s.removeLikedAt(listOf(PlaylistSpot(0, track("a"))))
        assertTrue(s.toggleLike(track("b")))
        assertEquals(1, s.restoreLiked(removed))
        assertFalse(s.toggleLike(track("c")))
        assertEquals(501, s.refs().size)
        assertFalse(s.toggleLike(track("a")))
        assertTrue(s.isLiked(track("b")))
        s.testingFree = { false }
        assertTrue(s.toggleLike(track("c")))
    }

    @Test
    fun newLikesGoOnTop() {
        val s = store()
        s.toggleLike(track("1"))
        s.toggleLike(track("2"))
        s.toggleLike(track("3"))

        assertEquals(listOf("sc:3", "sc:2", "sc:1"), s.refs())
        assertEquals(setOf("sc:1", "sc:2", "sc:3"), s.likedRefs.value)
    }

    @Test
    fun toggleTwiceReturnsToEmptyAndForgetsDate() {
        val s = store()
        val t = track("1")

        assertTrue(s.toggleLike(t))
        assertTrue(s.isLiked("sc:1"))
        assertEquals(1_000L, s.likedAt.value["sc:1"])
        assertFalse(s.toggleLike(t))

        assertFalse(s.isLiked(t))
        assertEquals(emptyList(), s.refs())
        assertNull(s.likedAt.value["sc:1"])
    }

    @Test
    fun removeLikedDropsSeveralAtOnce() {
        val s = store()
        listOf("1", "2", "3").forEach { s.toggleLike(track(it)) }

        s.removeLiked(setOf("sc:1", "sc:3"))

        assertEquals(listOf("sc:2"), s.refs())
        assertEquals(setOf("sc:2"), s.likedAt.value.keys)
    }

    @Test
    fun removeLikedAtKeepsOtherCopiesAndRestoreBringsSpotBack() {
        val a = track("a")
        val s = store()
        s.applySynced(liked = listOf(a, track("b"), a, track("c")))

        val removed = s.removeLikedAt(listOf(PlaylistSpot(2, a), PlaylistSpot(2, a), PlaylistSpot(1, a)))

        // место 1 занимает другой трек — пропущено, повтор места 2 — тоже
        assertEquals(listOf(PlaylistSpot(2, a)), removed)
        assertEquals(listOf("sc:a", "sc:b", "sc:c"), s.refs())
        assertTrue(s.isLiked("sc:a"))
        assertEquals(1, s.restoreLiked(removed))
        assertEquals(listOf("sc:a", "sc:b", "sc:a", "sc:c"), s.refs())
    }

    @Test
    fun restoreLikedBringsBackOldDateAndSkipsRelikedTrack() {
        val s = store()
        time = 100
        s.toggleLike(track("x"))
        time = 200
        s.toggleLike(track("y"))
        val removed = s.removeLikedAt(listOf(PlaylistSpot(1, track("x"))))
        assertNull(s.likedAt.value["sc:x"])

        time = 300
        assertEquals(1, s.restoreLiked(removed))
        assertEquals(listOf("sc:y", "sc:x"), s.refs())
        assertEquals(100L, s.likedAt.value["sc:x"])

        // тот же трек лайкнули заново после удаления — «Отменить» второй копии не делает
        val again = s.removeLikedAt(listOf(PlaylistSpot(1, track("x"))))
        s.toggleLike(track("x"))
        assertEquals(0, s.restoreLiked(again))
        assertEquals(listOf("sc:x", "sc:y"), s.refs())
    }

    @Test
    fun removeLikedAtWithNothingValidChangesNothing() {
        val s = store()
        s.toggleLike(track("1"))

        assertEquals(emptyList(), s.removeLikedAt(listOf(PlaylistSpot(5, track("1")))))
        assertEquals(listOf("sc:1"), s.refs())
    }

    @Test
    fun moveLikedFollowsListMoveRules() {
        val s = store()
        s.applySynced(liked = listOf("a", "b", "c", "d").map(::track))

        s.moveLiked(setOf(0), 3)
        assertEquals(listOf("sc:b", "sc:c", "sc:a", "sc:d"), s.refs())
        s.moveLiked(setOf(3), 0)
        assertEquals(listOf("sc:d", "sc:b", "sc:c", "sc:a"), s.refs())
        s.moveLiked(listOf(0, 1), 4)
        assertEquals(listOf("sc:c", "sc:a", "sc:d", "sc:b"), s.refs())
        // мимо списка и на то же место — ничего не меняется
        val before = s.liked.value
        s.moveLiked(setOf(9), 0)
        s.moveLiked(setOf(1), 1)
        assertEquals(before, s.liked.value)
    }

    @Test
    fun dislikeTogglesAndKeepsLike() {
        val s = store()
        val t = track("1")
        s.toggleLike(t)

        s.toggleDislike(t)
        assertTrue(s.isDisliked("sc:1"))
        assertTrue(s.isLiked("sc:1"))
        s.toggleDislike(t)
        assertFalse(s.isDisliked("sc:1"))
    }

    @Test
    fun sourceAndMoodsAreRememberedAndCleaned() {
        val s = store()

        s.rememberSource(ServiceID.Ym, "sc:1")
        assertEquals(ServiceID.Ym, s.source("sc:1"))
        s.rememberSource(ServiceID.Local, "sc:2")
        assertNull(s.source("sc:2"))
        s.rememberSource(null, "sc:1")
        assertNull(s.source("sc:1"))

        s.rememberMoods(listOf("night", "bogus", "run", "night"), "sc:1")
        assertEquals(listOf("run", "night"), s.moods("sc:1"))
        s.rememberMoods(listOf("bogus"), "sc:1")
        assertEquals(emptyList(), s.moods("sc:1"))
        assertTrue(s.moods.value.isEmpty())
    }

    @Test
    fun soundIsKeptAsRawJson() {
        val s = store()
        val json = """{"rate":0.8,"pitch":-2}"""

        s.rememberSound(json, "sc:1")
        assertEquals(json, s.sound("sc:1"))
        s.rememberSound(null, "sc:1")
        assertNull(s.sound("sc:1"))
    }

    @Test
    fun fillMetaFillsOnlyMissingCoverAndDurationOfLikedTracks() {
        val s = store()
        s.toggleLike(track("1"))
        s.toggleLike(track("2", cover = "old", durationMs = 5))

        s.fillMeta(
            listOf(
                Track(ref = "sc:1", title = "другое", artist = "другой", coverUrl = "new", durationMs = 7),
                Track(ref = "sc:2", title = "x", artist = "x", coverUrl = "new", durationMs = 9),
                Track(ref = "sc:3", title = "не лайкнут", artist = "x", coverUrl = "new", durationMs = 9),
            ),
        )

        val byRef = s.liked.value.associateBy { it.ref }
        assertEquals(Track(ref = "sc:1", title = "T1", artist = "A1", coverUrl = "new", durationMs = 7), byRef["sc:1"])
        assertEquals(Track(ref = "sc:2", title = "T2", artist = "A2", coverUrl = "old", durationMs = 5), byRef["sc:2"])
        assertEquals(2, byRef.size)
    }

    @Test
    fun applySyncedReplacesListsAndKeepsDatesOfSurvivors() {
        val s = store()
        time = 10
        s.toggleLike(track("1"))
        time = 20
        s.toggleLike(track("2"))

        s.applySynced(
            liked = listOf(track("3"), track("2")),
            disliked = setOf("sc:9"),
            sources = mapOf("sc:3" to ServiceID.Ym),
            moods = mapOf("sc:3" to listOf("sleep", "bogus"), "sc:4" to listOf("bogus")),
            likedAt = mapOf("sc:3" to 30L),
        )

        assertEquals(listOf("sc:3", "sc:2"), s.refs())
        assertEquals(mapOf("sc:2" to 20L, "sc:3" to 30L), s.likedAt.value)
        assertEquals(setOf("sc:9"), s.disliked.value)
        assertEquals(ServiceID.Ym, s.source("sc:3"))
        assertEquals(mapOf("sc:3" to listOf("sleep")), s.moods.value)

        // null — не трогать
        s.applySynced()
        assertEquals(listOf("sc:3", "sc:2"), s.refs())
        assertEquals(setOf("sc:9"), s.disliked.value)
    }

    @Test
    fun changesAreWrittenAsSnapshotAndReadBackByNextStore() {
        val db = MemoryPersistence()
        val s = store(db)
        s.toggleLike(track("1"))
        s.toggleLike(track("2"))
        s.toggleDislike(track("7"))
        s.rememberSound("""{"rate":1.2}""", "sc:1")
        s.rememberSource(ServiceID.Ym, "sc:2")
        s.rememberMoods(listOf("chill"), "sc:2")

        val next = store(db)

        assertEquals(listOf("sc:2", "sc:1"), next.refs())
        assertEquals(s.likedAt.value, next.likedAt.value)
        assertEquals(setOf("sc:7"), next.disliked.value)
        assertEquals("""{"rate":1.2}""", next.sound("sc:1"))
        assertEquals(ServiceID.Ym, next.source("sc:2"))
        assertEquals(listOf("chill"), next.moods("sc:2"))
        assertFalse(next.degraded)
        assertEquals(6, db.saves)
    }

    @Test
    fun noChangeDoesNotWrite() {
        val db = MemoryPersistence()
        val s = store(db)

        s.rememberSource(null, "sc:1")
        s.rememberSound(null, "sc:1")
        s.rememberMoods(emptyList(), "sc:1")
        s.removeLiked(emptySet())
        s.moveLiked(setOf(0), 0)

        assertEquals(0, db.saves)
    }

    @Test
    fun failedWriteIsLoggedNotThrown() {
        val db = MemoryPersistence(saveOk = false)
        val s = store(db)

        s.toggleLike(track("1"))

        assertTrue(s.isLiked("sc:1"))
        assertEquals(1, logs.size)
    }

    @Test
    fun withoutDatabaseLivesInMemory() {
        val s = store(persistence = null)

        s.toggleLike(track("1"))

        assertTrue(s.degraded)
        assertTrue(s.isLiked("sc:1"))
    }

    @Test
    fun unreadableDatabaseIsNeverOverwritten() {
        val unreadable = MemoryPersistence(stored = null)
        val a = store(unreadable)
        a.toggleLike(track("1"))

        assertTrue(a.degraded)
        assertEquals(0, unreadable.saves)
    }

    @Test
    fun rebuiltTracksAreResavedAndLikeSurvivesRestart() {
        val db = MemoryPersistence(stored = Loaded(Rows(liked = listOf(track("1"))), rebuilt = 1))

        val a = store(db)
        assertFalse(a.degraded)
        assertEquals(1, db.saves)
        assertEquals(0, db.stored?.rebuilt)
        a.toggleLike(track("2"))

        val b = store(db)
        assertFalse(b.degraded)
        assertEquals(listOf("sc:2", "sc:1"), b.refs())
    }

    @Test
    fun rebuiltDatabaseThatRefusesWriteIsDegradedAndKeepsLikeInBackup() {
        val db = MemoryPersistence(stored = Loaded(Rows(liked = listOf(track("1"))), rebuilt = 1), saveOk = false)
        val backup = MemoryBackup()

        val a = store(db, backup = backup)
        a.toggleLike(track("2"))

        assertTrue(a.degraded)
        assertEquals(listOf("sc:2", "sc:1"), a.refs())
        assertEquals(listOf("sc:2", "sc:1"), backup.rows?.liked?.map { it.ref })
    }

    @Test
    fun likeWithoutDatabaseGoesToBackupAndIsMergedOnNextStart() {
        val backup = MemoryBackup()
        val a = store(persistence = null, backup = backup)
        a.toggleLike(track("1"))
        a.toggleLike(track("2"))
        assertTrue(a.degraded)
        assertEquals(listOf("sc:2", "sc:1"), backup.rows?.liked?.map { it.ref })

        // база ожила, в ней своё: снимок только дописывает новое, потом удаляется
        val db = MemoryPersistence(stored = Loaded(Rows(liked = listOf(track("9")))))
        val b = store(db, backup = backup)

        assertFalse(b.degraded)
        assertEquals(listOf("sc:9", "sc:2", "sc:1"), b.refs())
        assertEquals(listOf("sc:9", "sc:2", "sc:1"), db.stored?.rows?.liked?.map { it.ref })
        assertNull(backup.rows)
    }

    @Test
    fun unreadableDatabaseWritesBackupInsteadOfDatabase() {
        val unreadable = MemoryPersistence(stored = null)
        val backup = MemoryBackup()

        store(unreadable, backup = backup).toggleLike(track("1"))

        assertEquals(0, unreadable.saves)
        assertEquals(listOf("sc:1"), backup.rows?.liked?.map { it.ref })
    }

    @Test
    fun backupThatCannotMergeIntoDatabaseStaysAndStoreIsDegraded() {
        val backup = MemoryBackup(Rows(liked = listOf(track("1"))))
        val db = MemoryPersistence(saveOk = false)

        val s = store(db, backup = backup)

        assertTrue(s.degraded)
        assertEquals(listOf("sc:1"), s.refs())
        assertEquals(listOf("sc:1"), backup.rows?.liked?.map { it.ref })
    }

    @Test
    fun saveThrowingSqlExceptionDoesNotCrashAndDegrades() {
        val throwing = object : LibraryPersistence {
            override fun load() = Loaded(Rows(liked = listOf(track("1"))))

            override fun save(rows: Rows): Boolean = throw SQLException("disk full")
        }

        // запись слияния при создании (есть снимок) бросает — приложение живо, медиатека в degraded
        val s = store(throwing, backup = MemoryBackup(Rows(liked = listOf(track("2")))))
        assertTrue(s.degraded)
        assertEquals(listOf("sc:1", "sc:2"), s.refs())

        // запись после создания тоже не роняет
        val healthy = store(throwing)
        healthy.toggleLike(track("3"))
        assertTrue(healthy.isLiked("sc:3"))
    }

    @Test
    fun loadThrowingSqlExceptionDegradesToBackup() {
        val throwing = object : LibraryPersistence {
            override fun load(): Loaded? = throw SQLException("corrupt")

            override fun save(rows: Rows): Boolean = true
        }
        val backup = MemoryBackup()

        val s = store(throwing, backup = backup)
        s.toggleLike(track("1"))

        assertTrue(s.degraded)
        assertEquals(listOf("sc:1"), backup.rows?.liked?.map { it.ref })
    }

    // --- переезд из SharedPreferences "likes"

    private val legacyJson = """
        [{"track":{"ref":"sc:2","title":"B","artist":"X","duration_ms":100},"at":200},
         {"track":{"ref":"sc:1","title":"A","artist":"X"},"at":100}]
    """.trimIndent()

    @Test
    fun parsesOldFormatInOrderWithDates() {
        val rows = assertNotNull(LegacyLikes.parse(legacyJson))

        assertEquals(listOf("sc:2", "sc:1"), rows.liked.map { it.ref })
        assertEquals(100, rows.liked[0].durationMs)
        assertEquals(mapOf("sc:2" to 200L, "sc:1" to 100L), rows.likedAt)
    }

    @Test
    fun missingEmptyOrBrokenOldFormatIsNotMigrated() {
        assertNull(LegacyLikes.parse(null))
        assertNull(LegacyLikes.parse("  "))
        assertNull(LegacyLikes.parse("{не json"))
        assertNull(LegacyLikes.parse("""[{"track":1}]"""))
        assertEquals(emptyList(), LegacyLikes.parse("[]")?.liked)
    }

    @Test
    fun migrationWritesToDatabaseThenClearsPrefs() {
        val db = MemoryPersistence()
        val legacy = MemoryLegacy(legacyJson)

        val s = store(db, legacy)

        assertEquals(listOf("sc:2", "sc:1"), s.refs())
        assertEquals(200L, s.likedAt.value["sc:2"])
        assertNull(legacy.json)
        assertEquals(listOf("sc:2", "sc:1"), db.stored?.rows?.liked?.map { it.ref })
        // второй запуск: переносить нечего, список на месте
        assertEquals(listOf("sc:2", "sc:1"), store(db, legacy).refs())
    }

    @Test
    fun migrationKeepsPrefsWhenDatabaseCannotTakeThem() {
        val failing = MemoryPersistence(saveOk = false)
        val a = MemoryLegacy(legacyJson)
        val withFailingWrite = store(failing, a)
        assertEquals(legacyJson, a.json)
        assertEquals(listOf("sc:2", "sc:1"), withFailingWrite.refs())

        val b = MemoryLegacy(legacyJson)
        assertEquals(listOf("sc:2", "sc:1"), store(persistence = null, legacy = b).refs())
        assertEquals(legacyJson, b.json)

        val c = MemoryLegacy(legacyJson)
        store(MemoryPersistence(stored = null), c)
        assertEquals(legacyJson, c.json)
    }

    @Test
    fun failedFirstMigrationWriteDoesNotResurrectUnlikedTrack() {
        val db = MemoryPersistence(saveOk = false)
        val prefs = MemoryLegacy(legacyJson)
        val backup = MemoryBackup()

        val a = store(db, prefs, backup)
        assertTrue(a.degraded)
        assertEquals(legacyJson, prefs.json)
        a.toggleLike(track("2"))

        // снимок лёг на диск и заменил prefs: снятый лайк назад не придёт
        assertNull(prefs.json)
        db.saveOk = true
        val b = store(db, prefs, backup)
        assertFalse(b.degraded)
        assertEquals(listOf("sc:1"), b.refs())
        assertEquals(listOf("sc:1"), db.stored?.rows?.liked?.map { it.ref })
    }

    @Test
    fun prefsStayWhileNeitherDatabaseNorBackupAcceptedWrite() {
        val db = MemoryPersistence(saveOk = false)
        val prefs = MemoryLegacy(legacyJson)
        val backup = MemoryBackup(writeOk = false)

        store(db, prefs, backup).toggleLike(track("2"))

        assertEquals(legacyJson, prefs.json)
    }

    @Test
    fun brokenOldFormatIsLeftAlone() {
        val legacy = MemoryLegacy("{не json")

        val s = store(legacy = legacy)

        assertEquals(emptyList(), s.refs())
        assertEquals("{не json", legacy.json)
    }

    @Test
    fun mergeKeepsDatabaseAndAppendsOnlyUnknownOldLikes() {
        val db = Rows(liked = listOf(track("1")), likedAt = mapOf("sc:1" to 5L), disliked = listOf("sc:8"))
        val old = Rows(
            liked = listOf(track("2"), track("1")),
            likedAt = mapOf("sc:1" to 1L, "sc:2" to 2L),
            disliked = listOf("sc:8", "sc:9"),
        )

        val merged = mergeRows(db, old)

        assertEquals(listOf("sc:1", "sc:2"), merged.liked.map { it.ref })
        assertEquals(mapOf("sc:1" to 5L, "sc:2" to 2L), merged.likedAt)
        assertEquals(listOf("sc:8", "sc:9"), merged.disliked)
    }
}
