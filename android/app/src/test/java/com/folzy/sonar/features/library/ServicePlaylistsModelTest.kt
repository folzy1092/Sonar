package com.folzy.sonar.features.library

import com.folzy.sonar.core.importer.FakeImportBackend
import com.folzy.sonar.core.importer.ImportBackend
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServicePlaylist
import com.folzy.sonar.core.providers.PlaylistContents
import com.folzy.sonar.core.providers.ServicePlaylistSnapshot
import com.folzy.sonar.core.providers.readServicePlaylists
import java.net.UnknownHostException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** Список плейлистов сервисов: не чаще раза в 5 минут, сбой не оставляет вечной загрузки. */
@OptIn(ExperimentalCoroutinesApi::class)
class ServicePlaylistsModelTest {
    private val list = listOf(ServicePlaylist("scpl:1", "Дорога", "Ян", null, 3))

    @Test
    fun `loads once and marks the first load done`() = runTest {
        var calls = 0
        val model = ServicePlaylistsModel(this, { calls++; ServicePlaylistSnapshot(list) }, clock = { 0L })
        assertFalse(model.state.value.loadedOnce)
        model.reload("k")
        advanceUntilIdle()
        assertEquals(1, calls)
        assertEquals(list, model.state.value.playlists)
        assertTrue(model.state.value.loadedOnce)
        assertFalse(model.state.value.loading)
    }

    @Test
    fun `second reload within five minutes is skipped but a new account or force reads again`() = runTest {
        var calls = 0
        var now = 0L
        val model = ServicePlaylistsModel(this, { calls++; ServicePlaylistSnapshot(list) }, clock = { now })
        model.reload("k")
        advanceUntilIdle()
        now = 60_000
        model.reload("k")
        advanceUntilIdle()
        assertEquals(1, calls)
        model.reload("k2")
        advanceUntilIdle()
        assertEquals(2, calls)
        model.reload("k2", force = true)
        advanceUntilIdle()
        assertEquals(3, calls)
        now = 60_000 + 300_001
        model.reload("k2")
        advanceUntilIdle()
        assertEquals(4, calls)
    }

    @Test
    fun `first failure is visible and retries on the next show`() = runTest {
        var fail = true
        var calls = 0
        val model = ServicePlaylistsModel(this, {
            calls++
            if (fail) error("нет сети")
            ServicePlaylistSnapshot(list)
        }, clock = { 0L })
        model.reload("k")
        advanceUntilIdle()
        assertFalse(model.state.value.loading)
        assertTrue(model.state.value.loadedOnce)
        assertTrue(model.state.value.playlists.isEmpty())
        assertTrue(model.state.value.failed)
        assertTrue(LibraryServices.visible(true, true, emptyList(), failed = model.state.value.failed))
        fail = false
        model.reload("k")
        advanceUntilIdle()
        assertEquals(2, calls)
        assertFalse(model.state.value.failed)
        assertEquals(list, model.state.value.playlists)
        fail = true
        model.reload("k", force = true)
        advanceUntilIdle()
        assertTrue(model.state.value.failed)
        assertEquals(list, model.state.value.playlists)
    }

    @Test
    fun `successful empty does not pretend to be a failed read`() = runTest {
        val model = ServicePlaylistsModel(this, { ServicePlaylistSnapshot() })
        model.reload("me")
        advanceUntilIdle()
        assertTrue(model.state.value.loadedOnce)
        assertFalse(model.state.value.failed)
        assertFalse(LibraryServices.visible(true, true, emptyList(), failed = model.state.value.failed))
    }

    @Test
    fun `provider failures preserve only that provider's cached playlists and retry clears the error`() = runTest {
        val scLikes = ServicePlaylist("scpl:likes", "Likes", "", null)
        val ymOld = ServicePlaylist("ympl:x", "Old", "", null)
        val ymNew = ServicePlaylist("ympl:y", "New", "", null)
        var fail = false
        val model = ServicePlaylistsModel(this, {
            val sc = readServicePlaylists(ServiceID.Sc, scLikes) {
                if (fail) throw UnknownHostException()
                list
            }
            sc.copy(playlists = sc.playlists + if (fail) ymNew else ymOld)
        })
        model.reload("me")
        advanceUntilIdle()
        fail = true
        model.reload("me", force = true)
        advanceUntilIdle()
        assertEquals(setOf(ServiceID.Sc), model.state.value.providerErrors.keys)
        assertEquals(setOf(scLikes, ymNew, list.single()), model.state.value.playlists.toSet())
        fail = false
        model.reload("me", force = true)
        advanceUntilIdle()
        assertFalse(model.state.value.failed)
        assertEquals(listOf(scLikes, list.single(), ymOld), model.state.value.playlists)
    }

    @Test
    fun `old snapshot is not shown for another key and a new account failure does not restore it`() = runTest {
        var fail = false
        val model = ServicePlaylistsModel(this, {
            if (fail) throw UnknownHostException()
            ServicePlaylistSnapshot(list)
        })
        model.reload("old")
        advanceUntilIdle()
        fail = true
        assertTrue(model.state.value.forKey("new").playlists.isEmpty())
        model.reload("new")
        advanceUntilIdle()
        assertTrue(model.state.value.failed)
        assertTrue(model.state.value.playlists.isEmpty())
        assertNull(model.state.value.forKey("other").error)
    }

    @Test
    fun `reload for a new account during a load drops the old load and shows the new list`() = runTest {
        val oldList = listOf(ServicePlaylist("scpl:1", "Старый", "Ян", null, 1))
        val newList = listOf(ServicePlaylist("scpl:2", "Новый", "Ян", null, 1))
        var account = "old"
        val model = ServicePlaylistsModel(this, {
            // первый аккаунт отвечает медленно, второй — сразу
            if (account == "old") {
                delay(1_000)
                ServicePlaylistSnapshot(oldList)
            } else {
                ServicePlaylistSnapshot(newList)
            }
        }, clock = { 0L })
        model.reload("old")
        runCurrent()
        assertTrue(model.state.value.loading)

        account = "new"
        model.reload("new")
        advanceUntilIdle()

        assertEquals(newList, model.state.value.playlists)
        assertFalse(model.state.value.loading)
    }

    @Test
    fun `late failure from discarded account cannot replace successful current list`() = runTest {
        val oldResponse = CompletableDeferred<Unit>()
        var first = true
        val model = ServicePlaylistsModel(this, {
            if (first) {
                first = false
                withContext(NonCancellable) {
                    oldResponse.await()
                    throw UnknownHostException()
                }
            }
            ServicePlaylistSnapshot(list)
        })
        model.reload("old")
        runCurrent()
        model.reload("new")
        runCurrent()
        oldResponse.complete(Unit)
        advanceUntilIdle()
        assertEquals(list, model.state.value.playlists)
        assertEquals("new", model.state.value.key)
        assertFalse(model.state.value.failed)
    }

    @Test
    fun `reload with the same key during a load does not start a second load`() = runTest {
        var calls = 0
        val model = ServicePlaylistsModel(this, {
            calls++
            delay(1_000)
            ServicePlaylistSnapshot(list)
        }, clock = { 0L })
        model.reload("k")
        runCurrent()

        model.reload("k")
        model.reload("k", force = true)
        advanceUntilIdle()

        assertEquals(1, calls)
        assertEquals(list, model.state.value.playlists)
    }

    @Test
    fun `import session cancelled before the head asks for the link again`() = runTest {
        val backend: ImportBackend = object : ImportBackend by FakeImportBackend() {
            override suspend fun playlist(ref: String): PlaylistContents = awaitCancellation()
        }
        val session = ImportSession(backend, this)

        session.start("sppl:x")
        runCurrent()
        assertEquals("sppl:x", session.link.value)
        session.cancel()

        assertEquals("", session.link.value)
        assertEquals(ImportScreenState.Ask, ImportLogic.state(session.link.value, session.importer.progress.value))
    }
}
