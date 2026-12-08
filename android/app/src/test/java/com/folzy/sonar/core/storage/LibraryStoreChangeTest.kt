package com.folzy.sonar.core.storage

import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.sync.MemoryLibrary
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import org.junit.Test

// `LibraryStore.onChange` (хук синка A4): своя правка зовёт, пришедшее с другого устройства и пустые правки — нет.

class LibraryStoreChangeTest {
    private var calls = 0
    private val store = LibraryStore(MemoryLibrary(), writeDispatcher = Dispatchers.Unconfined, clock = { 1_000L })
        .also { it.onChange = { calls++ } }

    private fun track(id: Int) = Track(ref = "sc:$id", title = "T$id", artist = "A$id")

    @Test
    fun everyOwnEditNotifiesOnce() {
        store.toggleLike(track(1))
        store.toggleLike(track(2))
        store.moveLiked(setOf(1), 0)
        store.toggleDislike(track(1))
        store.rememberSound("""{"rate":1.5}""", "sc:1")
        store.rememberSource(ServiceID.Ym, "sc:1")
        store.rememberMoods(listOf("chill"), "sc:1")
        store.removeLiked(setOf("sc:2"))

        assertEquals(8, calls)
    }

    @Test
    fun editsThatChangeNothingStaySilent() {
        store.rememberSound(null, "sc:1")
        store.rememberMoods(emptyList(), "sc:1")
        store.moveLiked(emptySet(), 0)

        assertEquals(0, calls)
    }

    @Test
    fun appliedFromAnotherDeviceDoesNotNotify() {
        store.applySynced(liked = listOf(track(1)), disliked = setOf("sc:9"), sounds = mapOf("sc:1" to """{"rate":2}"""))

        assertEquals(0, calls)
        assertEquals(listOf("sc:1"), store.liked.value.map { it.ref })
    }

    @Test
    fun ownEditAfterAppliedStillNotifies() {
        store.applySynced(liked = listOf(track(1)))
        store.toggleLike(track(2))

        assertEquals(1, calls)
    }

    @Test
    fun noHandlerIsFine() {
        store.onChange = null

        store.toggleLike(track(1))

        assertEquals(1, store.liked.value.size)
    }

    @Test
    fun applySyncedTransformRunsUnderTheStoreLock() {
        var uiWasBlocked = false
        val ui = Thread { store.toggleLike(track(2)) }

        store.applySynced { s ->
            ui.start()
            ui.join(200) // замок хранилища у нас — правка из интерфейса ждёт
            uiWasBlocked = ui.isAlive
            s.copy(liked = listOf(track(1)))
        }
        ui.join()

        assertTrue(uiWasBlocked)
        assertEquals(setOf("sc:1", "sc:2"), store.liked.value.mapTo(HashSet()) { it.ref })
        assertEquals(1, calls, "уведомила только правка из интерфейса, не приём")
    }

    @Test
    fun applySyncedTransformKeepsDatesOfSurvivorsAndCleansMoods() {
        store.toggleLike(track(1))
        store.toggleLike(track(2))

        store.applySynced { s ->
            s.copy(
                liked = listOf(track(2)),
                likedAt = s.likedAt + ("sc:7" to 5L),
                moods = mapOf("sc:2" to listOf("sleep", "bogus")),
            )
        }

        assertEquals(mapOf("sc:2" to 1_000L), store.likedAt.value)
        assertEquals(mapOf("sc:2" to listOf("sleep")), store.moods.value)
    }
}
