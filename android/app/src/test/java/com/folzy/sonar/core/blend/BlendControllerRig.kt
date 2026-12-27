package com.folzy.sonar.core.blend

import kotlin.math.max
import kotlin.math.roundToInt

// Стенд для тестов контроллера сведения — порт приватных `FakeTimer` / `FakeDeck` / `Rig` из
// `ios/SonarTests/BlendControllerTests.swift`; менять во всех местах. Время ручное: шаг 50 мс, таймеры срабатывают
// из `advance`, дека и плеера нет.

const val RIG_STEP = 0.05

class RigTimeout : Exception("не дождались условия")

private class FakeTimer(private val onCancel: () -> Unit) : BlendTimer {
    override fun cancel() = onCancel()
}

/** Дек с ручками сведения: время файла идёт только при игре, кривые — по времени файла, рампы — всегда. */
class FakeDeck : BlendDeckControl {
    /** Перемотка как у медленного плеера: время стоит столько секунд после записи (0 — мгновенная). */
    var seekFreezeSec = 0.0
    var seeks = 0
        private set
    private var time = 0.0
    private var frozen = 0.0

    /** Время файла стоит столько секунд, хотя дек играет (буфер сети): остановка для `DECK_STALL`. */
    var stallSec = 0.0
    var hasPcm = true

    override var currentTime: Double
        get() = time
        set(value) {
            time = value
            seeks += 1
            frozen = seekFreezeSec
        }

    override var rate: Double = 1.0
        set(value) {
            field = value
            rateWrites += 1
        }

    /** Сколько раз скорость писали (в том числе тем же значением). */
    var rateWrites = 0
        private set

    /** Цели перемоток через `blendSeek` (с провалом громкости), с. */
    val seekTargets = ArrayList<Double>()
    override var preservesPitch = true

    /** Свой тон (множитель частоты) и что стояло в момент `play()`: B должен получить его до старта, пока тихий. */
    override var ownPitchRatio = 1.0
    var pitchAtPlay: Double? = null
        private set
    var preservesPitchAtPlay: Boolean? = null
        private set

    override var isPaused = true
        private set
    var shift = 1.0
        private set
    val ramps = ArrayList<BlendRamp>()
    private val automation = BlendDeckAutomation()

    val gain: Double get() = automation.current.gain

    override fun play() {
        if (pitchAtPlay == null) {
            pitchAtPlay = ownPitchRatio
            preservesPitchAtPlay = preservesPitch
        }
        isPaused = false
    }

    private var overlappedAt = Double.POSITIVE_INFINITY

    override fun playForOverlap(ref: String, startSec: Double?) {
        startSec?.let { currentTime = it }
        overlappedAt = currentTime
        play()
    }

    override fun overlapOutputReady(ref: String): Boolean =
        !isPaused && hasPcm && currentTime - overlappedAt >= 0.012

    override fun unmuteOverlap() = Unit

    override fun pause() {
        isPaused = true
    }

    override fun blendStart(program: BlendDeckProgram?, echoDelaySec: Double) {
        automation.start(program)
        // как у настоящего дека: новая программа сразу со своего значения, B не хлопает на старте
        automation.step(currentTime * 1000, 0.0)
    }

    override fun blendRamp(ramp: BlendRamp) {
        ramps.add(ramp)
        automation.enqueue(ramp)
    }

    override fun blendShift(ratio: Double) {
        shift = ratio
    }

    override fun blendSeek(toSec: Double) {
        seekTargets.add(toSec)
        currentTime = toSec
        overlappedAt = currentTime
    }

    fun tick(dt: Double) {
        if (stallSec > 0) {
            stallSec = max(0.0, stallSec - dt)
        } else if (frozen > 0) {
            frozen = max(0.0, frozen - dt)
        } else if (!isPaused) {
            time += dt * rate
        }
        automation.step(currentTime * 1000, dt)
    }
}

data class RigSetup(
    val type: BlendType = BlendType.BASS,
    val timing: BlendTiming = BlendTiming.Auto,
    val cutSec: Double = 16.0,
    val lengthSec: Double = 10.0,
    val tempoTarget: BlendFixedTempoTarget? = null,
    val loadDelaySec: Double = 0.0,
    val bpmA: Double = 128.0,
    val bpmB: Double = 128.0,
    /** Громкость B, LUFS (у A −10): разница даёт поправку громкости B. */
    val loudB: Double = -10.0,
    /** Тональность B (у A — 0): другая даёт сдвиг тона, который снимается после перехода. */
    val keyB: Int = 0,
)

class Promoted(val deck: FakeDeck, val listenedMs: Double)

/** Событие перехода (`blendEvent`): имя, поля и ID перехода на момент события. */
class RigEvent(val name: String, val extra: String, val id: String)

/** Плеер и часы вокруг контроллера: A играет трек `a`, следующий — `b`. */
class Rig(private val setup: RigSetup = RigSetup()) : BlendHost {
    private val analyses = mutableMapOf(
        "a" to BlendFixtures.track("a", bpm = setup.bpmA),
        "b" to BlendFixtures.track("b", bpm = setup.bpmB, key = setup.keyB, loudness = setup.loudB),
    )
    val deckA = FakeDeck()
    val loaded = ArrayList<FakeDeck>()
    val held = ArrayList<Boolean>()
    var loads = 0
        private set

    /** Сколько раз контроллер позвал журнал перехода (по разу за тик). */
    var traces = 0
        private set
    val promoted = ArrayList<Promoted>()
    val released = ArrayList<FakeDeck>()

    /** События перехода по порядку. */
    val events = ArrayList<RigEvent>()

    /** Имена событий и отпускания деков (`release:A` / `release:B`) в том порядке, в каком они пришли. */
    val timeline = ArrayList<String>()
    var enabled = true

    /** Как `remoteFlags.isOff("blend")` у хоста плеера. */
    var remotelyOff = false
    var nextRef: String? = "b"
    val ctl: BlendController
    private var ticks = 0
    private val timers = LinkedHashMap<Int, Pair<Double, () -> Unit>>()
    private var timerSeq = 0
    private var currentDeck: FakeDeck = deckA

    init {
        deckA.play()
        ctl = BlendController(this)
    }

    val durMs: Double get() = analyses.getValue("a").durationMs
    val deckB: FakeDeck? get() = loaded.firstOrNull()
    val bPlaying: Boolean get() = deckB?.let { !it.isPaused } ?: false

    // MARK: BlendHost

    override fun now(): Double = ticks.toDouble() * RIG_STEP

    override fun after(sec: Double, run: () -> Unit): BlendTimer {
        timerSeq += 1
        val id = timerSeq
        timers[id] = (now() + sec) to run
        return FakeTimer { timers.remove(id) }
    }

    /** Правка настроек поверх [setup] (сменили настройку на ходу). */
    var editSettings: (BlendSettings) -> BlendSettings = { it }

    override fun settings(): BlendSettings =
        editSettings(BlendSettings.defaults.copy(type = setup.type, timing = setup.timing, cutSec = setup.cutSec, lengthSec = setup.lengthSec))

    override fun disabledRemotely(): Boolean = remotelyOff

    /** Сколько раз контроллер брал анализ A — столько раз собирал план. */
    var analysisOfA = 0
        private set

    fun replaceAnalysis(map: BlendAnalysis) {
        analyses[map.ref] = map
    }

    override fun analysisVersion(ref: String) = analyses[ref]?.version

    override fun analysis(ref: String): BlendAnalysis? {
        if (ref == "a") analysisOfA += 1
        return analyses[ref]
    }

    /** Вокал трека по тексту (`BlendHost.vocals`) и кто его спрашивал. */
    var vocalSnapshot: BlendVocalSnapshot? = null
    var vocalB: BlendVocalSnapshot? = null
    val vocalQueries = ArrayList<Pair<String, Double>>()

    override fun vocals(ref: String, durationMs: Double): BlendVocalSnapshot? {
        vocalQueries.add(ref to durationMs)
        return if (ref == "b") vocalB else vocalSnapshot
    }

    /** Свой звук B (`track_pref.sound`): тон и связь со скоростью. */
    var soundB = BlendSound.none

    /** Загрузка B не выходит (`done(null)`). */
    var loadFails = false

    override fun sound(ref: String): BlendSound = if (ref == "b") soundB else BlendSound.none

    override fun load(ref: String, startSec: Double, done: (BlendDeckControl?) -> Unit) {
        loads += 1
        if (loadFails) {
            after(setup.loadDelaySec) { done(null) }
            return
        }
        val deck = FakeDeck()
        deck.currentTime = startSec
        loaded.add(deck)
        after(setup.loadDelaySec) { done(deck) }
    }

    override fun promote(deck: BlendDeckControl, listenedMs: Double) {
        promoted.add(Promoted(deck as FakeDeck, listenedMs))
    }

    override fun release(deck: BlendDeckControl) {
        val d = deck as FakeDeck
        d.pause()
        released.add(d)
        timeline.add(if (d === deckA) "release:A" else "release:B")
    }

    override fun hold(on: Boolean) {
        held.add(on)
    }

    override fun trace() {
        traces += 1
    }

    override fun blendEvent(name: String, extra: String) {
        events.add(RigEvent(name, extra, ctl.traceId))
        timeline.add(name)
    }

    /** События с этим именем. */
    fun named(name: String): List<RigEvent> = events.filter { it.name == name }

    // MARK: ход времени

    fun consider(): Boolean =
        ctl.consider(
            BlendConsider(
                a = "a", b = nextRef, deckA = deckA, posMs = deckA.currentTime * 1000, durMs = durMs,
                enabled = enabled, rateA = 1.0, linkedA = false, tempoTarget = setup.tempoTarget,
            ),
        )

    /**
     * Как плеер: шаг времени, тик текущего трека → `consider`, пока A текущий; потом таймеры контроллера.
     * `player = false` — только часы и таймеры (как `vi.advanceTimersByTimeAsync` на ПК).
     */
    fun advance(sec: Double, player: Boolean = true) {
        repeat((sec / RIG_STEP).roundToInt()) {
            ticks += 1
            for (deck in listOf(deckA) + loaded) deck.tick(RIG_STEP)
            if (player && currentDeck === deckA) consider()
            fireTimers()
            promoted.lastOrNull()?.let { currentDeck = it.deck }
        }
    }

    /** Под нагрузкой обработчик следующего тика срабатывает один раз, а звук продолжает идти. */
    fun delayedTick(sec: Double) {
        ticks += (sec / RIG_STEP).roundToInt()
        for (deck in listOf(deckA) + loaded) deck.tick(sec)
        fireTimers()
    }

    fun until(maxSec: Double = 60.0, done: () -> Boolean) {
        var t = 0.0
        while (!done()) {
            if (t > maxSec) throw RigTimeout()
            advance(RIG_STEP)
            t += RIG_STEP
        }
    }

    /** Встать на середину A, дождаться плана и промотать A к самому прероллу. */
    fun toPreroll() {
        deckA.currentTime = 60.0
        advance(RIG_STEP)
        if (ctl.phase != BlendPhase.PLANNED) throw RigTimeout()
        while (ctl.phase == BlendPhase.PLANNED) {
            deckA.currentTime += 0.5
            advance(RIG_STEP)
        }
        if (ctl.phase != BlendPhase.PREROLLING) throw RigTimeout()
    }

    private fun fireTimers() {
        val limit = now() + 1e-9
        while (true) {
            val due = timers.entries
                .filter { it.value.first <= limit }
                .minWithOrNull(compareBy({ it.value.first }, { it.key })) ?: return
            timers.remove(due.key)
            due.value.second()
        }
    }
}
