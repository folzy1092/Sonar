package com.folzy.sonar.playback

import android.content.ContextWrapper
import com.folzy.sonar.core.history.Taste
import com.folzy.sonar.core.library.ArtistPrefsSplit
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.wave.DatedTrack
import com.folzy.sonar.playback.wave.MyWave
import com.folzy.sonar.playback.wave.WaveInputs
import com.folzy.sonar.playback.wave.WaveMode
import com.folzy.sonar.playback.wave.WaveSource
import com.folzy.sonar.playback.wave.WaveState
import com.folzy.sonar.playback.wave.WaveStore
import com.folzy.sonar.playback.wave.makeTrack
import com.folzy.sonar.playback.wave.zero
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Волна в плеере: порция, которую очередь не приняла (играют итоги), возвращается в пул. */
class WaveDriverTest {
    private class FakeSource : WaveSource {
        val similar = (0 until 30).map { makeTrack("sc:s$it", "Artist${it % 15}", plays = 10_000) }

        override suspend fun similar(ref: String, limit: Int): List<Track> = similar

        override suspend fun artistTop(ref: String, limit: Int): List<Track> = emptyList()

        override suspend fun freshReleases(artists: List<String>): List<DatedTrack> = emptyList()
    }

    private class FakeInputs : WaveInputs {
        override fun liked() = listOf(makeTrack("sc:liked", "Fav"))

        override fun disliked() = emptySet<String>()

        override fun moods() = emptyMap<String, List<String>>()

        override fun recent() = emptyList<Track>()

        override fun finishedRefs(limit: Int) = emptyList<String>()

        override fun allPlayedRefs() = emptySet<String>()

        override fun playedRefs(withinDays: Double) = emptySet<String>()

        override fun taste(liked: List<Track>) = Taste()

        override fun artistPrefs() = ArtistPrefsSplit(emptyMap(), emptySet())

        override fun followedArtists() = emptyList<String>()
    }

    private class FakeHost(var accepts: Boolean) : WaveHost {
        val appended = mutableListOf<List<Track>>()
        var replaced = 0

        // очередь «почти кончилась», чтобы тик сразу просил порцию
        override val size = 1
        override val position = 0

        override fun replace(tracks: List<Track>, context: String?) {
            replaced += 1
        }

        override fun append(tracks: List<Track>): Boolean {
            appended += tracks
            return accepts
        }

        override fun truncate(keep: Int): List<Track> = emptyList()

        override fun refresh() = Unit
    }

    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val wave = MyWave(FakeSource(), FakeInputs(), random = zero, now = { 0L })

    // драйвер пишет в общий `WaveStore` — после теста вернуть покой
    @After
    fun tearDown() {
        WaveStore.update { WaveState() }
    }

    private fun startedDriver(host: WaveHost): WaveDriver {
        // контекста нет, поэтому сохранённый режим подставляем сами: `getSharedPreferences` в юнит-тесте не замокан, а
        // исключение из корутины утекало в следующий `runTest` (флак `BlendAnalysisHubTest`)
        val driver = WaveDriver(ContextWrapper(null), scope, host, wave, storedMode = { WaveMode.Own })
        driver.start(null, WaveMode.Own)
        return driver
    }

    @Test
    fun rejectedPortionGoesBackToPool() {
        val host = FakeHost(accepts = false)
        val driver = startedDriver(host)
        val servedBefore = wave.session.served

        driver.topUpIfNeeded()

        assertEquals("порцию предложили очереди один раз", 1, host.appended.size)
        assertTrue(host.appended.single().isNotEmpty())
        assertEquals("не принята — треки снова в пуле", servedBefore, wave.session.served)
    }

    @Test
    fun acceptedPortionStaysServed() {
        val host = FakeHost(accepts = true)
        val driver = startedDriver(host)
        val servedBefore = wave.session.served

        driver.topUpIfNeeded()

        val portion = host.appended.single().map { it.ref }.toSet()
        assertTrue(portion.isNotEmpty())
        assertEquals("принята — треки отданы", servedBefore + portion, wave.session.served)
    }

    @Test
    fun waveListGoesToPcWhenRemoteIsActive() {
        val sent = mutableListOf<List<Track>>()
        PlaybackCommands.forwarder = object : PlaybackForwarder {
            override val isActive = true

            override fun forward(list: List<Track>, index: Int): Boolean {
                sent += list
                return true
            }

            override fun forwardEnqueue(track: Track, next: Boolean) = true

            override fun forwardWave() = true
        }
        try {
            val host = FakeHost(accepts = true)
            startedDriver(host)

            assertTrue("список волны ушёл на ПК", sent.single().isNotEmpty())
            assertEquals("телефон очередь не меняет", 0, host.replaced)
        } finally {
            PlaybackCommands.forwarder = null
        }
    }
}
