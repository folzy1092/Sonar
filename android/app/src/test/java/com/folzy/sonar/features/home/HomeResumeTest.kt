package com.folzy.sonar.features.home

import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.AlbumPage
import com.folzy.sonar.core.storage.PlaylistSpot
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.playback.AlbumOrigin
import com.folzy.sonar.playback.PlaybackSnapshot
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.QueueLibrary
import com.folzy.sonar.playback.QueueOrigins
import com.folzy.sonar.playback.QueueRestore
import com.folzy.sonar.playback.RepeatMode
import com.folzy.sonar.playback.RestoreMode
import com.folzy.sonar.playback.queueOrigins
import java.io.File
import java.util.concurrent.Executor
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HomeResumeTest {
    @get:Rule val folder = TemporaryFolder()
    private var owner = 5L
    private var limited = false
    private val store by lazy {
        PlaylistStore(File(folder.root, "lists"), writer = Executor { it.run() }).also {
            it.ownerGeneration = { owner }
            it.limited = { limited }
        }
    }
    private val song = Track("sc:8", "Запись", "Исполнитель", durationMs = 100_000)
    private val songs = listOf(song, song, song.copy(ref = "sc:3"))
    private val id by lazy { store.createSetCopy("Лето", songs)!! }
    private val rows = listOf(1, 2, 0)
    private fun paused(origins: QueueOrigins = store.selection(store.playlist(id)!!, owner, false).queueOrigins(rows, rows)) =
        PlaybackState(current = song, queue = rows.map(songs::get), positionMs = 14_000, accountGeneration = 8,
            context = "Лето", timelineEpoch = 109, queueLayoutEpoch = 20, queueOrigins = origins)
    private fun target(state: PlaybackState, local: Boolean = true, offline: Boolean = false,
        hidden: Set<String> = emptySet(), removed: Set<String> = emptySet(), blocked: Boolean = false) =
        HomeResume.resolve(state, 8, blocked, QueueLibrary(store, offline) { local }, hidden, removed)

    @Test fun exactDuplicateSurvivesPriorDeletionButNotItsOwnDeletion() {
        val state = paused()
        assertEquals(1, target(state)?.row)
        assertEquals(0, target(state.copy(pos = 2))?.row)
        store.removeAt(listOf(PlaylistSpot(0, song)), id)
        assertEquals(0, target(state)?.row)
        assertNull(target(state.copy(pos = 2)))
        store.removeAt(listOf(PlaylistSpot(0, song)), id)
        assertNull(target(state))
    }

    @Test fun privatePauseCannotResurfaceAfterTurningModeOff() {
        val public = paused()
        val privacy = com.folzy.sonar.playback.privateListening
        try {
            privacy.set(true)
            val hidden = paused()
            assertNull(target(hidden))
            assertNull(target(public))
            privacy.set(false)
            assertNull(target(hidden))
            assertNull(target(public))
            assertNotNull(target(paused()))
        } finally {
            privacy.set(false)
        }
    }

    @Test fun quotaIsByOriginalOccurrenceEvenAfterShuffle() {
        val entries = List(501) { song }
        val list = store.createSetCopy("Длинный", entries)!!
        val source = store.selection(store.playlist(list)!!, owner, false)
        val state = paused(source.queueOrigins(listOf(500), listOf(500)))
        assertEquals(500, target(state)?.row)
        limited = true
        assertNull(target(state))
    }

    @Test fun unavailableAndProtectedSessionsNeverOfferResume() {
        val s = paused()
        assertNotNull(target(s, offline = true))
        assertNull(target(s, local = false, offline = true))
        assertNull(target(s, blocked = true))
        assertNull(target(s, hidden = setOf(id)))
        assertNull(target(s, removed = setOf(song.ref)))
        listOf(s.copy(isRecap = true), s.copy(isLoading = true), s.copy(context = "room:id"),
            s.copy(current = song.copy(available = false)), s.copy(isPlaying = true), s.copy(failedRef = song.ref),
            s.copy(fromSnapshot = true, positionMs = 0), s.copy(positionMs = 100_000), s.copy(pos = 1),
            s.copy(accountGeneration = 11), s.copy(queueOrigins = QueueOrigins())).forEach { assertNull(target(it)) }
        assertNotEquals(target(s), target(s.copy(timelineEpoch = 110)))
        assertNotEquals(target(s), target(s.copy(queueLayoutEpoch = 21)))
        owner++
        assertNull(target(s))
        val own = paused()
        store.setHidden(id, true)
        assertNull(target(own))
    }

    @Test fun playlistOccurrenceIsStableAcrossFreshLibraryAndQueueRestore() {
        val first = paused()
        val snapshot = PlaybackSnapshot.build("me", 8, 3, first.queue, listOf(2, 0, 1), 1, first.positionMs,
            true, RepeatMode.Off, "Лето", origins = first.queueOrigins)!!
        val raw = PlaybackSnapshot.encode(snapshot)
        val fresh = PlaylistStore(File(folder.root, "lists"), writer = Executor { it.run() })
        fresh.ownerGeneration = { owner + 3 }
        val restored = PlaybackSnapshot.parse(raw, "me")!!
        assertNull(PlaybackSnapshot.parse(raw, "other"))
        for (mode in listOf(RestoreMode.TRACK, RestoreMode.QUEUE)) {
            val result = QueueRestore.plan(restored, mode) { true }!!
            val state = first.copy(fromSnapshot = true, queue = result.order.map(result.tracks::get),
                pos = result.pos, queueOrigins = result.origins.inOrder(result.order))
            val candidate = HomeResume.resolve(state, 8, false, QueueLibrary(fresh, true) { true }, emptySet(), emptySet())
            assertEquals(1, candidate?.row)
            assertEquals(3, candidate?.total)
            assertEquals("Лето", candidate?.title)
            assertEquals(first.queueOrigins.playlists[0]?.itemId, candidate?.playlist?.itemId)
            assertNull(HomeResume.resolve(state, 8, false, QueueLibrary(fresh, true) { false }, emptySet(), emptySet()))
            assertNull(HomeResume.resolve(state, 8, false, QueueLibrary(fresh, true) { true }, setOf(id), emptySet()))
        }
    }

    @Test fun albumRowSurvivesTwoPermutationsTrackAndQueueRestore() {
        val paused = paused(AlbumOrigin.origins("scalb:7", songs, rows))
        val snapshot = PlaybackSnapshot.build("me", 8, 3, paused.queue, listOf(2, 0, 1), 1, paused.positionMs,
            true, RepeatMode.Off, "Лето", origins = paused.queueOrigins)!!
        val restored = PlaybackSnapshot.parse(PlaybackSnapshot.encode(snapshot), "me")!!
        for (mode in listOf(RestoreMode.TRACK, RestoreMode.QUEUE)) {
            val result = QueueRestore.plan(restored, mode) { true }!!
            val state = paused.copy(fromSnapshot = true, queue = result.order.map(result.tracks::get),
                pos = result.pos, queueOrigins = result.origins.inOrder(result.order))
            assertEquals(1, target(state)?.row)
            assertEquals(3, target(state)?.total)
        }
        assertNull(target(paused(AlbumOrigin.origins("scalb:7?token=x", songs, rows))))
        assertNull(target(paused(AlbumOrigin.origins("ymalb:7", songs, rows))))
    }

    @Test fun noNetworkForLocalAndNoGuessWhenSourceChanged() = runBlocking {
        val list = target(paused(), local = false)!!
        assertFalse(list.verify({ error("album") }, { null }))
        assertFalse(list.verify({ error("album") }, { songs.last() }))
        assertTrue(list.verify({ error("album") }, { song }))
        val source = AlbumOrigin.origins("scalb:7", songs, rows)
        val page = AlbumPage(Album("scalb:7", "Лето", "Исполнитель"), songs)
        assertTrue(target(paused(source))!!.verify({ error("offline") }, { error("offline") }))
        val remote = target(paused(source), local = false)!!
        assertTrue(remote.verify({ page }, { error("track") }))
        assertFalse(remote.verify({ page.copy(tracks = rows.map(songs::get)) }, { error("track") }))
        assertFalse(remote.verify({ page.copy(tracks = songs.take(2)) }, { error("track") }))
    }
}
