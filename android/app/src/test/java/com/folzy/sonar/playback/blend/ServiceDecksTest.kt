package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendDeckControl
import com.folzy.sonar.core.blend.BlendDeckProgram
import com.folzy.sonar.core.blend.BlendFixtures
import com.folzy.sonar.core.blend.BlendLogBudget
import com.folzy.sonar.core.blend.BlendPhase
import com.folzy.sonar.core.blend.BlendRamp
import com.folzy.sonar.core.blend.BlendSection
import com.folzy.sonar.core.blend.BlendSectionRole
import com.folzy.sonar.core.blend.BlendSettings
import com.folzy.sonar.core.blend.BlendSound
import com.folzy.sonar.core.blend.BlendTimer
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.rooms.RoomBlend
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

// Логика двух деков плеера (`ServiceDecks`) на фейках: когда готовится и стартует кроссфейд, равная мощность, смена
// главного дека, отмена на перемотке / паузе / новом треке / очереди, повтор подгрузки. Порт проверок iOS
// `PlaybackEngine` (кроссфейд) и ПК `player/blend/*`; **менять во всех местах.** ExoPlayer не нужен.

private const val STEP = 0.05

private class FakeTimer(private val onCancel: () -> Unit) : BlendTimer {
    override fun cancel() = onCancel()
}

/** Дек без плеера: время идёт только при игре, `reset` как у настоящего (пусто, громкость 1). */
private class FakeDeck(val name: String) : DeckPlayer {
    var timeSec = 0.0
    var frozen = false
    override var currentTime: Double
        get() = timeSec
        set(value) {
            timeSec = value
        }
    override var rate = 1.0
    override var preservesPitch = true
    override var isPaused = true
        private set
    override var volume = 1f
        set(value) {
            field = value
            calls.add("volume=$value")
        }

    /** Вызовы, меняющие звук дека, по порядку. */
    val calls = ArrayList<String>()
    override var ref: String? = null
    override var isReady = false
    override var durationMs = -1L
    var resets = 0
        private set
    val volumes = ArrayList<Float>()

    override val positionMs: Long get() = (timeSec * 1000).toLong()
    var suppressed = false
    override val isPlaying: Boolean get() = !isPaused && !suppressed

    override fun play() {
        isPaused = false
    }

    // Like BlendPlayerDeck: a volume write updates the requested gain, it never opens the PCM probe's mute.
    private var probeMuted = false
    val outputVolume: Float get() = if (probeMuted) 0f else volume
    private var overlapAt = Double.POSITIVE_INFINITY

    override fun playForOverlap(ref: String, startSec: Double?) {
        if (ref != this.ref) return
        startSec?.let { currentTime = it }
        overlapAt = currentTime
        probeMuted = true
        play()
    }

    override fun overlapOutputReady(ref: String): Boolean =
        this.ref == ref && isPlaying && !frozen && currentTime - overlapAt >= 0.012

    override fun unmuteOverlap() { probeMuted = false }

    override fun pause() {
        isPaused = true
        calls.add("pause")
    }

    override fun blendStart(program: BlendDeckProgram?, echoDelaySec: Double) {
        calls.add("blendStart:${program != null}")
    }

    override fun blendRamp(ramp: BlendRamp) = Unit

    override fun blendShift(ratio: Double) = Unit

    override fun blendSeek(toSec: Double) {
        timeSec = toSec
    }

    val anchors = ArrayList<Long>()

    /** Сбросы цепочки звука, накопленные с прошлого `takeGraphResets`. */
    var graphResets = 0

    override fun takeGraphResets(): Int = graphResets.also { graphResets = 0 }

    override fun anchorTo(positionMs: Long) {
        anchors.add(positionMs)
    }

    override fun reset() {
        calls.add("reset")
        probeMuted = false
        resets += 1
        isPaused = true
        ref = null
        isReady = false
        durationMs = -1
        volume = 1f
        timeSec = 0.0
    }

    fun load(track: Track, startMs: Long) {
        probeMuted = false
        ref = track.ref
        isReady = true
        durationMs = track.durationMs.toLong()
        timeSec = startMs / 1000.0
    }

    fun step(dt: Double) {
        if (isPlaying && !frozen) timeSec += dt * rate
    }
}

private class Prepare(val deck: DeckPlayer, val track: Track, val startMs: Long)

private class FakeHost : DecksHost {
    var tracks = listOf(track("a", 200_000), track("b", 180_000))
    var index = 0
    override var repeatOne = false
    override var endOfTrack = false
    override var isLoading = false
    override var blendOn = false
    override var crossfadeSec = 0.0
    var personalRate: Double? = null
    override fun beforeCrossfade(deck: DeckPlayer) {
        personalRate?.let { deck.rate = it }
    }
    val pending = mutableMapOf<String, CompletableDeferred<Unit>>()
    val buffering = mutableMapOf<String, CompletableDeferred<Unit>>()
    var prepareOk = true
    var analyses = mapOf<String, BlendAnalysis>()
    var nowValue = 0.0
    val prepares = ArrayList<Prepare>()
    var finishPlays = 0
    var resyncs = 0

    /** Сколько таймеров ждёт срабатывания. */
    val activeTimers: Int get() = timers.size
    val promotions = ArrayList<DeckPlayer>()
    val holds = ArrayList<Boolean>()
    val lines = ArrayList<String>()
    val states = ArrayList<BlendUiState>()
    private val timers = LinkedHashMap<Int, Pair<Double, () -> Unit>>()
    private var seq = 0

    override val currentTrack: Track? get() = tracks.getOrNull(index)
    override val upcoming: Track? get() = if (repeatOne) null else tracks.getOrNull(index + 1)

    override fun blendSettings(): BlendSettings = BlendSettings.defaults

    override fun blendSound(ref: String): BlendSound = BlendSound.none

    override fun analysis(ref: String): BlendAnalysis? = analyses[ref]

    override fun warmUp(current: Track, next: Track?) = Unit

    override fun nowSec(): Double = nowValue

    override fun after(sec: Double, run: () -> Unit): BlendTimer {
        seq += 1
        val id = seq
        timers[id] = (nowValue + sec) to run
        return FakeTimer { timers.remove(id) }
    }

    override suspend fun prepareDeck(
        deck: DeckPlayer, track: Track, startMs: Long, beforeMount: () -> Unit, stale: () -> Boolean,
    ): Boolean {
        prepares.add(Prepare(deck, track, startMs))
        pending[track.ref]?.await()
        if (stale() || !prepareOk) return false
        beforeMount()
        if (stale()) return false
        (deck as FakeDeck).load(track, startMs)
        buffering[track.ref]?.let {
            deck.isReady = false
            it.await()
            if (stale() || deck.ref != track.ref) return false
            deck.isReady = true
        }
        return true
    }

    override fun finishPlay() {
        finishPlays += 1
    }

    override fun promoted(main: DeckPlayer, listenedMs: Double) {
        promotions.add(main)
        index += 1
    }

    override fun resyncPreload() {
        resyncs += 1
    }

    override fun holdRate(on: Boolean) {
        holds.add(on)
    }

    override fun bpmOf(ref: String): Double? = analyses[ref]?.bpm

    override fun blendLog(line: String) {
        lines.add(line)
    }

    override fun blendChanged(state: BlendUiState) {
        states.add(state)
    }

    /** Шаг часов; таймеры срабатывают по порядку срока. */
    fun advance(sec: Double, each: () -> Unit = {}) {
        repeat((sec / STEP).roundToInt()) {
            elapse(STEP)
            each()
        }
    }

    fun elapse(sec: Double) {
        nowValue += sec
        while (true) {
            val due = timers.entries.filter { it.value.first <= nowValue + 1e-9 }.minByOrNull { it.value.first } ?: break
            timers.remove(due.key)
            due.value.second()
        }
    }

    companion object {
        fun track(ref: String, durationMs: Int) = Track(ref = ref, title = ref, artist = "x", durationMs = durationMs)
    }
}

private class Rig(configure: FakeHost.() -> Unit = {}) {
    val host = FakeHost().apply(configure)
    val first = FakeDeck("first")
    val second = FakeDeck("second")
    val decks = ServiceDecks(host, CoroutineScope(Dispatchers.Unconfined), first, second, BlendLogBudget())

    init {
        first.load(host.tracks[0], 0)
        first.play()
    }

    val main: FakeDeck get() = decks.main as FakeDeck
    val standby: FakeDeck get() = decks.standby as FakeDeck

    /** Часы и главный дек идут вместе; решения — раз в 0,5 с, как общий тикер сервиса. */
    fun run(sec: Double, rate: Double = 1.0, tickEverySec: Double = 0.5) {
        var sinceTick = tickEverySec
        host.advance(sec) {
            main.step(STEP)
            standby.step(STEP)
            sinceTick += STEP
            if (sinceTick + 1e-9 >= tickEverySec) {
                sinceTick = 0.0
                decks.tick(rate, false)
            }
        }
    }

    fun seekMain(sec: Double) {
        main.timeSec = sec
    }
}

class RoomDecksTest {
    @Test
    fun usesRealStandbyAfterConfirmedOutputAndPromotesOnce() = runTest {
        val r = Rig()
        var transfer: DeckPlayer? = null
        val pair = assertNotNull(r.decks.prepareRoom(r.host.tracks[1], 1100, { false }, { true }, { true }, { true }) { b, _ ->
            transfer = b
        })
        assertTrue(r.standby.isPaused)
        assertEquals(1100L, r.standby.positionMs)
        val frame = RoomBlend.Frame(27000, 4100, 0.7, 0.7, true, false)
        pair.render(frame)
        assertEquals(4100L, r.standby.positionMs)
        assertEquals(0f, r.standby.outputVolume)
        assertEquals(1f, r.main.outputVolume)
        assertFalse(pair.promote())
        r.standby.step(0.05)
        pair.render(frame)
        assertEquals(0.7f, r.main.outputVolume)
        assertEquals(0.7f, r.standby.outputVolume)
        r.decks.setExternalGain(0.5f)
        assertEquals(0.35f, r.main.outputVolume)
        assertEquals(0.35f, r.standby.outputVolume)
        r.decks.onTransportChanged(true, true)
        assertTrue(r.standby.isPaused)
        assertEquals(0.5f, r.main.outputVolume)
        pair.render(frame.copy(bMs = 5900))
        assertEquals(5900L, r.standby.positionMs)
        r.standby.step(0.05)
        pair.render(frame.copy(bMs = 5950))
        assertTrue(pair.promote())
        assertFalse(pair.promote())
        assertSame(r.second, transfer)
        assertSame(r.second, r.main)
        assertEquals(0.5f, r.main.outputVolume)
        assertNull(r.first.ref)
        assertEquals(1, r.host.finishPlays)
    }

    @Test
    fun rejectsSubstitutesOrPreviewsBeforeAnySound() = runTest {
        val r = Rig()
        val original = com.folzy.sonar.core.model.StreamSource.Hls("test", "AAC")
        assertTrue(original.original)
        val preview = original.alternate()
        assertNull(r.decks.prepareRoom(r.host.tracks[1], 0, { false }, { true }, { true },
            { preview.original }) { _, _ -> error("no transfer") })
        assertNull(r.standby.ref)
        assertEquals(1f, r.main.outputVolume)
        assertTrue(r.main.isPlaying)
    }

    @Test
    fun lateOrFailedSecondDeckDoesNotDuckAOrStartAfterCancellation() = runTest {
        for (cancel in listOf(true, false)) {
            val r = Rig()
            val pair = assertNotNull(r.decks.prepareRoom(r.host.tracks[1], 0, { false }, { true }, { true }, { true }) { _, _ ->
                error("no transfer")
            })
            val frame = RoomBlend.Frame(27000, 3000, 0.5, 0.86, true, false)
            pair.render(frame)
            if (cancel) r.decks.onLoadCurrent() else r.host.nowValue = 5.0
            pair.render(frame)
            assertFalse(pair.valid)
            assertNull(r.standby.ref)
            assertEquals(1f, r.main.outputVolume)
            assertTrue(r.main.isPlaying)
        }
    }
}

class CrossfadeMathTest {
    @Test
    fun overlapUsesCrossfadeThenBlendFallbackThenZero() {
        assertTrue(CrossfadeMath.blendEnabled(true, false, false, false))
        assertTrue(CrossfadeMath.blendEnabled(false, true, false, false))
        assertFalse(CrossfadeMath.blendEnabled(true, false, false, true))
        assertFalse(CrossfadeMath.blendEnabled(false, false, false, false))
        assertFalse(CrossfadeMath.blendEnabled(false, true, false, true))
        assertFalse(CrossfadeMath.blendEnabled(true, true, true, false))
        assertEquals(4.0, CrossfadeMath.overlapSec(4.0, blendOn = true))
        assertEquals(4.0, CrossfadeMath.overlapSec(4.0, blendOn = false))
        assertEquals(6.0, CrossfadeMath.overlapSec(0.0, blendOn = true))
        assertEquals(0.0, CrossfadeMath.overlapSec(0.0, blendOn = false))
    }

    @Test
    fun spanIsLimitedToThirdOfShorterTrack() {
        assertEquals(6.0, CrossfadeMath.overlapSpan(6.0, 200.0, 200.0))
        assertEquals(10.0, CrossfadeMath.overlapSpan(12.0, 30.0, 200.0))
        assertEquals(5.0, CrossfadeMath.overlapSpan(12.0, 200.0, 15.0))
        assertEquals(0.0, CrossfadeMath.overlapSpan(0.0, 200.0, 200.0))
    }

    @Test
    fun startDependsOnRealSecondsLeftWithRateFloor() {
        // 6 с до конца, перекрытие 6 с — пора; 6,1 — рано
        assertTrue(CrossfadeMath.shouldStart(200_000, 194_000, 1.0, 6.0))
        assertFalse(CrossfadeMath.shouldStart(200_000, 193_900, 1.0, 6.0))
        // на скорости 2× те же 6 реальных секунд — это 12 секунд трека
        assertTrue(CrossfadeMath.shouldStart(200_000, 188_000, 2.0, 6.0))
        // медленнее 0,5× считается как 0,5×: 3 с до конца при span 6 — уже пора, 3,1 с — ещё нет (при 0,25× было бы 12,4)
        assertTrue(CrossfadeMath.shouldStart(200_000, 197_000, 0.25, 6.0))
        assertFalse(CrossfadeMath.shouldStart(200_000, 196_900, 0.25, 6.0))
        assertFalse(CrossfadeMath.shouldStart(200_000, 199_000, 1.0, 0.0))
    }

    @Test
    fun prepareWindowIsThirtySecondsOrOverlapPlusTen() {
        assertTrue(CrossfadeMath.shouldPrepare(200_000, 171_000, 6.0))
        assertFalse(CrossfadeMath.shouldPrepare(200_000, 169_000, 6.0))
        // перекрытие 12 с → окно 22 с, но не меньше 30 с
        assertFalse(CrossfadeMath.shouldPrepare(200_000, 169_000, 12.0))
        assertTrue(CrossfadeMath.shouldPrepare(200_000, 171_000, 12.0))
        // длинное перекрытие (25 с): окно 35 с
        assertTrue(CrossfadeMath.shouldPrepare(200_000, 166_000, 25.0))
    }

    @Test
    fun equalPowerKeepsSumOfSquares() {
        for (i in 0..10) {
            val t = i / 10.0
            val sum = CrossfadeMath.crossIn(t).let { it * it } + CrossfadeMath.crossOut(t).let { it * it }
            assertTrue(abs(sum - 1.0) < 1e-9)
        }
        assertEquals(0.0, CrossfadeMath.crossIn(-1.0))
        assertEquals(0.0, CrossfadeMath.crossOut(2.0), 1e-9)
        assertEquals(sin(PI / 4), CrossfadeMath.crossIn(0.5), 1e-9)
        assertEquals(cos(PI / 4), CrossfadeMath.crossOut(0.5), 1e-9)
    }
}

class ServiceDecksCrossfadeTest {
    private fun rig(crossfade: Double = 6.0, configure: FakeHost.() -> Unit = {}) =
        Rig { crossfadeSec = crossfade; configure() }

    @Test
    fun nothingHappensWithoutCrossfadeAndBlend() {
        val r = rig(crossfade = 0.0)
        r.seekMain(190.0)
        r.run(3.0)
        assertTrue(r.host.prepares.isEmpty())
        assertEquals(0, r.host.finishPlays)
        assertFalse(r.decks.overlapActive)
    }

    @Test
    fun nextTrackIsPreparedInStandbyOnlyInsideWindow() {
        val r = rig()
        r.seekMain(100.0)
        r.run(1.0)
        assertTrue(r.host.prepares.isEmpty())
        r.seekMain(171.0)
        r.run(1.0)
        assertEquals(1, r.host.prepares.size)
        val p = r.host.prepares.first()
        assertSame(r.second, p.deck)
        assertEquals("b", p.track.ref)
        assertEquals(0L, p.startMs)
        // второй раз не грузим
        r.run(2.0)
        assertEquals(1, r.host.prepares.size)
    }

    @Test
    fun crossfadeAppliesPersonalRateBeforeTheFirstSampleAndKeepsItAfterPromotion() {
        val r = rig { personalRate = 1.13 }
        r.seekMain(171.0)
        r.run(0.5)
        r.second.frozen = true
        r.seekMain(194.0)
        r.run(0.2)
        assertEquals(1.13, r.second.rate)
        assertSame(r.first, r.main)
        r.second.frozen = false
        r.run(0.5)
        assertSame(r.second, r.main)
        assertEquals(1.13, r.main.rate)
    }

    @Test
    fun playlistChangeRejectsPreparedOrResolvingBWithoutStoppingA() {
        for (loading in listOf(false, true)) {
            val gate = CompletableDeferred<Unit>()
            val r = rig { if (loading) pending["b"] = gate }
            r.seekMain(171.0)
            r.run(0.5)
            assertEquals(1, r.host.prepares.size)
            if (!loading) assertEquals("b", r.second.ref)
            r.host.tracks = r.host.tracks.take(1)
            r.decks.onLoadCurrent()
            gate.complete(Unit)
            r.seekMain(194.0)
            r.run(1.0)
            assertSame(r.first, r.main)
            assertTrue(r.first.isPlaying)
            assertTrue(r.second.isPaused)
            assertTrue(r.host.promotions.isEmpty())
            assertEquals(null, r.second.ref)
        }
    }

    @Test
    fun playlistChangeInvalidatesMutedProbeEvenWhenReplacementHasSameRef() {
        val r = rig()
        r.seekMain(171.0)
        r.run(0.5)
        r.second.frozen = true
        r.seekMain(194.0)
        r.run(0.2)
        assertTrue(r.second.isPlaying)
        r.decks.onLoadCurrent()
        r.second.frozen = false
        r.host.advance(0.5)
        assertTrue(r.host.promotions.isEmpty())
        assertTrue(r.second.isPaused)
        assertSame(r.first, r.main)
    }

    @Test
    fun frozenCrossfadeDoesNotSwapOrRetryAndKeepsOriginalVolume() {
        val r = rig()
        r.seekMain(171.0)
        r.run(0.5)
        r.second.frozen = true
        r.seekMain(194.0)
        r.run(4.0)
        assertSame(r.first, r.main)
        assertEquals(1f, r.first.volume)
        assertEquals(0, r.host.finishPlays)
        assertEquals(1, r.host.prepares.size)
        assertFalse(r.decks.onItemEnded())
    }

    @Test
    fun seekCancelsThePendingProbeAndLateOutputCannotPromoteIt() {
        val r = rig()
        r.seekMain(171.0)
        r.run(0.5)
        r.second.frozen = true
        r.seekMain(194.0)
        r.run(0.20)
        assertTrue(r.second.isPlaying)
        r.decks.onSeek(180_000)
        r.second.frozen = false
        r.host.advance(1.0)
        assertEquals(1, r.second.resets)
        assertSame(r.first, r.main)
        assertTrue(r.host.promotions.isEmpty())
    }

    @Test
    fun replacingTheQueueRejectsLatePcmFromThePrecedingCrossfade() {
        val r = rig()
        r.seekMain(171.0)
        r.run(0.5)
        r.second.frozen = true
        r.seekMain(194.0)
        r.run(0.20)
        assertTrue(r.second.isPlaying)
        r.host.tracks = listOf(r.host.tracks[0], FakeHost.track("c", 180_000))
        r.decks.onQueueChanged()
        r.second.frozen = false
        r.host.advance(1.0)
        assertEquals(1, r.second.resets)
        assertSame(r.first, r.main)
        assertTrue(r.host.promotions.isEmpty())
    }

    @Test
    fun crossfadeKeepsTheOldDeckUntilDelayedOutputStarts() {
        val r = rig()
        r.seekMain(171.0)
        r.run(0.5)
        r.second.frozen = true
        r.seekMain(194.0)
        r.run(0.20)
        assertSame(r.first, r.main)
        assertEquals(1f, r.first.volume)
        assertEquals(0f, r.second.outputVolume)
        r.second.frozen = false
        r.run(0.20)
        assertSame(r.second, r.main)
        assertEquals(1, r.host.promotions.size)
    }

    @Test
    fun latePreparationDoesNotLeaveIncomingQuietAfterOutgoingEnds() {
        for (rate in listOf(1.0, 2.0)) {
            val r = rig(crossfade = 6.0)
            val gate = CompletableDeferred<Unit>()
            r.host.pending["b"] = gate
            r.first.rate = rate
            r.seekMain(190.0)
            r.decks.tick(rate, false)
            // The six-second window has nearly passed when the resolver finally supplies B.
            r.seekMain(200.0 - rate)
            gate.complete(Unit)
            r.run(0.20, rate)
            assertSame(r.second, r.main)
            assertTrue(r.first.isPlaying, "don't hard-cut A on a late start")
            r.run(0.90, rate)
            assertEquals(1f, r.second.volume, "A ran out after one wall second at ${rate}x")
            assertEquals(1, r.first.resets)
        }
    }

    /** The next source opens 20–40 ms before A ends; READY alone is not fresh output. */
    private fun lastTick(rate: Double, tailMs: Int): Rig {
        val r = rig()
        r.first.rate = rate
        r.seekMain(200.0 - rate * tailMs / 1000)
        r.decks.tick(rate, false)
        return r
    }

    @Test
    fun lastTickConfirmedBIsReusedWhenEndedBeatsTheProbeTimer() {
        for (rate in listOf(1.0, 2.0)) for (tailMs in listOf(20, 40)) {
            val r = lastTick(rate, tailMs)
            r.decks.setExternalGain(0.65f)
            r.second.step(tailMs / 1000.0)
            r.first.pause() // Media3 no longer reports isPlaying at STATE_ENDED.
            assertTrue(r.decks.onItemEnded(), "confirmed B: ${tailMs}ms at ${rate}x")
            assertSame(r.second, r.main)
            assertEquals(0.65f, r.main.volume)
            assertEquals(0, r.second.resets)
            r.host.advance(1.0)
            assertEquals(1, r.host.promotions.size)
            assertEquals(1, r.host.prepares.size)
        }
    }

    @Test
    fun lastTickWithoutFreshOutputUsesNormalEndExactlyOnce() {
        val r = lastTick(rate = 2.0, tailMs = 20)
        assertFalse(r.decks.onItemEnded())
        r.second.step(1.0)
        r.host.advance(1.0)
        assertSame(r.first, r.main)
        assertEquals(1, r.second.resets)
        assertTrue(r.host.promotions.isEmpty())
    }

    @Test
    fun lastTickExpiredProbeRejectsEvenAnAdvancedB() {
        val r = lastTick(rate = 1.0, tailMs = 40)
        r.second.step(0.040)
        r.host.nowValue += 1.0 // main-thread delivery of ENDED and timers was delayed
        assertFalse(r.decks.onItemEnded())
        r.host.advance(0.10)
        assertSame(r.first, r.main)
        assertTrue(r.host.promotions.isEmpty())
        assertEquals(1, r.second.resets)
    }

    @Test
    fun lastTickQueueReplacementCannotPromoteStaleB() {
        val r = lastTick(rate = 1.0, tailMs = 40)
        r.second.step(0.020)
        r.host.tracks = listOf(r.host.tracks[0], FakeHost.track("c", 180_000))
        r.decks.onQueueChanged()
        assertFalse(r.decks.onItemEnded())
        r.host.advance(1.0)
        assertSame(r.first, r.main)
        assertTrue(r.host.promotions.isEmpty())
        assertEquals(1, r.second.resets)
    }

    @Test
    fun confirmedBWithThirtyMsOfRealTailDoesNotRestart() {
        for (rate in listOf(1.0, 2.0)) {
            val r = lastTick(rate, tailMs = 80)
            r.first.step(0.050)
            r.second.step(0.050)
            r.host.advance(0.050)
            assertSame(r.second, r.main)
            r.host.elapse(0.016)
            assertTrue(r.main.volume > 0f && r.main.volume < 1f)
            r.host.elapse(0.017)
            assertEquals(1f, r.main.volume)
            assertEquals(0, r.second.resets)
            assertEquals(1, r.host.promotions.size)
        }
    }

    @Test
    fun crossfadeStartsSixSecondsBeforeEndAndSwapsDecks() {
        val r = rig()
        val a = r.main
        val b = r.standby
        r.seekMain(171.0)
        r.run(1.0)
        assertEquals(0, r.host.finishPlays)
        r.seekMain(194.0)
        r.run(0.5)
        assertEquals(1, r.host.finishPlays)
        assertSame(b, r.main)
        assertSame(a, r.standby)
        assertEquals(listOf<DeckPlayer>(b), r.host.promotions)
        assertTrue(b.isPlaying)
        // уходящий дек всё ещё играет и ждёт затухания
        assertTrue(a.isPlaying)
        assertEquals("a", a.ref)
    }

    @Test
    fun fadeFollowsEqualPowerAndReleasesOutgoing() {
        val r = rig(crossfade = 6.0)
        val a = r.main
        val b = r.standby
        r.seekMain(171.0)
        r.run(1.0)
        r.seekMain(194.0)
        r.run(0.5)
        assertSame(b, r.main)
        // середина перекрытия
        r.host.advance(2.5)
        assertEquals(sin(PI / 4), b.volume.toDouble(), 0.12)
        assertEquals(cos(PI / 4), a.volume.toDouble(), 0.12)
        assertTrue(b.volume > 0.3f && a.volume > 0.3f)
        // конец
        r.host.advance(4.0)
        assertEquals(1f, b.volume)
        assertEquals(1, a.resets)
        assertNull(a.ref)
    }

    @Test
    fun notStartedForRepeatOneEndOfTrackOrNoNext() {
        for (case in listOf<FakeHost.() -> Unit>(
            { repeatOne = true },
            { endOfTrack = true },
            { tracks = listOf(tracks[0]) },
        )) {
            val r = rig(configure = case)
            r.seekMain(194.5)
            r.run(2.0)
            assertEquals(0, r.host.finishPlays)
            assertTrue(r.host.promotions.isEmpty())
        }
    }

    @Test
    fun notStartedWhileLoadingCurrent() {
        val r = rig { isLoading = true }
        r.seekMain(194.5)
        r.run(2.0)
        assertTrue(r.host.prepares.isEmpty())
        assertEquals(0, r.host.finishPlays)
    }

    @Test
    fun notStartedUntilStandbyIsReady() {
        val r = rig()
        r.seekMain(171.0)
        r.run(0.5)
        r.standby.isReady = false
        r.seekMain(194.5)
        r.run(1.0)
        assertEquals(0, r.host.finishPlays)
    }

    @Test
    fun spanShrinksForShortNextTrack() {
        // следующий 12 с: перекрытие 6 → 4 с (треть)
        val r = rig { tracks = listOf(FakeHost.track("a", 200_000), FakeHost.track("b", 12_000)) }
        r.seekMain(171.0)
        r.run(0.5)
        r.seekMain(195.0)
        r.run(0.5)
        assertEquals(0, r.host.finishPlays)
        r.seekMain(196.1)
        r.run(0.5)
        assertEquals(1, r.host.finishPlays)
    }

    @Test
    fun startsLaterOnFastRate() {
        val r = rig()
        r.seekMain(171.0)
        r.run(0.5, rate = 2.0)
        // 6 реальных секунд на 2× — 12 секунд трека до конца
        r.seekMain(187.0)
        r.run(0.5, rate = 2.0)
        assertEquals(0, r.host.finishPlays)
        r.seekMain(188.5)
        r.run(0.5, rate = 2.0)
        assertEquals(1, r.host.finishPlays)
    }

    @Test
    fun failedPrepareResetsStandbyAndRetriesAfterFiveSeconds() {
        val r = rig { prepareOk = false }
        r.seekMain(171.0)
        r.run(0.5)
        assertEquals(1, r.host.prepares.size)
        assertEquals(1, r.second.resets)
        r.run(3.0)
        assertEquals(1, r.host.prepares.size)
        r.host.prepareOk = true
        r.run(3.0)
        assertEquals(2, r.host.prepares.size)
    }

    @Test
    fun modeChangeDropsPreparedAndAsksServiceToResync() {
        val r = rig()
        r.seekMain(171.0)
        r.run(0.5)
        val before = r.host.resyncs
        r.host.crossfadeSec = 0.0
        r.run(0.5)
        assertEquals(before + 1, r.host.resyncs)
        assertEquals(1, r.second.resets)
        assertNull(r.second.ref)
    }

    @Test
    fun queueChangeDropsPreparedWhenNextChanged() {
        val r = rig()
        r.seekMain(171.0)
        r.run(0.5)
        assertNotNull(r.second.ref)
        r.decks.onQueueChanged()
        assertEquals("b", r.second.ref)
        r.host.tracks = listOf(r.host.tracks[0], FakeHost.track("c", 100_000))
        r.decks.onQueueChanged()
        assertNull(r.second.ref)
    }

    @Test
    fun replacingNextWhilePreparingNeverPromotesOldAudioUnderNewTitle() {
        for (oldFirst in listOf(true, false)) {
            val r = rig()
            val old = CompletableDeferred<Unit>()
            val fresh = CompletableDeferred<Unit>()
            r.host.pending.putAll(mapOf("b" to old, "c" to fresh))
            r.seekMain(182.0)
            r.decks.tick(1.0, false)
            assertEquals(listOf("b"), r.host.prepares.map { it.track.ref })
            r.host.tracks = listOf(r.host.tracks[0], FakeHost.track("c", 180_000), r.host.tracks[1])
            r.decks.onQueueChanged()
            r.decks.tick(1.0, false)
            if (oldFirst) old.complete(Unit)
            fresh.complete(Unit)
            r.seekMain(195.0)
            r.decks.tick(1.0, false)
            if (!oldFirst) old.complete(Unit)
            assertSame(r.first, r.main, "prepared media alone must not promote the next deck")
            assertEquals(1f, r.first.volume)
            r.run(0.15)
            assertEquals("c", r.host.currentTrack?.ref)
            assertEquals("c", r.main.ref)
            assertEquals(1, r.host.promotions.size)
        }
    }

    @Test
    fun appendBehindNextPreservesAlreadyPendingPreload() {
        val r = rig()
        val pending = CompletableDeferred<Unit>()
        r.host.pending["b"] = pending
        r.seekMain(182.0)
        r.decks.tick(1.0, false)
        r.host.tracks += FakeHost.track("c", 180_000)
        r.decks.onQueueChanged()
        r.decks.tick(1.0, false)
        pending.complete(Unit)
        r.seekMain(195.0)
        r.decks.tick(1.0, false)
        assertEquals(listOf("b"), r.host.prepares.map { it.track.ref })
        assertSame(r.first, r.main)
        r.run(0.15)
        assertEquals("b", r.main.ref)
    }

    @Test
    fun sleepEndOfTrackDropsPreparedAndSilencesOutgoing() {
        val r = rig()
        r.seekMain(171.0)
        r.run(0.5)
        r.seekMain(194.5)
        r.run(0.5)
        val old = r.standby
        assertTrue(old.isPlaying)
        r.host.endOfTrack = true
        r.decks.onSleepEndOfTrack()
        assertEquals(1, old.resets)
        assertNull(old.ref)
    }
}

class ServiceDecksCancelTest {
    private fun midFade(): Rig {
        val r = Rig { crossfadeSec = 6.0 }
        r.seekMain(171.0)
        r.run(0.5)
        r.seekMain(194.0)
        r.run(0.5)
        r.host.advance(1.0)
        return r
    }

    @Test
    fun seekDuringFadeSilencesOutgoingAndRestoresVolume() {
        val r = midFade()
        val outgoing = r.standby
        assertTrue(outgoing.isPlaying)
        r.decks.onSeek(40_000)
        assertEquals(1, outgoing.resets)
        assertEquals(1f, r.main.volume)
        // фейд больше не трогает громкость
        r.main.volume = 0.7f
        r.host.advance(1.0)
        assertEquals(0.7f, r.main.volume)
    }

    @Test
    fun seekReanchorsDspOfMainDeckOnly() {
        val r = midFade()
        val outgoing = r.standby
        r.decks.onSeek(73_500)
        assertEquals(listOf(73_500L), r.main.anchors)
        assertTrue(outgoing.anchors.isEmpty())
    }

    @Test
    fun transientFocusLossWhilePlayIsRequestedSilencesOutgoing() {
        val r = midFade()
        val outgoing = r.standby
        assertTrue(outgoing.isPlaying)
        r.decks.onTransportChanged(playWhenReady = true, suppressed = true)
        assertNull(outgoing.ref)
        assertEquals(1f, r.main.volume)
        r.decks.onTransportChanged(playWhenReady = false, suppressed = false)
        assertNull(outgoing.ref)
    }

    @Test
    fun pauseDuringFadeSilencesOutgoing() {
        val r = midFade()
        val outgoing = r.standby
        r.decks.onPause()
        assertEquals(1, outgoing.resets)
        assertNull(outgoing.ref)
    }

    @Test
    fun immediateResumeAfterInterruptedCrossfadeUsesTheWholeExternalGain() {
        val r = midFade()
        r.decks.setExternalGain(0.65f)
        assertTrue(r.main.volume < 0.65f)
        r.main.pause()
        r.decks.onPause()
        assertTrue(r.main.isPaused, "restoring gain must not issue play")
        assertNull(r.standby.ref)
        r.main.play()
        r.decks.onResume()
        assertEquals(0.65f, r.main.volume, "the only remaining deck must not fade up from near-silence")
        r.host.advance(1.0)
        assertEquals(0.65f, r.main.volume)
    }

    @Test
    fun loadCurrentResetsEverythingSecond() {
        val r = midFade()
        val outgoing = r.standby
        r.decks.onLoadCurrent()
        assertEquals(1, outgoing.resets)
        assertEquals(1f, r.main.volume)
        assertEquals(BlendPhase.IDLE, r.decks.blend.phase)
    }

    @Test
    fun nextAndItemEndedAreNotHandledWithoutBlend() {
        val r = Rig { crossfadeSec = 6.0 }
        assertFalse(r.decks.onNext())
        assertFalse(r.decks.onItemEnded())
    }

    @Test
    fun errorOnPreparedStandbyDropsItAndWaitsBeforeRetry() {
        val r = Rig { crossfadeSec = 6.0 }
        r.seekMain(171.0)
        r.run(0.5)
        val standby = r.standby
        assertTrue(r.decks.onDeckError(standby))
        assertNull(standby.ref)
        r.run(2.0)
        assertEquals(1, r.host.prepares.size)
        r.run(4.0)
        assertEquals(2, r.host.prepares.size)
    }

    @Test
    fun errorOnMainDeckIsNotHandled() {
        val r = Rig { crossfadeSec = 6.0 }
        assertFalse(r.decks.onDeckError(r.main))
    }

    @Test
    fun releaseStopsFadeTimer() {
        val r = midFade()
        r.decks.release()
        val volume = r.main.volume
        r.host.advance(1.0)
        assertEquals(volume, r.main.volume)
    }
}

class ServiceDecksVolumeTest {
    private fun startFade(): Rig {
        val r = Rig { crossfadeSec = 6.0 }
        r.seekMain(171.0)
        r.run(0.5)
        r.seekMain(194.0)
        r.run(0.5)
        return r
    }

    @Test
    fun externalGainSetsMainVolumeWhenNoFade() {
        val r = Rig { crossfadeSec = 6.0 }
        r.decks.setExternalGain(0.4f)
        assertEquals(0.4f, r.main.volume)
        r.decks.setExternalGain(1f)
        assertEquals(1f, r.main.volume)
    }

    @Test
    fun sleepFadeDuringCrossfadeMultipliesFade() {
        val r = startFade()
        val incoming = r.main
        val outgoing = r.standby
        r.host.advance(2.5)
        r.decks.setExternalGain(0.5f)
        // сразу после записи сна громкость = фейд × сон, а не затёртая сном
        val t = 2.5 / 6.0
        assertEquals(CrossfadeMath.crossIn(t) * 0.5, incoming.volume.toDouble(), 0.05)
        assertEquals(CrossfadeMath.crossOut(t) * 0.5, outgoing.volume.toDouble(), 0.05)
        // и дальше тик фейда не сбрасывает сон
        r.host.advance(1.0)
        val t2 = 3.5 / 6.0
        assertEquals(CrossfadeMath.crossIn(t2) * 0.5, incoming.volume.toDouble(), 0.05)
        // после фейда остаётся только сон
        r.host.advance(4.0)
        assertEquals(0.5f, incoming.volume)
    }

    @Test
    fun externalGainDuringFadeKeepsSingleFadeTimer() {
        val r = startFade()
        assertEquals(1, r.host.activeTimers)
        repeat(5) { r.decks.setExternalGain(0.5f - it * 0.05f) }
        assertEquals(1, r.host.activeTimers)
        r.host.advance(0.5)
        assertEquals(1, r.host.activeTimers)
    }

    @Test
    fun seekDuringFadeKeepsExternalGain() {
        val r = startFade()
        r.decks.setExternalGain(0.3f)
        r.decks.onSeek(40_000)
        assertEquals(0.3f, r.main.volume)
    }

    @Test
    fun blendPromoteKeepsExternalGain() {
        val r = Rig {
            blendOn = true
            tracks = listOf(FakeHost.track("a", 122_000), FakeHost.track("b", 122_000))
        }
        r.decks.setExternalGain(0.6f)
        assertEquals(0.6f, r.main.volume)
        assertEquals(0.6f, r.decks.externalGain)
    }

    @Test
    fun fastTickOnlyWhileOverlapRunsOrIsAboutToStart() {
        val r = Rig { crossfadeSec = 6.0 }
        assertFalse(r.decks.needsFastTick(1.0))
        r.seekMain(171.0)
        r.run(0.5)
        // подготовлен, но до перекрытия ещё далеко
        assertFalse(r.decks.needsFastTick(1.0))
        // за секунду до старта (6 с + 1 с запаса)
        r.seekMain(193.5)
        assertTrue(r.decks.needsFastTick(1.0))
        // перекрытие идёт
        r.seekMain(194.0)
        r.run(0.5)
        assertTrue(r.decks.needsFastTick(1.0))
        // кончилось
        r.host.advance(7.0)
        assertFalse(r.decks.needsFastTick(1.0))
    }

    @Test
    fun noFastTickWithoutPreparedNextOrWithRepeatOne() {
        val r = Rig { crossfadeSec = 6.0; repeatOne = true }
        r.seekMain(195.0)
        assertFalse(r.decks.needsFastTick(1.0))
    }
}

class ServiceDecksBlendTest {
    private val analyses: Map<String, BlendAnalysis> = mapOf(
        "a" to BlendFixtures.track("a"),
        "b" to BlendFixtures.track("b"),
    )

    private fun rig(): Rig = Rig {
        blendOn = true
        tracks = listOf(FakeHost.track("a", 122_000), FakeHost.track("b", 122_000))
        analyses = this@ServiceDecksBlendTest.analyses
    }

    @Test
    fun noFallbackCrossfadeOverProtectedPause() {
        val r = rig()
        val a = analyses.getValue("a").copy(sections = listOf(
            BlendSection(55, BlendSectionRole.BREAK, 0.8), BlendSection(63, BlendSectionRole.OUTRO, 0.8),
        ))
        r.host.analyses = analyses + ("a" to a)
        r.main.durationMs = 122_000
        r.seekMain(114.0)
        r.run(1.0)
        assertTrue(r.decks.blend.preservesPauseFor("a", "b"))
        assertEquals(PlainReason.Pause, r.decks.snapshot().plainReason("a", "b"))
        assertNull(r.decks.snapshot().plainReason("a", "c"))
        assertFalse(r.decks.blend.preservesPauseFor("a", "c"))
        r.seekMain(119.0)
        r.run(0.5)
        assertTrue(r.host.prepares.isEmpty())
        assertTrue(r.host.promotions.isEmpty())
        assertTrue(r.main.isPlaying)
    }

    private fun loadedForBlend(r: Rig) {
        r.main.durationMs = 122_000
        r.seekMain(30.0)
        var guard = 0
        while (r.host.prepares.isEmpty() && guard++ < 400) {
            r.main.timeSec += 0.5
            r.run(0.5)
        }
    }

    /** Дек B уже получил play, но остался в буферизации. Важно не запустить его повторно через кроссфейд. */
    private fun bufferingAfterPlay(): Rig = rig().also { r ->
        loadedForBlend(r)
        r.second.frozen = true
        var steps = 0
        while (!r.second.isPlaying && steps++ < 250) r.run(STEP)
        assertTrue(r.second.isPlaying)
        assertEquals(0f, r.second.outputVolume)
        r.second.isReady = false
        r.second.suppressed = true
        r.second.timeSec = 0.5
        assertTrue(r.host.lines.any { "TRANSITION_SECOND_DECK_STARTED" in it })
    }

    @Test
    fun delayedDjTickReleasesBufferingBAndLetsAReachNormalEnd() {
        val r = bufferingAfterPlay()
        val start = r.first.positionMs
        // Один опоздавший callback вместо регулярных тиков, как на загруженном устройстве.
        r.first.step(1.087)
        r.host.elapse(1.087)
        assertTrue(r.first.positionMs > start)
        assertTrue(r.decks.blend.failedOutputFor("a", "b"))
        assertEquals(PlainReason.Output, r.decks.snapshot().plainReason("a", "b"))
        assertNull(r.decks.snapshot().plainReason("a", "c"))
        assertEquals(BlendPhase.FALLBACK, r.decks.blend.phase)
        assertTrue(r.first.isPlaying)
        assertEquals(1f, r.first.outputVolume)
        assertFalse(r.decks.holdingRate)
        assertNull(r.second.ref)
        assertTrue(r.second.isPaused)
        r.second.suppressed = false
        r.second.frozen = false
        r.run((r.first.durationMs - r.first.positionMs) / 1000.0)
        assertEquals(1, r.host.prepares.size)
        assertEquals(1, r.host.lines.count { "TRANSITION_FAILED" in it && "нет_вывода_B" in it })
        assertSame(r.first, r.main)
        assertTrue(r.first.isPlaying)
        assertEquals(0, r.host.finishPlays)
        assertTrue(r.host.promotions.isEmpty())
        assertEquals("b", r.host.upcoming?.ref)
        assertFalse(r.decks.onItemEnded(), "После конца A сервис должен открыть B обычным путём")
        r.host.index++
        r.decks.onLoadCurrent()
        assertFalse(r.decks.blend.failedOutputFor("a", "b"))
        assertEquals(0, r.host.activeTimers)
    }

    @Test
    fun endBeforeDelayedDjTickCancelsThePendingConfirmation() {
        val r = bufferingAfterPlay()
        r.first.timeSec = r.first.durationMs / 1000.0
        assertFalse(r.decks.onItemEnded())
        r.host.advance(2.0)
        assertTrue(r.decks.blend.failedOutputFor("a", "b"))
        assertEquals(PlainReason.Output, r.decks.snapshot().plainReason("a", "b"))
        assertNull(r.decks.snapshot().plainReason("a", "c"))
        assertEquals(1, r.host.lines.count { "TRANSITION_FAILED" in it })
        assertTrue(r.host.promotions.isEmpty())
        assertEquals(0, r.host.finishPlays)
        assertTrue(r.second.isPaused)
        assertNull(r.second.ref)
        assertEquals(0, r.host.activeTimers)
    }

    @Test
    fun djStandbyInheritsExistingSleepGainEvenIfLoadingFinishesLater() {
        val r = rig()
        val gate = CompletableDeferred<Unit>()
        r.host.pending["b"] = gate
        loadedForBlend(r)
        r.decks.setExternalGain(0f)
        gate.complete(Unit)
        assertEquals("b", r.standby.ref)
        assertEquals(0f, r.main.volume)
        assertEquals(0f, r.standby.volume, "loading B must not bring a muted mix back to full volume")
        var steps = 0
        while (r.decks.blend.phase != BlendPhase.RUNNING && steps++ < 250) r.run(0.05)
        assertEquals(BlendPhase.RUNNING, r.decks.blend.phase)
        assertTrue(r.standby.isPlaying)
        assertEquals(0f, r.standby.outputVolume, "a valid PCM probe must not override external mute")
    }

    @Test
    fun standbyWaitsForAudiblePrimaryAfterFocusLossAndManualPause() {
        val r = rig()
        loadedForBlend(r)
        var steps = 0
        while (r.decks.blend.phase != BlendPhase.RUNNING && steps++ < 250) r.run(0.05)
        assertEquals(BlendPhase.RUNNING, r.decks.blend.phase)
        assertTrue(r.standby.isPlaying)
        // При временной потере фокуса Media3 сохраняет playWhenReady = true.
        r.main.suppressed = true
        r.decks.onPause()
        assertTrue(r.standby.isPaused)
        val pausedAt = r.standby.positionMs
        r.decks.onResume()
        assertTrue(r.standby.isPaused, "У второго дека нет собственного аудиофокуса")
        r.main.pause()
        r.decks.onPause()
        r.main.suppressed = false
        r.decks.onResume()
        r.host.advance(2.0) { r.standby.step(STEP) }
        assertTrue(r.standby.isPaused, "Возврат фокуса не отменяет ручную паузу")
        assertEquals(pausedAt, r.standby.positionMs)
        assertTrue(r.host.promotions.isEmpty())
        r.main.play()
        r.decks.onResume()
        assertTrue(r.standby.isPlaying)
        assertEquals(0f, r.standby.outputVolume)
        r.run(0.35)
        assertTrue(r.standby.outputVolume > 0f)
    }

    @Test
    fun changingExternalGainDuringDjControlsBothDecks() {
        val r = rig()
        loadedForBlend(r)
        assertEquals("b", r.standby.ref)
        var steps = 0
        while (!r.standby.isPlaying && steps++ < 250) r.run(0.05)
        assertTrue(r.standby.isPlaying)
        assertEquals(0f, r.standby.outputVolume)
        r.decks.setExternalGain(0.25f)
        assertEquals(0.25f, r.main.volume)
        assertEquals(0.25f, r.standby.volume)
        assertEquals(0f, r.standby.outputVolume, "gain changes do not bypass the fresh-output gate")
        r.run(0.30)
        assertEquals(0.25f, r.standby.outputVolume)
    }

    @Test
    fun noRemainingMomentStartsNormalCrossfadeWithoutAnotherServiceTick() {
        val r = rig()
        r.main.durationMs = 122_000
        r.seekMain(121.5)
        r.decks.tick(1.0, false)
        assertEquals(1, r.host.prepares.size, "with only 500 ms left the fallback must start in this tick")
        r.run(0.16)
        assertSame(r.second, r.main)
        assertEquals(1, r.host.promotions.size)
    }

    @Test
    fun planningPublishesTheActualQueuePairBeforePreroll() {
        val r = rig()
        r.main.durationMs = 122_000
        r.seekMain(20.0)
        r.decks.tick(1.0, false)
        assertEquals("b", r.host.states.lastOrNull()?.next?.to)
        assertEquals(BlendPhase.PLANNED, r.host.states.last().phase)
        assertTrue(r.host.prepares.isEmpty())
        val publications = r.host.states.size
        repeat(5) { r.decks.tick(1.0, false) }
        assertEquals(publications, r.host.states.size, "an unchanged plan needs no new UI event")
    }

    @Test
    fun missedMomentIsVisibleForThisPairAndNeverCarriedToAnotherPair() {
        val r = rig()
        r.main.durationMs = 122_000
        r.seekMain(121.5)
        r.decks.tick(1.0, false)
        assertTrue(r.host.states.lastOrNull()?.failed == true)
        r.host.tracks = listOf(r.host.tracks[0], FakeHost.track("c", 122_000))
        r.decks.onQueueChanged()
        assertFalse(r.host.states.last().failed, "the previous pair's failure must disappear even with no ticker")
    }

    @Test
    fun cancelledDjReleaseCannotClearReadyReplacement() = checkCancelledDj(slowSource = false, slowBuffer = false)

    @Test
    fun cancelledDjReleaseCannotClearBufferingReplacement() = checkCancelledDj(slowSource = false, slowBuffer = true)

    @Test
    fun cancelledDjFadeCanFinishWhileReplacementIsResolving() = checkCancelledDj(slowSource = true, slowBuffer = false)

    private fun checkCancelledDj(slowSource: Boolean, slowBuffer: Boolean) {
        val r = rig()
        loadedForBlend(r)
        assertEquals("b", r.standby.ref)
        val gate = CompletableDeferred<Unit>()
        if (slowSource) r.host.pending["c"] = gate
        if (slowBuffer) r.host.buffering["c"] = gate
        // У C нет анализа: после отмены DJ тот же дек нужен обычному кроссфейду.
        r.host.tracks = listOf(r.host.tracks[0], FakeHost.track("c", 122_000))
        r.decks.onQueueChanged()
        r.seekMain(100.0)
        r.decks.tick(1.0, false)
        assertEquals("c", r.host.prepares.last().track.ref)
        if (slowSource) {
            r.host.advance(0.20)
            assertEquals("b", r.standby.ref, "пока ищется источник C, B может дозвучать")
            r.host.advance(0.15)
            assertNull(r.standby.ref, "старый B не остается в деке после затухания")
            gate.complete(Unit)
        }
        assertEquals("c", r.standby.ref)
        assertEquals(!slowBuffer, r.standby.isReady)
        val resetCount = r.standby.resets
        r.host.advance(0.35)
        assertEquals(resetCount, r.standby.resets, "старый таймер не должен сбрасывать новый C")
        assertEquals("c", r.standby.ref)
        if (slowBuffer) gate.complete(Unit)
        r.seekMain(118.0)
        r.decks.tick(1.0, false)
        assertSame(r.first, r.main, "a surviving replacement must still pass the fresh output probe")
        r.run(0.15)
        assertSame(r.second, r.main)
        assertEquals("c", r.host.currentTrack?.ref)
        assertEquals("c", r.main.ref)
        assertTrue(r.main.isPlaying)
    }

    @Test
    fun blendLoadsNextIntoStandbyAtPlannedPositionWithoutCrossfade() {
        val r = rig()
        loadedForBlend(r)
        val p = r.host.prepares.firstOrNull()
        assertNotNull(p)
        assertSame(r.second, p.deck)
        assertEquals("b", p.track.ref)
        // B стоит там, где по плану входит в перекрытие, а не с нуля или как у кроссфейда
        assertEquals(0L, p.startMs)
        assertEquals(0, r.host.finishPlays)
        assertEquals(listOf(true), r.host.holds.take(1))
    }

    @Test
    fun blendIsNotTakenWithoutNextAndHoldsRateOnlyWhenActive() {
        val r = Rig {
            blendOn = true
            tracks = listOf(FakeHost.track("a", 122_000))
            analyses = this@ServiceDecksBlendTest.analyses
        }
        r.main.durationMs = 122_000
        r.seekMain(60.0)
        r.run(2.0)
        assertTrue(r.host.prepares.isEmpty())
        assertTrue(r.host.holds.isEmpty())
        assertFalse(r.decks.snapshot().active)
    }

    /** Гоним переход до конца: A освобождается тишиной и паузой раньше, чем цепочка уходит в обход. */
    private fun runWholeBlend(): Rig {
        val r = rig()
        runWholeBlendOn(r)
        return r
    }

    private fun runWholeBlendOn(r: Rig): List<String> {
        loadedForBlend(r)
        var guard = 0
        while (r.host.promotions.isEmpty() && guard++ < 600) r.run(0.25)
        assertEquals(1, r.host.promotions.size, "переход не дошёл до промоута")
        guard = 0
        while (r.decks.blend.phase != BlendPhase.IDLE && guard++ < 600) r.run(0.25)
        r.run(1.0)
        return r.host.lines
    }

    @Test
    fun releasedDeckGoesSilentAndPausedBeforeChainBypass() {
        val r = runWholeBlend()
        // A — тот, что был главным (first): тишина и пауза, потом обход цепочки, потом сброс
        val calls = r.first.calls
        val silent = calls.lastIndexOf("volume=0.0")
        assertTrue(silent >= 0, "$calls")
        val tail = calls.drop(silent)
        assertEquals(listOf("volume=0.0", "pause", "blendStart:false"), tail.take(3), "$calls")
        assertTrue("reset" in tail.drop(3))
    }

    @Test
    fun transitionLinesShareOneIdAndCarryDecksSnapshot() {
        val r = runWholeBlend()
        val lines = r.host.lines
        assertTrue(lines.isNotEmpty())
        assertTrue(lines.all { it.startsWith("BLEND ") }, "$lines")
        val ids = lines.map { Regex("id=(t\\d+-[0-9a-f]{4}) ").find(it)?.groupValues?.get(1) }.toSet()
        assertEquals(1, ids.size, "$ids")
        val names = lines.map { it.split(' ')[1] }
        assertEquals("TRANSITION_STARTED", names.first())
        assertEquals("TRANSITION_COMPLETED", names.last { it.startsWith("TRANSITION_") })
        val order = listOf(
            "PROMOTE_STARTED", "PROMOTE_NEW_DECK_ACTIVATED", "PROMOTE_PRIMARY_DECK_SWITCHED",
            "PROMOTE_OLD_DECK_STOPPED", "PROMOTE_OLD_DECK_RELEASED", "PROMOTE_COMPLETED", "TRANSITION_COMPLETED",
        )
        val found = order.map { n -> names.indexOf(n).also { assertTrue(it >= 0, "$n: $names") } }
        assertEquals(found.sorted(), found, "$names")
        // снимок: оба дека, источник по префиксу, bpm из анализа, active меняется после передачи
        val switched = lines.first { " PROMOTE_PRIMARY_DECK_SWITCHED " in it }
        assertTrue("active=A→B" in switched, switched)
        assertTrue("bpm=128.0" in switched && "rate=" in switched && "vol=" in switched && "state=" in switched, switched)
        val released = lines.first { " PROMOTE_OLD_DECK_RELEASED " in it }
        assertTrue("A: \"a\" — x [a]" in released, released)
        assertTrue("state=released" in released, released)
        // токенов и ссылок потока в строке нет
        assertTrue(lines.none { "http" in it })
    }

    /** Сбросы цепочки между переходами не наблюдались и копились: первый тик перехода не пишет чужой `AUDIO_GRAPH_RESET`. */
    @Test
    fun resetsBeforeTransitionDoNotShowAsGraphResetOnFirstTick() {
        val r = rig()
        r.first.graphResets = 3
        r.second.graphResets = 2
        val whole = runWholeBlendOn(r)
        assertTrue(whole.none { " AUDIO_GRAPH_RESET " in it }, "$whole")
    }

    /** Сброс посреди перехода — пишется (счётчик после `TRANSITION_STARTED` не глушится). */
    @Test
    fun resetsDuringTransitionAreStillReported() {
        val r = rig()
        loadedForBlend(r)
        assertTrue(r.host.lines.any { " TRANSITION_STARTED " in it })
        r.first.graphResets = 2
        r.run(0.5)
        assertTrue(r.host.lines.any { " AUDIO_GRAPH_RESET " in it && "deck=A resets=2" in it }, "${r.host.lines}")
    }

    /**
     * Сведение выключили (в том числе дистанционно) посреди RUNNING: перекрытие остаётся, пока переход идёт, — подгрузка
     * в `syncMode` не сбрасывается; режим переключается после конца перехода.
     */
    @Test
    fun disablingBlendMidRunningKeepsPreloadUntilTransitionEnds() {
        val r = rig()
        loadedForBlend(r)
        var guard = 0
        while (r.decks.blend.phase != BlendPhase.RUNNING && guard++ < 600) r.run(0.25)
        assertEquals(BlendPhase.RUNNING, r.decks.blend.phase)
        assertTrue(r.decks.overlapActive)
        val resyncs = r.host.resyncs
        r.host.blendOn = false
        r.run(0.5)
        assertTrue(r.decks.overlapActive, "переход идёт — перекрытие держится")
        assertTrue(r.decks.overlapSec > 0)
        assertEquals(resyncs, r.host.resyncs, "подгрузка не сбрасывается")
        assertEquals(BlendPhase.RUNNING, r.decks.blend.phase)

        guard = 0
        while (r.decks.blend.phase != BlendPhase.IDLE && guard++ < 600) r.run(0.25)
        assertEquals(1, r.host.promotions.size, "переход доигран")
        r.run(1.0)
        assertFalse(r.decks.overlapActive, "после конца перехода режим переключился")
        assertEquals(0.0, r.decks.overlapSec)
        assertTrue(r.host.resyncs > resyncs, "режим сменился — подгрузка пересчитана")
    }

    @Test
    fun repeatOneSkipsBlend() {
        val r = rig()
        r.host.repeatOne = true
        r.main.durationMs = 122_000
        r.seekMain(60.0)
        r.run(3.0)
        assertTrue(r.host.prepares.isEmpty())
        assertEquals(BlendPhase.IDLE, r.decks.blend.phase)
    }

    @Test
    fun futureMomentSnapshotEnablesRealActionsAndPreviewRetainsExactPlan() {
        val r = rig()
        r.seekMain(40.0)
        r.run(0.5)
        val snapshot = r.decks.snapshot()
        val original = assertNotNull(snapshot.next)
        assertTrue(snapshot.canChooseMoment)
        assertTrue(snapshot.canPreview)
        assertTrue(r.decks.another(original))
        val selected = assertNotNull(r.decks.snapshot().next)
        assertTrue(selected != original)
        assertFalse(r.decks.another(original))
        assertTrue(r.decks.preview(selected, r.main.durationMs) { target ->
            r.seekMain(target / 1000.0)
            r.decks.onSeek(target)
        })
        r.run(0.05)
        assertEquals(selected.plan, assertNotNull(r.decks.snapshot().next).plan)
        assertFalse(r.decks.snapshot().canPreview)
    }

    @Test
    fun futureMomentRejectsStalePairAndDoesNotSaveDelayedSeekReservation() {
        val r = rig()
        r.seekMain(40.0)
        r.run(0.5)
        val selected = assertNotNull(r.decks.snapshot().next)
        var target = -1L
        assertTrue(r.decks.preview(selected, r.main.durationMs) { target = it })
        r.host.index = 1
        r.decks.onQueueChanged()
        assertFalse(r.decks.preview(selected, r.main.durationMs) { error("stale command sought") })
        assertFalse(r.decks.another(selected))
        assertTrue(target >= 0)
        r.decks.onSeek(target)
        assertFalse(r.decks.snapshot().canChooseMoment)
        assertFalse(r.decks.snapshot().canPreview)
    }

    @Test
    fun snapshotReflectsSettings() {
        val r = rig()
        val s = r.decks.snapshot()
        assertTrue(s.on)
        assertEquals(BlendPhase.IDLE, s.phase)
        assertFalse(s.failed)
    }
}

class DecksPrefsTest {
    private fun prefs(vararg pairs: Pair<String, Any?>) = DecksPrefs { key -> pairs.toMap()[key] }

    @Test
    fun defaultsAreOff() {
        val p = prefs()
        assertFalse(p.blendEnabled)
        assertEquals(0.0, p.crossfadeSec)
    }

    @Test
    fun readsBlendAndClampsCrossfade() {
        assertTrue(prefs("audio.blend" to true).blendEnabled)
        assertEquals(5.0, prefs("audio.crossfade" to 5).crossfadeSec)
        assertEquals(12.0, prefs("audio.crossfade" to 40.0).crossfadeSec)
        assertEquals(0.0, prefs("audio.crossfade" to -3).crossfadeSec)
        assertEquals(7.0, prefs("audio.crossfade" to "7").crossfadeSec)
        assertEquals(0.0, prefs("audio.crossfade" to "много").crossfadeSec)
    }
}
