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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Волна в плеере: порция, которую очередь не приняла (играют итоги), возвращается в пул. */
class WaveDriverTest {
    private class FakeSource : WaveSource {
        val similar = (0 until 30).map { makeTrack("sc:s$it", "Artist${it % 15}", plays = 10_000) }
        var calls = 0

        /** Выполняется в первом запросе подбора (меняет настройки или держит загрузку). */
        var onFirstCall: (suspend () -> Unit)? = null

        override suspend fun similar(ref: String, limit: Int): List<Track> {
            calls += 1
            onFirstCall?.let { hook ->
                onFirstCall = null
                hook()
            }
            return similar
        }

        override suspend fun artistTop(ref: String, limit: Int): List<Track> = emptyList()

        override suspend fun freshReleases(artists: List<String>): List<DatedTrack> = emptyList()
    }

    private class FakeInputs : WaveInputs {
        var revision = 0L
        var owner: String? = "me"

        override fun optionRevision() = revision

        override fun ownerId() = owner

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
        val contexts = mutableListOf<String?>()

        // очередь «почти кончилась», чтобы тик сразу просил порцию
        override val size = 1
        override val position = 0

        override fun replace(tracks: List<Track>, context: String?, firstSuggestion: Int) {
            replaced += 1
            contexts += context
        }

        override fun append(tracks: List<Track>): Boolean {
            appended += tracks
            return accepts
        }

        override fun truncate(keep: Int): List<Track> = emptyList()

        override fun refresh() = Unit
    }

    private class RealQueue : WaveHost {
        lateinit var queue: QueueModel<Track>
        var starts = 0
        override var keepNext = false
        override val size get() = queue.order.size
        override val position get() = queue.pos
        override fun replace(tracks: List<Track>, context: String?, firstSuggestion: Int) {
            starts++
            queue = QueueModel(tracks, tracks.indices.toList(), 0,
                QueueOrigins(automatic = (firstSuggestion until tracks.size).toSet()))
        }
        override fun append(tracks: List<Track>): Boolean {
            queue = queue.appended(tracks)
            return true
        }
        override fun truncate(keep: Int): List<Track> {
            val gone = queue.origins.waveTail(queue.order, position, keep)
            val removed = gone.map(queue.items::get)
            queue = queue.withoutUpcoming(gone.toSet())
            return removed
        }
        override fun refresh() = Unit
        fun tracks() = queue.order.map(queue.items::get)
    }

    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val source = FakeSource()
    private val inputs = FakeInputs()
    private val created = mutableListOf<MyWave>()
    private fun createWave() = MyWave(source, inputs, random = zero, now = { 0L }).also { created += it }

    // драйвер пишет в общий `WaveStore` — после теста вернуть покой
    @After
    fun tearDown() {
        WaveStore.update { WaveState() }
    }

    private fun driverFor(host: WaveHost) = WaveDriver(ContextWrapper(null), scope, host, ::createWave, storedMode = { WaveMode.Own })

    private fun startedDriver(host: WaveHost): WaveDriver {
        // контекста нет, поэтому сохранённый режим подставляем сами: `getSharedPreferences` в юнит-тесте не замокан, а
        // исключение из корутины утекало в следующий `runTest` (флак `BlendAnalysisHubTest`)
        val driver = WaveDriver(ContextWrapper(null), scope, host, ::createWave, storedMode = { WaveMode.Own })
        driver.start(null, WaveMode.Own)
        return driver
    }

    @Test
    fun moodAndFeedbackReplaceOnlyFutureSuggestionsAndKeepAcceptedB() {
        val host = RealQueue()
        val driver = startedDriver(host)
        val initial = host.tracks()
        val a = initial[0]
        val b = initial[1]
        val manual = makeTrack("sc:manual", "Manual")
        host.queue = host.queue.append(listOf(manual))
        host.keepNext = true
        driver.retune(WaveMode.Calm)
        assertEquals(WaveMode.Calm, WaveStore.state.value.mode)
        assertEquals(initial.take(2) + manual, host.tracks().take(3))
        assertTrue(host.tracks().size > 3)
        assertEquals(1, host.starts)
        assertTrue(host.queue.order[2] in host.queue.origins.manual)
        assertTrue(WaveStore.state.value.reasons.containsKey(b.ref))
        driver.retune(reduce = b)
        assertEquals(initial.take(2) + manual, host.tracks().take(3))
        assertTrue(host.tracks().drop(3).none { it.artistKey == b.artistKey })
        assertEquals(b.mainArtistName, WaveStore.state.value.lastReduced)
        host.keepNext = false
        driver.retune(undo = b.artistKey)
        assertEquals(null, WaveStore.state.value.lastReduced)
        assertEquals(a, host.tracks().first())
        assertEquals(manual, host.tracks()[1])
        assertTrue(host.tracks().drop(2).any { it.artistKey == b.artistKey })
        assertEquals(1, host.starts)
        assertEquals(1, created.size)
    }

    @Test
    fun pendingSelectionCannotAppendAfterRetuneOrUserQueueReplacement() {
        val host = RealQueue()
        val driver = startedDriver(host)
        val a = host.tracks().first()
        val waiting = CompletableDeferred<Unit>()
        source.onFirstCall = { waiting.await() }
        driver.retune(WaveMode.Calm)
        assertEquals(listOf(a), host.tracks())
        driver.retune(WaveMode.Hard)
        val fresh = host.tracks()
        assertTrue(fresh.size > 1)
        waiting.complete(Unit)
        assertEquals(fresh, host.tracks())
        assertEquals(WaveMode.Hard, WaveStore.state.value.mode)
        driver.queueReplaced()
        driver.retune(WaveMode.Own)
        assertEquals(fresh, host.tracks())
        assertTrue(WaveStore.state.value.reasons.isEmpty())
    }

    @Test
    fun rejectedPortionGoesBackToPool() {
        val host = FakeHost(accepts = false)
        val driver = startedDriver(host)
        val wave = created.single()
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
        val wave = created.single()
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

    @Test
    fun settingsChangeDuringStartRestartsPicking() {
        val host = FakeHost(accepts = true)
        source.onFirstCall = { inputs.revision += 1 }
        val driver = driverFor(host)

        driver.start(null, WaveMode.Own)

        assertEquals("после смены настроек старт пошёл заново и дал очередь", 1, host.replaced)
        assertTrue("подбор шёл минимум дважды", source.calls >= 2)
        assertEquals("индикатор погас после итога", false, WaveStore.state.value.loading)
        assertEquals("волна играет", true, WaveStore.state.value.active)
        assertEquals("без ошибки", null, driver.notice)
    }

    @Test
    fun settingsKeepChangingStopsAfterRestartLimit() {
        val host = FakeHost(accepts = true)
        // настройки «дрожат» в каждом подборе — цикл не бесконечный
        val flapping = object : WaveInputs by inputs {
            override fun optionRevision(): Long = inputs.revision

            override fun discovery(): String {
                inputs.revision += 1
                return "medium"
            }
        }
        val driver = WaveDriver(
            ContextWrapper(null), scope, host, { MyWave(source, flapping, random = zero, now = { 0L }) },
            storedMode = { WaveMode.Own },
        )

        driver.start(null, WaveMode.Own)

        assertEquals("очередь не заменена", 0, host.replaced)
        assertEquals("индикатор погас", false, WaveStore.state.value.loading)
        assertNotNull("лимит исчерпан — человек видит сообщение, а не тишину", driver.notice)
    }

    @Test
    fun newStartDuringLoadingWinsAndOldOneStaysSilent() {
        val host = FakeHost(accepts = true)
        val gate = CompletableDeferred<Unit>()
        source.onFirstCall = { gate.await() }
        val driver = driverFor(host)
        val first = makeTrack("sc:first", "Artist1")
        val second = makeTrack("sc:second", "Artist2")

        driver.start(first, WaveMode.Own)
        assertEquals("первый подбор ждёт", true, WaveStore.state.value.loading)
        driver.start(second, WaveMode.Own)

        assertEquals("сыграла только вторая волна", listOf<String?>("Sonar Mix по «Song sc:second»"), host.contexts)
        assertEquals("индикатор погас", false, WaveStore.state.value.loading)
        gate.complete(Unit)
        assertEquals("старый старт молчит и очередь не трогает", 1, host.replaced)
        assertEquals(null, driver.notice)
    }

    @Test
    fun modeChangeDuringLoadingRestartsStartWithSameSeed() {
        val host = FakeHost(accepts = true)
        val gate = CompletableDeferred<Unit>()
        source.onFirstCall = { gate.await() }
        val driver = driverFor(host)
        val seed = makeTrack("sc:seed", "Artist1")

        driver.start(seed, WaveMode.Own)
        val loading = WaveStore.state.value
        assertEquals("грузится", true, loading.loading)
        assertEquals("пока грузится, на экране сид идущего старта", seed.ref, loading.seed?.ref)
        // PlayerController.setWaveMode при loading: перезапуск с сидом из состояния и новым режимом
        driver.start(loading.seed, WaveMode.Calm)

        assertEquals("в новом режиме", WaveMode.Calm, WaveStore.state.value.mode)
        assertEquals("сыграл один старт — по тому же сиду", listOf<String?>("Sonar Mix по «Song sc:seed»"), host.contexts)
        assertEquals(seed.ref, WaveStore.state.value.seed?.ref)
        gate.complete(Unit)
        assertEquals("старый старт молчит", 1, host.replaced)
        assertEquals(false, WaveStore.state.value.loading)
        assertEquals(WaveMode.Calm, WaveStore.state.value.mode)
    }

    @Test
    fun pauseBeforeMixReplyDoesNotRestartPlaybackFromLateNetworkResult() {
        val host = FakeHost(accepts = true)
        val driver = startedDriver(host)
        lateinit var reply: Continuation<Unit>
        source.onFirstCall = { suspendCoroutine { reply = it } }
        driver.start(makeTrack("sc:pending", "Other"), WaveMode.Own)
        assertTrue(WaveStore.state.value.loading)
        driver.cancelPendingStart()
        reply.resume(Unit)
        assertEquals(1, host.replaced)
        assertEquals(false, WaveStore.state.value.loading)
        assertEquals(null, driver.notice)
    }

    @Test
    fun newerTempoClosesPendingMixEvenIfNetworkReturnsAfterCancellation() {
        val host = FakeHost(accepts = true)
        val driver = startedDriver(host)
        val activeWave = created.single()
        val activeSession = activeWave.session
        val arbiter = PlaybackModeStart()
        lateinit var reply: Continuation<Unit>
        // Неотменяемый ответ имитирует сетевой вызов, уже завершившийся в момент отмены.
        source.onFirstCall = { suspendCoroutine { reply = it } }
        val mix = arbiter.begin(driver::cancelPendingStart)
        driver.start(makeTrack("sc:pending", "Other"), WaveMode.Own, { arbiter.owns(mix) }, { arbiter.finish(mix) })
        assertTrue(WaveStore.state.value.loading)

        val tempo = arbiter.begin {}
        assertEquals(false, WaveStore.state.value.loading)
        reply.resume(Unit)

        assertTrue("поздний finally не забирает новый билет", arbiter.owns(tempo))
        assertEquals("только первоначальная очередь", 1, host.replaced)
        assertTrue("ранее запущенный Mix не остановлен до готовности темпа", WaveStore.state.value.active)
        assertEquals(activeSession, activeWave.session)
        assertEquals(null, driver.notice)
        driver.topUpIfNeeded()
        assertTrue("следующая порция принадлежит старой волне", host.appended.single().isNotEmpty())
    }

    @Test
    fun ownerChangeDuringStartDoesNotRestartAndClearsIndicator() {
        val host = FakeHost(accepts = true)
        // аккаунт сменился в подборе: волна отбраковала порцию по владельцу
        source.onFirstCall = { inputs.owner = "other" }
        val driver = driverFor(host)

        driver.start(null, WaveMode.Own)

        assertEquals("под новым аккаунтом Mix не играет", 0, host.replaced)
        assertEquals("перезапуска нет — подбор был один", 1, source.calls)
        assertEquals("индикатор погас", false, WaveStore.state.value.loading)
        assertEquals("волна не включилась", false, WaveStore.state.value.active)
        assertEquals("молча", null, driver.notice)
    }

    @Test
    fun cancelOutcomeIsSilentWhenOwnerChanged() {
        assertEquals(StartCancel.Silent, cancelOutcome(jobActive = true, restartsLeft = 3, ownerChanged = true))
        assertEquals(StartCancel.Restart, cancelOutcome(jobActive = true, restartsLeft = 3, ownerChanged = false))
    }

    @Test
    fun cancelOutcomeRestartsOnlyOnSettingsRejection() {
        assertEquals(StartCancel.Restart, cancelOutcome(jobActive = true, restartsLeft = 1))
        assertEquals("отмена пользователем или новым стартом — молча", StartCancel.Silent, cancelOutcome(jobActive = false, restartsLeft = 3))
        assertEquals("лимит перезапусков — сообщение", StartCancel.GiveUp, cancelOutcome(jobActive = true, restartsLeft = 0))
    }
}
