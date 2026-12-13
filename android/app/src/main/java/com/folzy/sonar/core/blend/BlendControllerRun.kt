package com.folzy.sonar.core.blend

import com.folzy.sonar.core.blend.BlendController.Companion.A_REST_SEC
import com.folzy.sonar.core.blend.BlendController.Companion.CANCEL_SEC
import com.folzy.sonar.core.blend.BlendController.Companion.CORR_MAX
import com.folzy.sonar.core.blend.BlendController.Companion.CORR_MIN
import com.folzy.sonar.core.blend.BlendController.Companion.DIP_SEC
import com.folzy.sonar.core.blend.BlendController.Companion.GAIN_SETTLE_SEC
import com.folzy.sonar.core.blend.BlendController.Companion.MAX_SEEKS
import com.folzy.sonar.core.blend.BlendController.Companion.PHASE_OK_MS
import com.folzy.sonar.core.blend.BlendController.Companion.PHASE_SEEK_MS
import com.folzy.sonar.core.blend.BlendController.Companion.PLAY_LEAD_SEC
import com.folzy.sonar.core.blend.BlendController.Companion.RATE_EPS_REL
import com.folzy.sonar.core.blend.BlendController.Companion.SEEK_HOLD_SEC
import com.folzy.sonar.core.blend.BlendController.Companion.SHIFT_SETTLE_BARS
import com.folzy.sonar.core.blend.BlendController.Companion.TICK_SEC
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

// Ход перехода: предзагрузка B, тики, подстройка фазы, промоут и конец — порт середины
// `ios/Sonar/Core/Blend/BlendController.swift` ↔ `windows/src/player/blend/controller.svelte.ts`; менять во всех
// местах и в тестах. Состояние и команды снаружи — `BlendController.kt`.

internal fun BlendController.preroll() {
    val p = pair ?: return
    flush()
    phase = BlendPhase.PREROLLING
    current = BlendCurrent(p.a, p.b, p.plan)
    live = Live(bar = barOfA(p), lastNow = host.now())
    host.hold(true)
    val stamp = token
    val startSec = BlendTimeline.expectedB(p.plan, p.anB, p.bStartBar) / 1000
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
        if (deck != null) host.release(deck)
        failed = p.pairKey
        reset()
        phase = BlendPhase.FALLBACK
        onFallback?.invoke(BlendController.stat(p.plan, p.anA, p.anB))
        return
    }
    l.deckB = deck
    p.deckA.blendStart(
        BlendDeckProgram(p.curves, BlendSide.A, p.gainMul, BlendBarMap.a(p.plan, p.anA)),
        p.curves.echoDelaySec,
    )
    deck.blendStart(
        BlendDeckProgram(p.curves, BlendSide.B, p.gainMul, BlendBarMap.b(p.plan, p.anB)),
        p.curves.echoDelaySec,
    )
    deck.preservesPitch = !p.soundB.linked
    setRate(deck, rateB(p, max(0.0, p.bStartBar)))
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
    // журнал перехода — с тика контроллера, а не текущего дека: тот может стоять, а переход идёт
    host.trace()
    val now = host.now()
    val from = l.settleFrom
    if (from != null) {
        settle(p, from, now)
        return
    }
    val secPerBar = advance(p, l, now)
    if (!l.promoted) syncA(p, l.bar)
    val deckB = l.deckB ?: return
    if (!l.bPlaying && (p.bStartBar - l.bar) * secPerBar <= PLAY_LEAD_SEC) startB(p, deckB)
    val after = live ?: return
    if (after.bPlaying && phase == BlendPhase.PREROLLING && after.bar >= min(0.0, p.bStartBar)) {
        phase = BlendPhase.RUNNING
    }
    if (after.bPlaying && !after.promoted) syncB(p, deckB, after.bar)
    if (after.bPlaying && !after.promoted && after.bar >= p.curves.promoteBar) promote()
    val end = live
    if (end != null && end.promoted && end.settleFrom == null && end.bar >= p.curves.endBar) wrapUp(A_REST_SEC)
}

/** Такт сейчас: до промоута — по A, после — по часам и темпу перехода. Возвращает секунд на такт. */
private fun BlendController.advance(p: Pairing, l: Live, now: Double): Double {
    if (!l.promoted) {
        l.bar = barOfA(p)
        l.lastNow = now
        val rate = p.deckA.rate
        return BlendPlanner.barMs(p.anA) / 1000 / (if (rate > 0) rate else 1.0)
    }
    val secPerBar = 240 / (BlendMix.tempoAt(p.plan, l.bar) ?: p.plan.tempoA)
    l.bar += (now - l.lastNow) / secPerBar
    l.lastNow = now
    return secPerBar
}

internal fun barOfA(p: Pairing): Double = (p.deckA.currentTime * 1000 - p.plan.outMs) / BlendPlanner.barMs(p.anA)

private fun BlendController.syncA(p: Pairing, bar: Double) {
    val tempo = BlendMix.tempoAt(p.plan, bar) ?: return
    setRate(p.deckA, tempo / p.anA.bpm)
}

internal fun rateB(p: Pairing, bar: Double): Double {
    val tempo = BlendMix.tempoAt(p.plan, bar) ?: return p.soundB.rate
    return tempo * p.plan.beatRatio / p.anB.bpm
}

private fun BlendController.startB(p: Pairing, deck: BlendDeckControl) {
    val l = live ?: return
    val atMs = BlendTimeline.expectedB(p.plan, p.anB, l.bar)
    if (atMs < 0) return
    deck.currentTime = atMs / 1000
    l.bPlaying = true
    l.bStartedAt = host.now()
    deck.play()
}

/** Доли B держатся за сеткой перехода: мелкий уход — подстройкой скорости, крупный — перемоткой. */
private fun BlendController.syncB(p: Pairing, deck: BlendDeckControl, bar: Double) {
    val base = rateB(p, bar)
    if (!p.plan.sync) {
        setRate(deck, base)
        return
    }
    val wantMs = BlendTimeline.expectedB(p.plan, p.anB, bar)
    val rate = if (deck.rate > 0) deck.rate else 1.0
    val errMs = (deck.currentTime * 1000 - wantMs) / rate
    phaseErrMs = errMs
    if (abs(errMs) > PHASE_SEEK_MS && wantMs >= 0) {
        val now = host.now()
        val l = live
        if (l != null && l.seeks < MAX_SEEKS && now - l.lastSeekAt >= SEEK_HOLD_SEC) {
            l.seeks += 1
            l.lastSeekAt = now
            // провал громкости на 10 мс, потом перемотка (дек сам): как на ПК, цель — с запасом на этот провал
            deck.blendSeek((wantMs + base * DIP_SEC * 1000) / 1000)
            setRate(deck, base)
            return
        }
        // перемотка ещё идёт или лимит вышел — только скорость, звук не рвём
        if (l != null && now - l.lastSeekAt < SEEK_HOLD_SEC) {
            setRate(deck, base)
            return
        }
    }
    if (abs(errMs) <= PHASE_OK_MS) {
        setRate(deck, base)
        return
    }
    val corr = BlendMath.clamp(errMs / 1000, -CORR_MAX, CORR_MAX)
    val sign = if (corr > 0) 1.0 else -1.0
    setRate(deck, base * (1 - sign * max(CORR_MIN, abs(corr))))
}

/** B стал текущим: плеер принимает играющий дек; A догорает по кривой и через 300 мс освобождается. */
internal fun BlendController.promote() {
    val p = pair ?: return
    val l = live ?: return
    val deckB = l.deckB ?: return
    val deckA = p.deckA
    l.promoted = true
    phase = BlendPhase.PROMOTING
    done = BlendDone(p.a, p.b, p.plan.kind, BlendController.stat(p.plan, p.anA, p.anB))
    host.promote(deckB, (host.now() - l.bStartedAt) * 1000)
    later(CANCEL_SEC) { releaseA(l, deckA) }
}

internal fun BlendController.releaseA(l: Live, deckA: BlendDeckControl) {
    if (l.aReleased) return
    l.aReleased = true
    host.release(deckA)
}

/** Конец перехода: A уходит в тишину и отпускается, B — в нейтраль и к своей скорости. */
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
        setRate(deckB, p.soundB.rate)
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

/** Отложенное прошлого перехода — сейчас (новый не ждёт, пока старый B отпустят). */
private fun BlendController.flush() {
    for (id in jobs.keys.sorted()) {
        val job = jobs.remove(id) ?: continue
        job.timer.cancel()
        job.run()
    }
}

internal fun BlendController.drop(): Boolean {
    live?.deckB?.let { host.release(it) }
    reset()
    return false
}

internal fun BlendController.reset() {
    val held = live != null && live?.settleFrom == null
    token += 1
    stopTimer()
    choosePair(null)
    live = null
    current = null
    phase = BlendPhase.IDLE
    phaseErrMs = 0.0
    if (held) host.hold(false)
}

internal fun BlendController.setRate(deck: BlendDeckControl, rate: Double) {
    if (abs(deck.rate - rate) > rate * RATE_EPS_REL) deck.rate = rate
}

internal fun BlendController.prerollAtMs(p: Pairing): Double = BlendController.prerollAtMs(p)
