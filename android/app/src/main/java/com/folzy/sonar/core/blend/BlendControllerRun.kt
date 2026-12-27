package com.folzy.sonar.core.blend

import com.folzy.sonar.core.blend.BlendController.Companion.A_REST_SEC
import com.folzy.sonar.core.blend.BlendController.Companion.AUDIBLE_GAIN
import com.folzy.sonar.core.blend.BlendController.Companion.CANCEL_SEC
import com.folzy.sonar.core.blend.BlendController.Companion.CORR_MAX
import com.folzy.sonar.core.blend.BlendController.Companion.CORR_MIN
import com.folzy.sonar.core.blend.BlendController.Companion.DIP_SEC
import com.folzy.sonar.core.blend.BlendController.Companion.GAIN_SETTLE_SEC
import com.folzy.sonar.core.blend.BlendController.Companion.MAX_SEEKS
import com.folzy.sonar.core.blend.BlendController.Companion.PHASE_OK_MS
import com.folzy.sonar.core.blend.BlendController.Companion.PHASE_SEEK_MS
import com.folzy.sonar.core.blend.BlendController.Companion.PLAY_LEAD_SEC
import com.folzy.sonar.core.blend.BlendController.Companion.PROGRESS_EVERY_SEC
import com.folzy.sonar.core.blend.BlendController.Companion.RATE_EPS_REL
import com.folzy.sonar.core.blend.BlendController.Companion.RATE_HOLD_SEC
import com.folzy.sonar.core.blend.BlendController.Companion.RATE_JUMP
import com.folzy.sonar.core.blend.BlendController.Companion.SEEK_HOLD_SEC
import com.folzy.sonar.core.blend.BlendController.Companion.SEEK_LOOKAHEAD_SEC
import com.folzy.sonar.core.blend.BlendController.Companion.SHIFT_SETTLE_BARS
import com.folzy.sonar.core.blend.BlendController.Companion.STALL_RATIO
import com.folzy.sonar.core.blend.BlendController.Companion.STALL_WINDOW_SEC
import com.folzy.sonar.core.blend.BlendController.Companion.TICK_SEC
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

// Ход перехода: предзагрузка B, тики, подстройка фазы, промоут и конец — порт середины
// `ios/Sonar/Core/Blend/BlendController.swift` ↔ `windows/src/player/blend/controller.svelte.ts`; менять во всех
// местах и в тестах. Состояние и команды снаружи — `BlendController.kt`. Журнал переходов — docs/BLEND_DIAG.md.

internal fun BlendController.preroll() {
    val p = pair ?: return
    // отложенное прошлого перехода (в т. ч. его `PROMOTE_COMPLETED` / `TRANSITION_COMPLETED`) — до нового ID
    finishPendingReleases()
    traceActive = false
    phase = BlendPhase.PREROLLING
    current = BlendCurrent(p.a, p.b, p.plan)
    val now = host.now()
    val l = Live(bar = barOfA(p), lastNow = now)
    l.prerollAt = now
    live = l
    traceId = BlendTrace.newId()
    traceStartedAt = now
    traceActive = true
    val plan = p.plan
    event(
        "TRANSITION_STARTED",
        "kind=${plan.kind.raw} sync=${if (plan.sync) 1 else 0} bars=${plan.bars} " +
            "tempo=${Math.round(plan.tempoA)}→${Math.round(plan.tempoB)} shift=${BlendTrace.fmt("%.1f", plan.shift)}",
    )
    host.hold(true)
    val stamp = token
    val startSec = BlendTimeline.expectedB(plan, p.anB, p.bStartBar) / 1000
    event("TRANSITION_PREROLL_STARTED", "startSec=${BlendTrace.fmt("%.2f", max(0.0, startSec))}")
    host.load(p.b, max(0.0, startSec)) { deck -> loaded(stamp, deck) }
    loop()
}

private fun BlendController.loaded(stamp: Int, deck: BlendDeckControl?) {
    val p = pair
    val l = live
    if (stamp != token || p == null || l == null) {
        if (deck != null) host.release(deck)
        return
    }
    // не загрузился или загрузился, когда старт B уже прошёл, — обычная смена трека
    if (deck == null || l.bar > p.bStartBar) {
        val late = deck != null
        event("TRANSITION_PREROLL_COMPLETED", host.now() - l.prerollAt, "ok=0 reason=${if (late) "поздняя_загрузка" else "загрузка_B_не_вышла"}")
        if (deck != null) host.release(deck)
        flushStalls(l)
        fail(if (late) "поздняя_загрузка" else "загрузка_B_не_вышла")
        failed = p.pairKey
        reset()
        phase = BlendPhase.FALLBACK
        onFallback?.invoke(BlendController.stat(p.plan, p.anA, p.anB))
        return
    }
    event("TRANSITION_PREROLL_COMPLETED", host.now() - l.prerollAt, "ok=1")
    l.deckB = deck
    deck.blendStart(
        BlendDeckProgram(p.curves, BlendSide.B, p.gainMul, BlendBarMap.b(p.plan, p.anB)),
        p.curves.echoDelaySec,
    )
    // свой тон B — до старта, пока он тихий: после передачи дека параметры совпадают со звуком пользователя (`SoundFx`)
    deck.ownPitchRatio = p.soundB.pitchRatio
    deck.preservesPitch = !p.soundB.linked
    setRate(deck, rateB(p), immediate = true)
    deck.blendShift(BlendController.ratio(p.plan.shift))
}

internal fun BlendController.loop() {
    stopTimer()
    timer = host.after(TICK_SEC) {
        timer = null
        tick()
        val l = live
        if (l != null && !l.paused && timer == null) loop()
    }
}

internal fun BlendController.stopTimer() {
    timer?.cancel()
    timer = null
}

private fun BlendController.tick() {
    val p = pair ?: return
    val l = live ?: return
    // хозяин забирает данные звукового тракта с тика контроллера, а не текущего дека: тот может стоять, а переход идёт
    host.trace()
    val now = host.now()
    val from = l.settleFrom
    if (from != null) {
        settle(p, from, now)
        return
    }
    val secPerBar = advance(p, l, now)
    if (!l.paused) progress(p, l, now)
    if (!l.promoted) syncA(p)
    if (!l.paused && !l.promoted) watchStall(l.watchA, "A", p.deckA, l, now)
    val deckB = l.deckB ?: return
    if (!l.bPlaying && (p.bStartBar - l.bar) * secPerBar <= PLAY_LEAD_SEC) startB(p, deckB)
    val after = live ?: return
    if (after.bOutputConfirmed && !after.promoted && !deckB.overlapOutputReady(p.b)) {
        waitForBOutput(p, after)
        deckB.playForOverlap(p.b)
    }
    if (after.bAwaitingOutput) {
        val ready = p.deckA.isActuallyPlaying && deckB.overlapOutputReady(p.b)
        // Сам тик мог опоздать. Принимаем уже идущий тихий B без дополнительного ожидания,
        // только если фаза совпадает. Поздний старт или буферизация по-прежнему оставляют A до конца.
        if (after.bar >= p.curves.promoteBar ||
            (now >= after.bOutputDeadline && (!ready || now - after.bOutputDeadline > 2 * TICK_SEC ||
                !alignedQuietOutput(p, deckB, after.bar)))) {
            fallbackForOutput(p, after)
            return
        }
        if (!ready) return
        after.bAwaitingOutput = false
        after.bOutputConfirmed = true
        p.deckA.blendStart(
            BlendDeckProgram(p.curves, BlendSide.A, p.gainMul, BlendBarMap.a(p.plan, p.anA)),
            p.curves.echoDelaySec,
        )
        deckB.unmuteOverlap()
        event("TRANSITION_B_OUTPUT_READY")
    }
    if (after.bOutputConfirmed && !after.crossfadeStarted && after.bar >= 0) {
        after.crossfadeStarted = true
        event("TRANSITION_CROSSFADE_STARTED", "bar=${BlendTrace.fmt("%.2f", after.bar)}")
    }
    if (after.bOutputConfirmed && phase == BlendPhase.PREROLLING && after.bar >= min(0.0, p.bStartBar)) {
        phase = BlendPhase.RUNNING
    }
    if (after.bOutputConfirmed && !after.promoted) {
        syncB(p, deckB, after.bar, secPerBar)
        // во время перемотки время B стоит по делу — окно остановок начинаем заново
        if (host.now() - after.lastSeekAt < SEEK_HOLD_SEC) after.watchB = BlendWatch() else watchStall(after.watchB, "B", deckB, after, now)
    }
    if (after.bOutputConfirmed && !after.bAwaitingOutput && !after.promoted && after.bar >= p.curves.promoteBar) {
        if (!deckB.overlapOutputReady(p.b)) {
            fallbackForOutput(p, after)
            return
        }
        promote()
    }
    val end = live
    if (end != null && end.promoted && end.settleFrom == null && end.bar >= p.curves.endBar) wrapUp(A_REST_SEC)
}

// MARK: - журнал перехода (docs/BLEND_DIAG.md)

/** Событие перехода для журнала: [op] — сколько длилась операция, с. Вне перехода молчит. */
internal fun BlendController.event(name: String, op: Double = 0.0, extra: String = "") {
    if (!traceActive) return
    val ms = Math.round(max(0.0, op) * 1000)
    host.blendEvent(name, if (extra.isEmpty()) "op=$ms" else "op=$ms $extra")
}

internal fun BlendController.event(name: String, extra: String) = event(name, 0.0, extra)

/** Переход не состоялся (или сорван): `TRANSITION_FAILED reason=…`, события на этом кончаются. */
internal fun BlendController.fail(reason: String) {
    if (!traceActive) return
    event("TRANSITION_FAILED", host.now() - traceStartedAt, "reason=$reason")
    traceActive = false
}

/** `TRANSITION_COMPLETED` — всегда последним, после `PROMOTE_COMPLETED`; [aborted] — прервали после передачи дека. */
private fun BlendController.complete(aborted: Boolean = false) {
    if (!traceActive) return
    event("TRANSITION_COMPLETED", host.now() - traceStartedAt, if (aborted) "aborted=1" else "")
    traceActive = false
}

/** `TRANSITION_CROSSFADE_PROGRESS` раз в секунду (с прогрева B тоже: по полю `phase` видно, что ещё грузим). */
private fun BlendController.progress(p: Pairing, l: Live, now: Double) {
    if (!traceActive || now - l.lastProgressAt < PROGRESS_EVERY_SEC) return
    l.lastProgressAt = now
    val x = BlendMath.clamp(l.bar / max(1e-6, p.curves.endBar), 0.0, 1.0)
    val gainA = BlendTimeline.deckValue(p.curves, BlendSide.A, DeckParam.GAIN, l.bar, p.gainMul)
    event(
        "TRANSITION_CROSSFADE_PROGRESS",
        0.0,
        "phase=${phase.name.lowercase()} bar=${BlendTrace.fmt("%.2f", l.bar)} progress=${BlendTrace.fmt("%.2f", x)} " +
            "gainA=${BlendTrace.fmt("%.2f", gainA)} gainB=${BlendTrace.fmt("%.2f", gainB(p, l.bar))} " +
            "phase_ms=${Math.round(phaseErrMs)} seeks=${l.seeks}",
    )
}

/**
 * Журнал остановок: прирост времени файла за окно ≥ 150 мс меньше 0,7 от хода часов — дек встал. Одна запись на
 * эпизод (пишем, когда ход вернулся или дека остановили).
 */
private fun BlendController.watchStall(w: BlendWatch, name: String, deck: BlendDeckControl, l: Live, now: Double) {
    if (deck.isPaused) {
        closeStall(w, name, deck, l, now)
        w.valid = false
        return
    }
    val pos = deck.currentTime
    if (!w.valid) {
        w.valid = true
        w.t0 = now
        w.pos0 = pos
        w.since = null
        return
    }
    val dt = now - w.t0
    if (dt < STALL_WINDOW_SEC - 1e-9) return
    val grown = pos - w.pos0
    val windowStart = w.t0
    w.t0 = now
    w.pos0 = pos
    if (grown < 0) {
        // перемотка назад — не остановка
        closeStall(w, name, deck, l, windowStart)
    } else if (grown < STALL_RATIO * dt * deck.rate) {
        if (w.since == null) w.since = windowStart
    } else {
        closeStall(w, name, deck, l, windowStart)
    }
}

/** Незакрытые остановки — в журнал (дек перестали сторожить: промоут, конец или отмена перехода). */
internal fun BlendController.flushStalls(l: Live) {
    val now = host.now()
    pair?.let { closeStall(l.watchA, "A", it.deckA, l, now) }
    l.deckB?.let { closeStall(l.watchB, "B", it, l, now) }
}

private fun BlendController.closeStall(w: BlendWatch, name: String, deck: BlendDeckControl, l: Live, endAt: Double) {
    val since = w.since ?: return
    w.since = null
    val ms = Math.round(max(0.0, (endAt - since) * 1000))
    // не через `event`: остановку могут дописать уже после конца перехода (`flushStalls` в `reset`)
    host.blendEvent("DECK_STALL", "op=$ms deck=$name ms=$ms rate=${BlendTrace.fmt("%.3f", deck.rate)} seeks=${l.seeks}")
}

// MARK: - такт, темп и скорость

/** Такт сейчас: до промоута — по A, после — по часам и темпу перехода. Возвращает секунд на такт. */
private fun BlendController.advance(p: Pairing, l: Live, now: Double): Double {
    if (!l.promoted) {
        l.bar = barOfA(p)
        l.lastNow = now
        val rate = p.deckA.rate
        return BlendPlanner.barMs(p.anA) / 1000 / (if (rate > 0) rate else 1.0)
    }
    val tempo = if (p.fixedTempo) p.rateA * p.anA.bpm else (BlendController.heldTempo(p.plan) ?: p.plan.tempoA)
    val secPerBar = 240 / tempo
    l.bar += (now - l.lastNow) / secPerBar
    l.lastNow = now
    return secPerBar
}

internal fun barOfA(p: Pairing): Double = (p.deckA.currentTime * 1000 - p.plan.outMs) / BlendPlanner.barMs(p.anA)

/** A на темпе перехода (`heldTempo` = его собственный): скорость пишется, только если она разошлась — на деле никогда. */
private fun BlendController.syncA(p: Pairing) {
    if (p.fixedTempo) return
    val tempo = BlendController.heldTempo(p.plan) ?: return
    setRate(p.deckA, tempo / p.anA.bpm)
}

internal fun rateB(p: Pairing): Double {
    if (p.fixedTempo) return p.soundB.rate
    val tempo = BlendController.heldTempo(p.plan) ?: return p.soundB.rate
    return tempo * p.plan.beatRatio / p.anB.bpm
}

/** Усиление B (кривая × поправка) на такте — «слышен ли он». */
private fun gainB(p: Pairing, bar: Double): Double =
    BlendTimeline.deckValue(p.curves, BlendSide.B, DeckParam.GAIN, bar, p.gainMul)

private fun alignedQuietOutput(p: Pairing, deck: BlendDeckControl, bar: Double): Boolean {
    if (gainB(p, bar) >= AUDIBLE_GAIN || deck.rate <= 0) return false
    val expected = BlendTimeline.expectedB(p.plan, p.anB, bar)
    return expected >= 0 && abs(deck.currentTime * 1000 - expected) / deck.rate <= PHASE_SEEK_MS
}

internal const val BLEND_OUTPUT_WAIT_SEC = 0.65
private const val BLEND_RESTORE_A_SEC = 0.08

internal fun BlendController.waitForBOutput(p: Pairing, l: Live) {
    if (l.bOutputConfirmed) p.deckA.blendRamp(BlendRamp.values(p.curves.rest, BLEND_RESTORE_A_SEC))
    l.bOutputConfirmed = false
    l.bAwaitingOutput = true
    l.bOutputDeadline = host.now() + BLEND_OUTPUT_WAIT_SEC
}

/** Preserve A and leave the queue untouched; the service will advance it normally when A ends. */
internal fun BlendController.fallbackForOutput(p: Pairing, l: Live, reason: String = "нет_вывода_B") {
    failed = p.pairKey
    failedOutput = p.pairKey
    fail(reason)
    if (l.bOutputConfirmed) p.deckA.blendRamp(BlendRamp.values(p.curves.rest, BLEND_RESTORE_A_SEC))
    setRate(p.deckA, p.rateA)
    reset()
    l.deckB?.let(host::release)
    phase = BlendPhase.FALLBACK
    onFallback?.invoke(BlendController.stat(p.plan, p.anA, p.anB))
}

private fun BlendController.startB(p: Pairing, deck: BlendDeckControl) {
    val l = live ?: return
    val atMs = BlendTimeline.expectedB(p.plan, p.anB, l.bar)
    if (atMs < 0) return
    l.bPlaying = true
    l.bStartedAt = host.now()
    waitForBOutput(p, l)
    deck.playForOverlap(p.b, atMs / 1000)
    event("TRANSITION_SECOND_DECK_STARTED", "bar=${BlendTrace.fmt("%.2f", l.bar)}")
}

/**
 * Доли B держатся за сеткой перехода: крупный уход — перемоткой, средний — подстройкой скорости, но только пока B тихий:
 * каждая запись скорости или перемотка слышимого B — дыра в звуке (`DefaultAudioSink` сливает цепочку, `BlendDeckDsp.flush()`
 * обнуляет фильтры и эхо). Слышимый B держит ту скорость, что есть, и идёт как идёт: лучше чуть не в бит, чем провал.
 */
private fun BlendController.syncB(p: Pairing, deck: BlendDeckControl, bar: Double, secPerBar: Double) {
    val base = rateB(p)
    val l = live ?: return
    if (!p.plan.sync) {
        setRate(deck, base)
        return
    }
    val wantMs = BlendTimeline.expectedB(p.plan, p.anB, bar)
    val rate = if (deck.rate > 0) deck.rate else 1.0
    val errMs = (deck.currentTime * 1000 - wantMs) / rate
    phaseErrMs = errMs
    val now = host.now()
    val seeking = now - l.lastSeekAt < SEEK_HOLD_SEC
    val quietNow = gainB(p, bar) < AUDIBLE_GAIN
    if (abs(errMs) > PHASE_SEEK_MS && wantMs >= 0 && !seeking) {
        // тихий сейчас и к концу перемотки (кривая может и падать, не только расти)
        val ahead = bar + SEEK_LOOKAHEAD_SEC / max(1e-3, secPerBar)
        val quiet = max(gainB(p, bar), gainB(p, ahead)) < AUDIBLE_GAIN
        if (quiet && l.seeks < MAX_SEEKS) {
            l.seeks += 1
            l.lastSeekAt = now
            // провал громкости на 10 мс, потом перемотка (дек сам): как на ПК, цель — с запасом на этот провал
            // The corrective seek can reset audio again, even though B was previously proven.
            // Keep A at full gain until the new output epoch has been confirmed.
            waitForBOutput(p, l)
            deck.blendSeek((wantMs + base * DIP_SEC * 1000) / 1000)
            return
        }
    }
    // слышимого B скоростью не подстраиваем; пока идёт перемотка — тоже (время B стоит, фазу не меряем)
    if (!quietNow || seeking) return
    val target = if (abs(errMs) <= PHASE_OK_MS) {
        0.0
    } else {
        BlendMath.clamp(errMs / 1000, -CORR_MAX, CORR_MAX).let { corr -> (if (corr > 0) 1.0 else -1.0) * max(CORR_MIN, abs(corr)) }
    }
    l.corr = target
    setRate(deck, base * (1 - l.corr))
}

/**
 * Скорость дека. Каждая запись `PlaybackParameters` на играющем деке — дыра: ступенька не меньше `RATE_EPS_REL` и не чаще
 * раза в `RATE_HOLD_SEC`; большой скачок и установка «с места» ([immediate]) идут сразу. Чужую запись (скорость дека сменили
 * не мы) тоже не задерживаем.
 */
internal fun BlendController.setRate(deck: BlendDeckControl, rate: Double, immediate: Boolean = false) {
    val diff = abs(deck.rate - rate)
    if (diff <= rate * RATE_EPS_REL) return
    val now = host.now()
    if (!immediate && diff < rate * RATE_JUMP) {
        val memo = rateMemo[deck]
        if (memo != null && abs(memo.value - deck.rate) < 1e-4 && now - memo.at < RATE_HOLD_SEC) return
    }
    deck.rate = rate
    rateMemo[deck] = RateMemo(rate, now)
}

// MARK: - промоут и конец

/**
 * B стал текущим: плеер принимает играющий дек; A догорает по кривой и освобождается через 300 мс — а у «Эха»
 * (`promoteBar < endBar`) его отпускает `wrapUp`: хвост эха A ещё звучит, пауза через 300 мс его оборвала бы.
 */
internal fun BlendController.promote() {
    val p = pair ?: return
    val l = live ?: return
    val deckB = l.deckB ?: return
    val deckA = p.deckA
    event("TRANSITION_PROMOTING_STARTED", 0.0, "bar=${BlendTrace.fmt("%.2f", l.bar)}")
    event("PROMOTE_STARTED", 0.0, "listened_ms=${Math.round((host.now() - l.bStartedAt) * 1000)}")
    flushStalls(l)
    l.promoted = true
    l.promoteAt = host.now()
    phase = BlendPhase.PROMOTING
    done = BlendDone(p.a, p.b, p.plan.kind, BlendController.stat(p.plan, p.anA, p.anB))
    // B уже звучит — в снимке его `state` и `vol`
    event("PROMOTE_NEW_DECK_ACTIVATED")
    val switchStart = host.now()
    host.promote(deckB, (host.now() - l.bStartedAt) * 1000)
    event("PROMOTE_PRIMARY_DECK_SWITCHED", host.now() - switchStart)
    if (p.curves.promoteBar >= p.curves.endBar) later(CANCEL_SEC) { releaseA(l, deckA) }
}

internal fun BlendController.releaseA(l: Live, deckA: BlendDeckControl) {
    if (l.aReleased) return
    l.aReleased = true
    host.release(deckA)
    event("PROMOTE_COMPLETED", host.now() - l.promoteAt)
    // сведение уже доиграло (settle), ждали только отпускания A
    if (l.settled) complete(l.aborted)
}

/**
 * Конец перехода: A уходит в тишину и отпускается, B — в нейтраль. Скорость B здесь НЕ пишем: каждая запись
 * `PlaybackParameters` на играющем деке — обрыв звука (раньше тут была ступенька к собственной скорости B — «дыра в
 * момент передачи дека», 1.0.1). B доигрывает на коэффициенте, на котором его свели, а `host.hold(false)` отдаёт плееру
 * решение: `BlendRateReturn` ведёт дек к цели (скорость пользователя, «В темпе трека» или 1×), когда цепочка успокоится;
 * в `SoundPrefs` и в `rateA` следующего плана коэффициент не попадает (P0 2026-12-18, `docs/BLEND.md` §6.3).
 * Менять в трёх местах: iPhone `BlendController.swift`, ПК `controller.svelte.ts`, здесь.
 */
internal fun BlendController.wrapUp(sec: Double) {
    val p = pair ?: return
    val l = live ?: return
    val deckA = p.deckA
    deckA.blendRamp(BlendRamp.gain(0.0, sec))
    later(sec) {
        releaseA(l, deckA)
        deckA.blendStart(null, 0.0)
    }
    val deckB = l.deckB
    if (deckB != null) {
        // к концу перехода поправка громкости уже 1 (`BlendTimeline.trim`); оборвали раньше — остаток уходит плавно
        val trim = BlendTimeline.trim(p.curves, BlendSide.B, l.bar, p.gainMul)
        deckB.blendRamp(BlendRamp.values(p.curves.rest.with(DeckParam.GAIN, trim), sec))
        if (trim != 1.0) deckB.blendRamp(BlendRamp.gain(1.0, GAIN_SETTLE_SEC))
    }
    host.hold(false)
    l.settleFrom = host.now()
    l.paused = false
    if (timer == null) loop()
}

/** После перехода сдвиг тона B плавно уходит за 8 тактов. */
private fun BlendController.settle(p: Pairing, from: Double, now: Double) {
    val sec = SHIFT_SETTLE_BARS * 240 / p.plan.tempoB
    val x = if (p.plan.shift != 0.0) (now - from) / sec else 1.0
    live?.deckB?.blendShift(if (x >= 1) 1.0 else BlendController.ratio(p.plan.shift * (1 - x)))
    if (x >= 1) reset()
}

// MARK: - отложенные дела

internal fun BlendController.later(sec: Double, run: () -> Unit) {
    jobSeq += 1
    val id = jobSeq
    val t = host.after(sec) { runJob(id) }
    jobs[id] = BlendJob(t, run)
}

private fun BlendController.runJob(id: Int) {
    val job = jobs.remove(id) ?: return
    job.run()
}

/** Закончить очистку старых деков до того, как один из них займёт новое сведение или обычный кроссфейд. */
internal fun BlendController.finishPendingReleases() {
    for (id in jobs.keys.sorted()) {
        val job = jobs.remove(id) ?: continue
        job.timer.cancel()
        job.run()
    }
}

internal fun BlendController.drop(): Boolean {
    live?.deckB?.let { host.release(it) }
    // план сбросили до передачи дека — провал; после (переход дошёл, ждём отпускания A) — это не провал: `TRANSITION_COMPLETED`
    // напишет `releaseA`
    val l = live
    if (l != null && l.settleFrom == null && !l.promoted) fail("сброс_плана")
    reset()
    return false
}

internal fun BlendController.reset() {
    val ended = live
    if (ended != null) flushStalls(ended)
    val held = ended != null && ended.settleFrom == null
    token += 1
    stopTimer()
    choosePair(null)
    live = null
    current = null
    phase = BlendPhase.IDLE
    phaseErrMs = 0.0
    if (held) host.hold(false)
    // конец перехода: B в нейтрали, удержание снято. Не отпущен A — `TRANSITION_COMPLETED` напишет `releaseA`
    if (traceActive && ended != null) {
        if (ended.promoted && !ended.aReleased) ended.settled = true else complete(ended.aborted)
    }
}

internal fun BlendController.prerollAtMs(p: Pairing): Double = BlendController.prerollAtMs(p)
