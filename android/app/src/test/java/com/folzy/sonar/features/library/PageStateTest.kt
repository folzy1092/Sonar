package com.folzy.sonar.features.library

import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.AlbumPage
import com.folzy.sonar.core.providers.ArtistPage
import com.folzy.sonar.core.providers.ArtistTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

@OptIn(ExperimentalCoroutinesApi::class)
class PageStateTest {
    private class FakeBackend : PageBackend {
        var artistCalls = 0
        var albumCalls = 0
        var failure: Exception? = null
        var similarFailure: Exception? = null
        var repostsFailure: Exception? = null
        var allTracksFailure: Exception? = null
        var duplicates = false
        val gate = CompletableDeferred<Unit>()
        var hold = false

        override suspend fun artist(ref: String): ArtistPage {
            artistCalls++
            if (hold) gate.await()
            failure?.let { throw it }
            if (duplicates) {
                val track = Track(ref = "sct:1", title = "T", artist = "A")
                val album = Album("sca:9", "T", "A")
                return ArtistPage(Artist(ref, "A"), listOf(track, track), listOf(album, album))
            }
            return ArtistPage(Artist(ref, "A"), emptyList(), emptyList())
        }

        override suspend fun album(ref: String): AlbumPage {
            albumCalls++
            failure?.let { throw it }
            return AlbumPage(Album(ref, "T", "A"), emptyList())
        }

        override suspend fun similar(ref: String): List<Artist> {
            similarFailure?.let { throw it }
            return if (duplicates) listOf(Artist("sca:2", "B"), Artist("sca:2", "B")) else listOf(Artist("sca:2", "B"))
        }

        override suspend fun reposts(ref: String, limit: Int): List<Track> {
            repostsFailure?.let { throw it }
            val track = Track(ref = "sct:7", title = "R", artist = "X")
            return if (duplicates) listOf(track, track) else listOf(track)
        }

        override suspend fun allTracks(ref: String): List<ArtistTrack> {
            allTracksFailure?.let { throw it }
            val track = Track(ref = "sct:8", title = "All", artist = "A")
            return if (duplicates) listOf(ArtistTrack(track, null), ArtistTrack(track, null)) else listOf(ArtistTrack(track, "2024-01-02"))
        }
    }

    @Test
    fun `loader starts loading then holds the result`() = runTest {
        val scope = TestScope(testScheduler)
        val loader = PageLoader(scope, { "ошибка" }) { 42 }

        assertIs<PageState.Loading>(loader.state.value)
        scope.advanceUntilIdle()

        assertEquals(PageState.Loaded(42), loader.state.value)
    }

    @Test
    fun `loader turns an error into text and retry loads again`() = runTest {
        val scope = TestScope(testScheduler)
        var fail = true
        val loader = PageLoader(scope, { "причина: ${it.message}" }) {
            if (fail) error("сеть") else "ok"
        }
        scope.advanceUntilIdle()
        assertEquals(PageState.Failed("причина: сеть"), loader.state.value)

        fail = false
        loader.retry()
        assertIs<PageState.Loading>(loader.state.value)
        scope.advanceUntilIdle()

        assertEquals(PageState.Loaded("ok"), loader.state.value)
    }

    @Test
    fun `cancel stops a running load`() = runTest {
        val scope = TestScope(testScheduler)
        val gate = CompletableDeferred<Int>()
        val loader = PageLoader(scope, { "ошибка" }) { gate.await() }
        scope.runCurrent()

        loader.cancel()
        gate.complete(1)
        scope.advanceUntilIdle()

        assertIs<PageState.Loading>(loader.state.value)
    }

    @Test
    fun `artist page keeps loading when similar artists fail`() = runTest {
        val scope = TestScope(testScheduler)
        val backend = FakeBackend().apply { similarFailure = RuntimeException("нет") }
        val model = ArtistModel(scope, backend, "sca:1")
        scope.advanceUntilIdle()

        assertIs<PageState.Loaded<ArtistPage>>(model.page.state.value)
        assertEquals(emptyList(), model.similar.value)
    }

    @Test
    fun `artist page collects reposts and all tracks without duplicates`() = runTest {
        val scope = TestScope(testScheduler)
        val model = ArtistModel(scope, FakeBackend().apply { duplicates = true }, "sca:1")
        scope.advanceUntilIdle()

        assertEquals(listOf("sct:7"), model.reposts.value.map { it.ref })
        val all = assertIs<PageState.Loaded<List<ArtistTrack>>>(model.allTracks!!.state.value)
        assertEquals(listOf("sct:8"), all.value.map { it.track.ref })
    }

    @Test
    fun `artist page has no reposts and all tracks when they fail`() = runTest {
        val scope = TestScope(testScheduler)
        val backend = FakeBackend().apply {
            repostsFailure = RuntimeException("нет")
            allTracksFailure = RuntimeException("нет")
        }
        val model = ArtistModel(scope, backend, "sca:1")
        scope.advanceUntilIdle()

        assertEquals(emptyList(), model.reposts.value)
        assertIs<PageState.Failed>(model.allTracks!!.state.value)
        assertIs<PageState.Loaded<ArtistPage>>(model.page.state.value)
    }

    @Test
    fun `service without a full track list has no all tracks loader`() = runTest {
        val scope = TestScope(testScheduler)
        val model = ArtistModel(scope, FakeBackend(), "spa:1")
        scope.advanceUntilIdle()

        assertEquals(null, model.allTracks)
    }

    @Test
    fun `cache gives the same model for the same entry and loads once`() = runTest {
        val scope = TestScope(testScheduler)
        val backend = FakeBackend()
        val cache = PageCache(scope, backend)

        val first = cache.artist(3, "sca:1")
        val second = cache.artist(3, "sca:1")
        scope.advanceUntilIdle()

        assertSame(first, second)
        assertEquals(1, backend.artistCalls)
        assertEquals(listOf("sca:2"), first.similar.value.map { it.ref })
    }

    @Test
    fun `retain drops and cancels models of closed entries`() = runTest {
        val scope = TestScope(testScheduler)
        val backend = FakeBackend().apply { hold = true }
        val cache = PageCache(scope, backend)
        val kept = cache.artist(1, "sca:1")
        val dropped = cache.artist(2, "sca:2")
        scope.runCurrent()

        cache.retain(setOf(1))
        backend.gate.complete(Unit)
        scope.advanceUntilIdle()

        assertIs<PageState.Loaded<ArtistPage>>(kept.page.state.value)
        assertIs<PageState.Loading>(dropped.page.state.value)
    }

    @Test
    fun `artist page drops repeated tracks albums and similar artists`() = runTest {
        val scope = TestScope(testScheduler)
        val model = ArtistModel(scope, FakeBackend().apply { duplicates = true }, "sca:1")
        scope.advanceUntilIdle()

        val loaded = assertIs<PageState.Loaded<ArtistPage>>(model.page.state.value).value
        assertEquals(1, loaded.tracks.size)
        assertEquals(1, loaded.albums.size)
        assertEquals(1, model.similar.value.size)
    }

    @Test
    fun `similar section failing leaves it empty but cancellation is not swallowed`() = runTest {
        val scope = TestScope(testScheduler)
        val failing = FakeBackend().apply { similarFailure = RuntimeException("нет") }
        val model = ArtistModel(scope, failing, "sca:1")
        scope.advanceUntilIdle()
        assertEquals(emptyList(), model.similar.value)

        val cancelling = FakeBackend().apply { similarFailure = CancellationException("отмена") }
        val cancelled = ArtistModel(scope, cancelling, "sca:1")
        scope.advanceUntilIdle()
        assertEquals(emptyList(), cancelled.similar.value)
        assertEquals(true, cancelled.similarJob.isCancelled)
    }
}
