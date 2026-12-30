package com.folzy.sonar.core.blend

import com.folzy.sonar.core.telemetry.TransitionStat
import kotlin.math.max
import kotlin.math.pow

// Контроллер сведения на Android (docs/BLEND.md §6, §13) — порт `ios/Sonar/Core/Blend/BlendController.swift`
// ↔ `windows/src/player/blend/controller.svelte.ts`; менять во всех местах и в тестах (`BlendControllerTest` ↔
// `BlendControllerTests` ↔ `controller.test.ts`). Этот файл — состояние, команды снаружи и выбор плана; ход
// перехода (тики, B, промоут, конец) — `BlendControllerRun.kt`, типы и интерфейсы — `BlendControllerTypes.kt`.
//
// Как на iPhone: кривые не кладутся рампами по часам, а считаются в деке по времени файла (`BlendDeckProgram`),
// поэтому нет `schedule` / `freeze`; при уходе фазы B — перемотка деком (`blendSeek`: свой провал громкости 10 мс
// поверх кривых, не рамп — они «держатся» и перебили бы программу); свой звук трека B (`sound`) берётся сразу.
//
// Изоляция: один поток (главный), как `@MainActor` на iPhone. Состояние `internal` — для `BlendControllerRun.kt`;
// снаружи его читают, но не меняют. Не Observable: экран читает поля по тику плеера.

/** Пара A → B с выбранным планом. */
internal class Pairing(
    val a: String,
    val b: String,
    val deckA: BlendDeckControl,
    val anA: BlendAnalysis,
    val anB: BlendAnalysis,
    /** Пара, скорость A и настройки — поменялось что-то из этого, план считается заново. */
    val key: String,
    val settings: BlendSettings,
    val rateA: Double,
    val soundB: BlendSound,
    val plan: TransitionPlan,
    val durationA: Double,
    val fixedTempo: Boolean = false,
) {
    val curves: BlendCurves = BlendMix.curvesFor(plan, BlendDeckAutomation.NYQUIST)
    val gainMul: Double = 10.0.pow(plan.gainDb / 20)
    val bStartBar: Double = BlendTimeline.startBar(plan, anB)
    val pairKey: String get() = "$a>$b"

    fun with(plan: TransitionPlan): Pairing = Pairing(a, b, deckA, anA, anB, key, settings, rateA, soundB, plan, durationA, fixedTempo)
}

/** Идущий переход. Класс, как объект на ПК: отложенные дела держат его и после `reset()`. */
internal class Live(var bar: Double, var lastNow: Double) {
    var deckB: BlendDeckControl? = null
    var bPlaying = false
    var bOutputConfirmed = false
    var bAwaitingOutput = false
    var bOutputDeadline = 0.0
    var bStartedAt = 0.0
    var promoted = false
    var aReleased = false
    var settleFrom: Double? = null
    var paused = false
    var bWasPlaying = false
    var seeks = 0
    var lastSeekAt = Double.NEGATIVE_INFINITY

    /** Текущая поправка скорости B к базе (доля): меняется, только пока B тихий. */
    var corr = 0.0
    var promoteAt = 0.0

    /** Прервали после передачи дека (пауза, перемотка): `TRANSITION_COMPLETED aborted=1`. */
    var aborted = false

    /** Журнал перехода (docs/BLEND_DIAG.md): когда начали грузить B, началось ли наложение, когда писали прогресс. */
    var prerollAt = 0.0
    var crossfadeStarted = false
    var lastProgressAt = Double.NEGATIVE_INFINITY

    /** Сведение дошло до конца (settle), но A ещё не отпущен: `TRANSITION_COMPLETED` — после его отпускания. */
    var settled = false
    var watchA = BlendWatch()
    var watchB = BlendWatch()
}

/** Окно наблюдения за остановками дека: `DECK_STALL` в журнале. */
internal class BlendWatch {
    var valid = false
    var t0 = 0.0
    var pos0 = 0.0
    var since: Double? = null
}

internal class RateMemo(val value: Double, val at: Double)


internal class BlendJob(val timer: BlendTimer, val run: () -> Unit)

class BlendController(internal val host: BlendHost) {
    var phase: BlendPhase = BlendPhase.IDLE
        internal set
    var current: BlendCurrent? = null
        internal set
    var next: BlendNext? = null
        private set
    var phaseErrMs: Double = 0.0
        internal set
    var done: BlendDone? = null
        internal set

    /** Переход не состоялся — обычный кроссфейд (плана нет или B не успел загрузиться): сводка для обучения (`TelemetryLive`). */
    var onFallback: ((TransitionStat) -> Unit)? = null

    /** Сколько раз B перемотали в текущем переходе — для журнала. */
    val seekCount: Int get() = live?.seeks ?: 0

    internal var pair: Pairing? = null
    internal var live: Live? = null
    internal var failed: String? = null
    internal var failedOutput: String? = null

    /**
     * Для пары не нашлось плана при этих настройках, скорости, темпе и тексте ([key], как ПК `noPlan`): не пересчитываем
     * на каждом тике, но пересчитаем, как только что-то из этого поменяется (пришёл текст, сменили настройку).
     */
    internal data class NoPlan(
        val pair: String, val key: String, val settings: BlendSettings, val durationB: Double,
        val versionA: Int, val versionB: Int, val preservePause: Boolean,
    )
    internal var noPlan: NoPlan? = null
    internal var options: List<TransitionPlan> = emptyList()
    /** One explicit preview seek may retain only the same still-valid plan. Never a general planner preference. */
    private data class PreviewPreference(val pair: Pairing, val positionMs: Long)
    private var previewPreference: PreviewPreference? = null

    internal fun clearPreviewPreference() { previewPreference = null }

    private fun editablePhase(p: Pairing, expected: BlendNext): Boolean =
        phase == BlendPhase.PLANNED && live == null && next == expected &&
            !p.fixedTempo && !host.disabledRemotely() && !p.deckA.isPaused

    private fun editorPlanCurrent(p: Pairing, expected: BlendNext): Boolean {
        if (!editablePhase(p, expected) || host.settings() != p.settings) return false
        if (kotlin.math.abs(p.deckA.rate - p.rateA) > 0.0001 ||
            !p.key.startsWith("${p.pairKey}|${p.rateA}|${!p.deckA.preservesPitch}|") ||
            host.sound(p.b) != p.soundB) return false
        if ((host.analysisVersion(p.a) ?: p.anA.version) > p.anA.version ||
            (host.analysisVersion(p.b) ?: p.anB.version) > p.anB.version) return false
        val vocalsA = if (p.settings.timing == BlendTiming.CutLimit) null else host.vocals(p.a, p.durationA)
        val vocalsB = if (p.settings.timing != BlendTiming.Auto) null else if (p.a == p.b) vocalsA
            else host.vocals(p.b, p.anB.durationMs)
        return p.key.endsWith("|${vocalsA?.revision ?: 0}|${vocalsB?.revision ?: 0}")
    }

    private fun editable(expected: BlendNext): Pairing? =
        pair?.takeIf { editablePhase(it, expected) && it.deckA.isActuallyPlaying &&
            it.deckA.currentTime * 1000 < prerollAtMs(it) }

    private fun alternative(p: Pairing): TransitionPlan? {
        val n = options.size
        val from = options.indexOf(p.plan)
        if (from < 0 || n <= 1) return null
        val position = p.deckA.currentTime * 1000
        return (1 until n).asSequence().map { options[(from + it) % n] }
            .firstOrNull { ahead(it, p.anA, p.anB, position, p.rateA) && position < prerollAtMs(it, p.anA, p.anB, p.rateA) }
    }

    internal fun canChooseMoment(expected: BlendNext): Boolean = editable(expected)?.let(::alternative) != null

    internal fun another(expected: BlendNext): Boolean {
        val p = editable(expected)?.takeIf { editorPlanCurrent(it, expected) } ?: return false
        val plan = alternative(p) ?: return false
        clearPreviewPreference()
        choosePair(p.with(plan))
        return true
    }

    internal fun canPreviewMoment(expected: BlendNext): Boolean = editable(expected) != null

    internal fun previewAtMs(expected: BlendNext): Long? =
        editable(expected)?.takeIf { editorPlanCurrent(it, expected) }?.let { max(0.0, prerollAtMs(it)).toLong() }

    /** Keep the existing seek cancellation, and remember the plan for one subsequent matching prepare only. */
    internal fun cancelForPreview(expected: BlendNext, positionMs: Long) {
        val p = pair?.takeIf { editorPlanCurrent(it, expected) &&
            ahead(it.plan, it.anA, it.anB, positionMs.toDouble(), it.rateA)
        }
        cancel()
        previewPreference = p?.let { PreviewPreference(it, positionMs) }
    }
    internal var token = 0
    internal var timer: BlendTimer? = null
    internal val jobs = LinkedHashMap<Int, BlendJob>()
    internal var jobSeq = 0

    /** Что и когда мы последний раз записали в скорость дека (`setRate`). */
    internal val rateMemo = java.util.IdentityHashMap<BlendDeckControl, RateMemo>()

    /** ID идущего перехода (`t<число>-<4 hex>`), с `preroll` и до его конца; хозяин пишет его в каждую строку журнала. */
    var traceId: String = ""
        internal set

    /** `host.now()` в момент `TRANSITION_STARTED` — от него считается `+<мс>` в журнале. */
    var traceStartedAt = 0.0
        internal set

    /** События перехода ещё идут: между `TRANSITION_STARTED` и `TRANSITION_COMPLETED` / `TRANSITION_FAILED`. */
    var traceActive = false
        internal set

    // MARK: - снаружи

    /** Каждый тик текущего трека. true — переход запланирован или идёт. */
    fun consider(c: BlendConsider): Boolean {
        if (started()) {
            // очередь поменяли, пока B ещё не текущий: B уже не следующий — переход гасим
            if (live?.promoted != true && c.b != pair?.b) {
                cancel("очередь_изменена")
                return false
            }
            return true
        }
        // отключено дистанционно, а B уже звучит (ещё до RUNNING): переход доигрываем, музыку не обрываем
        if (!c.enabled && host.disabledRemotely() && live?.bPlaying == true) return true
        val b = c.b
        val saved = previewPreference
        if (saved != null && (!c.enabled || c.a != saved.pair.a || b != saved.pair.b ||
                c.deckA !== saved.pair.deckA || kotlin.math.abs(c.posMs - saved.positionMs) > 2500 * c.rateA)) {
            clearPreviewPreference()
        }
        if (!c.enabled || b == null || c.durMs < MIN_TRACK_MS) {
            noPlan = null
            return drop()
        }
        val pairKey = "${c.a}>$b"
        if (failed == pairKey) return false
        val settings = host.settings()
        val intent = "$pairKey|${c.rateA}|${c.linkedA}|${c.tempoTarget?.bpm ?: 0.0}|"
        val old = pair
        // Как на ПК, с начала загрузки B учитываем только явное изменение управления.
        if (phase == BlendPhase.PREROLLING && old != null && old.deckA === c.deckA &&
            old.key.startsWith(intent) && settings.copy(ratings = old.settings.ratings) == old.settings
        ) return true

        // До преролла отслеживаем обе разметки в памяти. Даже у пары без плана помним
        // длительность B, чтобы не просить анализ повторно на каждом тике.
        val vocalsA = if (settings.timing == BlendTiming.CutLimit) null else host.vocals(c.a, c.durMs)
        fun readB(duration: Double): BlendVocalSnapshot? = when {
            settings.timing != BlendTiming.Auto -> null
            b == c.a -> vocalsA
            else -> host.vocals(b, duration)
        }
        fun key(vocalsB: BlendVocalSnapshot?) = "${intent}${vocalsA?.revision ?: 0}|${vocalsB?.revision ?: 0}"
        val missing = noPlan
        val durationB = if (old?.b == b) old.anB.durationMs else missing?.takeIf { it.pair == pairKey }?.durationB
        val knownB = durationB?.let { readB(it) }
        val currentKey = key(knownB)
        // Переход с v1 на v2 до преролла. Временный промах кэша не отменяет готовый план.
        fun upgraded(ref: String, version: Int) =
            version < BLEND_ANALYSIS_VERSION && (host.analysisVersion(ref) ?: version) > version
        if (missing != null && missing.key == currentKey && missing.settings == settings &&
            !upgraded(c.a, missing.versionA) && !upgraded(b, missing.versionB)
        ) return false
        noPlan = null
        if (old != null && (old.deckA !== c.deckA || old.key != currentKey || old.settings != settings ||
                upgraded(c.a, old.anA.version) || upgraded(b, old.anB.version))
        ) drop()
        if (pair == null) {
            val anA = host.analysis(c.a) ?: return false
            val anB = host.analysis(b) ?: return false
            val vocalsB = if (durationB == anB.durationMs) knownB else readB(anB.durationMs)
            return prepare(c, b, anA, anB, key(vocalsB), settings, vocalsA?.timing, vocalsB?.timing)
        }
        if (phase == BlendPhase.PLANNED && prerollDue(c.posMs)) preroll()
        return true
    }

    /** Пауза: деки и часы перехода стоят (кривые идут по времени файла — им стоять не надо). */
    fun pause() {
        val l = live ?: return
        if (l.paused || l.settleFrom != null) return
        l.paused = true
        stopTimer()
        l.bWasPlaying = l.deckB != null && !l.promoted && l.deckB?.isPaused == false
        if (l.bWasPlaying) l.deckB?.pause()
    }

    fun resume() {
        val l = live ?: return
        if (!l.paused) return
        l.paused = false
        l.lastNow = host.now()
        val p = pair
        if (p != null && !l.promoted && l.bWasPlaying) {
            // Buffers/position from before pause do not attest output after resuming.
            waitForBOutput(p, l)
            l.deckB?.playForOverlap(p.b)
        }
        loop()
    }

    /**
     * Отменить переход (перемотка, «Следующий», выключили): A возвращается, B затихает. [reason] — только для журнала
     * (`TRANSITION_FAILED reason=…`).
     */
    fun cancel(reason: String = "отмена") {
        noPlan = null
        val p = pair
        val l = live
        if (p == null || l == null) {
            reset()
            return
        }
        if (l.settleFrom != null) return
        if (l.promoted) {
            wrapUp(CANCEL_SEC)
            return
        }
        flushStalls(l)
        fail(reason)
        val deckB = l.deckB
        if (deckB != null) {
            deckB.blendRamp(BlendRamp.gain(0.0, CANCEL_SEC))
            later(CANCEL_SEC) { host.release(deckB) }
        }
        p.deckA.blendRamp(BlendRamp.values(p.curves.rest, CANCEL_SEC))
        setRate(p.deckA, p.rateA)
        reset()
    }

    /** «Сразу к B»: false — B ещё не играет (тогда переход отменён) или уже текущий. */
    fun finishNow(): Boolean {
        if (live?.promoted == true) return false
        val p = pair
        val l = live
        if (p == null || l == null || !l.bOutputConfirmed || l.bAwaitingOutput ||
            l.deckB?.overlapOutputReady(p.b) != true
        ) {
            if (p != null && l?.bPlaying == true) fallbackForOutput(p, l) else cancel()
            return false
        }
        promote()
        wrapUp(CANCEL_SEC)
        return true
    }

    /**
     * Жёсткий стоп (трек сменили вручную после промоута): всё в покой сразу. В журнале: до передачи дека —
     * `TRANSITION_FAILED reason=прервано`, после — `TRANSITION_COMPLETED aborted=1`.
     */
    fun abort() {
        noPlan = null
        val p = pair
        val l = live
        if (p == null || l == null || !l.promoted) {
            cancel("прервано")
            return
        }
        releaseA(l, p.deckA)
        p.deckA.blendStart(null, 0.0)
        l.deckB?.blendStart(null, 0.0)
        l.deckB?.blendShift(1.0)
        flushStalls(l)
        l.aborted = true
        reset()
    }

    /** Ошибка элемента дека. true — сведение обработало её само. */
    fun onDeckError(deck: BlendDeckControl): Boolean {
        val p = pair ?: return false
        val l = live ?: return false
        val deckB = l.deckB
        if (deckB != null && deckB === deck && !l.promoted) {
            if (l.bAwaitingOutput) fallbackForOutput(p, l, "ошибка_B")
            else {
                failed = p.pairKey
                cancel("ошибка_B")
            }
            return true
        }
        if (p.deckA === deck && l.promoted) {
            releaseA(l, p.deckA)
            return true
        }
        return false
    }

    /** Переход идёт (B играет или уже текущий). */
    val isActive: Boolean get() = started()

    fun failedFor(a: String, b: String): Boolean = failed == "$a>$b" || noPlan?.pair == "$a>$b"

    /** A timing decision, not a decoder/output failure: only this means “no suitable moment”. */
    internal fun noMomentFor(a: String, b: String) = noPlan?.pair == "$a>$b"

    internal fun preservesPauseFor(a: String, b: String) =
        noPlan?.let { it.pair == "$a>$b" && it.preservePause } == true

    internal fun failedOutputFor(a: String, b: String) = failedOutput == "$a>$b"

    internal fun clearOutputFallback() {
        if (failed == failedOutput) failed = null
        failedOutput = null
    }

    // MARK: - план

    internal fun started(): Boolean = phase == BlendPhase.RUNNING || phase == BlendPhase.PROMOTING

    private fun prepare(
        c: BlendConsider, b: String, anA: BlendAnalysis, anB: BlendAnalysis, key: String, settings: BlendSettings,
        vocalsA: BlendVocalTiming?, vocalsB: BlendVocalTiming?,
    ): Boolean {
        val fixedRate = c.tempoTarget?.rate(anB)
        if (c.tempoTarget != null && fixedRate == null) return false
        val storedB = host.sound(b)
        val soundB = if (fixedRate != null) BlendSound(
            rate = fixedRate, linked = false,
            pitch = BlendFixedTempoTarget.userPitch(storedB.linked, storedB.rate, storedB.pitch),
        ) else storedB
        val opts = settings.playbackOptions(
            rateA = c.rateA, rateB = soundB.rate, linkedA = c.linkedA, linkedB = soundB.linked,
            vocalsA = vocalsA, vocalsB = vocalsB,
        )
        options = BlendPlanner.plan(anA, anB, opts)
        val pairKey = "${c.a}>$b"
        // Первый из топа, у которого старт B ещё впереди (§7.1).
        var fits = options.filter { ahead(it, anA, anB, c.posMs, c.rateA) }
        val pause = if (settings.type == BlendType.AUTO && settings.timing == BlendTiming.Auto)
            BlendTailAnalysis.protectedPauseEnd(anA) else null
        if (fits.isEmpty() && settings.timing != BlendTiming.CutLimit) {
            options = BlendPlanner.plan(anA, anB, opts.copy(timing = BlendTiming.CutLimit))
            if (pause != null) options = options.filter { it.outMs >= pause }
            fits = options.filter { ahead(it, anA, anB, c.posMs, c.rateA) }
        }
        val saved = previewPreference
        clearPreviewPreference()
        val preferred = saved?.pair?.takeIf {
            it.deckA === c.deckA && it.a == c.a && it.b == b && it.key == key &&
                it.settings == settings && it.durationA == c.durMs && it.anA == anA && it.anB == anB &&
                it.soundB == soundB && kotlin.math.abs(c.posMs - saved.positionMs) <= 2500 * c.rateA
        }?.plan
        val plan = fits.firstOrNull { it == preferred } ?: fits.firstOrNull()
        if (plan == null) {
            choosePair(null)
            // Запасной кроссфейд до 12 с не должен занять подтверждённую паузу.
            noPlan = NoPlan(pairKey, key, settings, anB.durationMs, anA.version, anB.version,
                pause != null && anA.durationMs - pause <= 12_000 * c.rateA)
            onFallback?.invoke(stat(null, anA, anB))
            return false // no DJ plan owns this tick: let the ordinary crossfade start now
        }
        choosePair(Pairing(c.a, b, c.deckA, anA, anB, key, settings, c.rateA, soundB, plan, durationA = c.durMs, fixedTempo = fixedRate != null))
        phase = BlendPhase.PLANNED
        return true
    }

    internal fun choosePair(p: Pairing?) {
        pair = p
        if (p == null) rateMemo.clear()
        next = p?.let {
            BlendNext(
                from = it.a, to = it.b, plan = it.plan,
                rank = max(0, options.indexOf(it.plan)) + 1, total = options.size,
                // телефон держит темп A весь переход (`heldTempo`), поэтому и время на часах — по ровному темпу
                durationMs = BlendTimeline.plannedWallMs(it.plan, minOf(0.0, it.bStartBar), it.curves.endBar, held = true),
                overlapMs = BlendTimeline.plannedWallMs(
                    it.plan, max(0.0, it.plan.inAtBar.toDouble()), it.curves.promoteBar, held = true,
                ),
            )
        }
    }

    private fun prerollDue(posMs: Double): Boolean {
        val p = pair ?: return false
        return posMs >= prerollAtMs(p)
    }

    companion object {
        /** Сведения о переходе для суточной сводки (`statOf` в `controller.svelte.ts`); без плана — кроссфейд (`kind: "none"`). */
        fun stat(plan: TransitionPlan?, anA: BlendAnalysis, anB: BlendAnalysis): TransitionStat = TransitionStat(
            kind = plan?.kind?.raw ?: "none",
            lenSec = if (plan != null && plan.tempoA > 0) plan.bars * 240.0 / plan.tempoA else 0.0,
            beatmatch = plan?.sync ?: false,
            bpmA = anA.bpm,
            bpmB = anB.bpm,
            keyA = anA.key,
            keyB = anB.key,
            shift = plan?.shift ?: 0.0,
        )

        const val TICK_SEC = 0.05
        const val PREROLL_SEC = 8.0
        const val MIN_LEAD_SEC = 1.5
        const val PLAY_LEAD_SEC = 0.15
        const val MIN_TRACK_MS = 60_000.0
        const val PHASE_OK_MS = 8.0
        const val PHASE_SEEK_MS = 120.0

        /**
         * После перемотки B столько секунд фазу перемоткой не трогаем: перемотка асинхронная и глушит звук,
         * время B пока стоит, ошибка растёт — без паузы каждая следующая перемотка отменяла прошлую, и звук B шёл
         * «ёлочкой» до конца перехода (жалоба владельца 2026-12-03).
         */
        const val SEEK_HOLD_SEC = 0.6

        /** Больше стольких перемоток за переход не делаем: дальше расхождение догоняет только скорость. */
        const val MAX_SEEKS = 2
        const val CORR_MIN = 0.005
        const val CORR_MAX = 0.02
        const val CANCEL_SEC = 0.3
        const val GAIN_SETTLE_SEC = 2.0
        const val SHIFT_SETTLE_BARS = 8.0
        const val A_REST_SEC = 1.0

        /**
         * Скорость дека меняем, только если она ушла больше чем на 0,3 % от новой: каждая запись `PlaybackParameters` на
         * играющем деке сливает цепочку звука (Sonic и фильтры сведения) — это дыра, а не «дёрганье». Как iOS `rateEpsRel`.
         */
        const val RATE_EPS_REL = 3e-3

        /** Скорость дека — не чаще раза за столько секунд (если отличие меньше [RATE_JUMP]). */
        const val RATE_HOLD_SEC = 1.0
        const val RATE_JUMP = 0.02

        /** B тише этого усиления — «тихий»: его ещё можно перематывать и подстраивать скоростью. Слышимого — никогда. */
        const val AUDIBLE_GAIN = 0.1

        /** Перемотка тихого B кончается через сотни мс — тишина должна оставаться тихой и к её концу. */
        const val SEEK_LOOKAHEAD_SEC = 0.8
        const val STALL_WINDOW_SEC = 0.15
        const val STALL_RATIO = 0.7
        const val PROGRESS_EVERY_SEC = 1.0

        /** Провал громкости B перед перемоткой, с — как `DIP_SEC` в `controller.svelte.ts`; цель сдвинута на `base * dipSec`. */
        const val DIP_SEC = 0.01

        fun ratio(semitones: Double): Double = 2.0.pow(semitones / 12)

        /**
         * Темп перехода ровный, без плавного хода от темпа A к темпу B (`BlendMix.tempoAt` — на ПК). Каждая запись
         * `PlaybackParameters` на играющем деке — дыра в звуке: `DefaultAudioSink` сливает цепочку до конца потока, а
         * `BlendDeckDsp.flush()` обнуляет фильтры, эхо и сдвиг тона. Поэтому оба дека идут на темпе A: A не трогаем
         * вовсе, B с самого начала ставится на темп A (пока он тихий) и держит его до конца перехода. Скорость B контроллер
         * после перехода не пишет: B доигрывает на этом коэффициенте (1.05 / 0.97 / 0.93), а потом плеер возвращает его к цели
         * (`BlendRateReturn` в `PlaybackService`: ступенями, когда цепочка сведения успокоится). Коэффициент не становится
         * скоростью пользователя, не попадает в `SoundPrefs` и в `rateA` следующего плана (P0 2026-12-18, `docs/BLEND.md` §6.3).
         * Менять в трёх местах: iPhone `BlendController.swift`, ПК `controller.svelte.ts`, здесь, и в `docs/BLEND.md` §6.
         */
        fun heldTempo(plan: TransitionPlan): Double? = if (plan.sync) plan.tempoA else null

        /** Старт B ещё впереди хотя бы на полторы секунды. */
        fun ahead(plan: TransitionPlan, anA: BlendAnalysis, anB: BlendAnalysis, posMs: Double, rateA: Double): Boolean =
            plan.outMs + BlendTimeline.startBar(plan, anB) * BlendPlanner.barMs(anA) - posMs >= MIN_LEAD_SEC * 1000 * rateA

        internal fun prerollAtMs(pair: Pairing): Double =
            pair.plan.outMs + pair.bStartBar * BlendPlanner.barMs(pair.anA) - PREROLL_SEC * 1000 * pair.rateA

        private fun prerollAtMs(plan: TransitionPlan, anA: BlendAnalysis, anB: BlendAnalysis, rateA: Double): Double =
            plan.outMs + BlendTimeline.startBar(plan, anB) * BlendPlanner.barMs(anA) - PREROLL_SEC * 1000 * rateA
    }
}
