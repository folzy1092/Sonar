package com.folzy.sonar.playback

import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

// Скорость после сведения (P0, docs/SONAR_PARALLEL_PLAYER_MIX_DEEP.md «C и D»): временный коэффициент перехода живёт
// только в деке и после передачи дека плавно уходит к цели; в `SoundPrefs` (экран, план следующего перехода `rateA`,
// стартовая скорость «В темпе трека») он не попадает. Сверено с ПК (`windows/src/player/blend-rate-return.test.ts`).

private class RateStore : SoundStore {
    val map = mutableMapOf<String, Any>()

    override fun getString(key: String) = map[key] as String?

    override fun getBoolean(key: String, default: Boolean) = map[key] as Boolean? ?: default

    override fun putString(key: String, value: String) {
        map[key] = value
    }

    override fun putBoolean(key: String, value: Boolean) {
        map[key] = value
    }
}

/**
 * Склейка как в `PlaybackService` (`onDecksPromoted` → `holdRate(false)` → таймер `startRateReturn`, `applySound`,
 * `resetTrackRate`), с управляемым временем и деком, который пишет в журнал каждую запись `PlaybackParameters`.
 */
private class ServiceSim {
    val prefs = SoundPrefs(RateStore())
    val hold = BlendHoldSound()
    val back = BlendRateReturn()
    var now = 100.0
    var deckSpeed = 1f
    var deckPitch = 1f
    var playing = true
    var blendActive = false
    var holding = false
    val writes = mutableListOf<Pair<Float, Float>>()

    private fun write(speed: Double) {
        val s = prefs.state.value
        val (sp, pi) = SoundMath.playbackParams(speed, s.pitch, s.pitchLinked)
        if (sp == deckSpeed && pi == deckPitch) return
        deckSpeed = sp
        deckPitch = pi
        writes += sp to pi
    }

    /** `rateA` следующего плана: `ServiceDecks.tick(heardSound().exactRate)`. */
    val planRate: Double get() = prefs.state.value.exactRate

    fun applySound() {
        val s = prefs.state.value
        if (holding) return
        if (!hold.shouldWrite(s)) return
        back.cancel()
        write(s.exactRate)
    }

    /** Переход: удержание, дек B тихо ставится на коэффициент [k], передача дека, конец перехода. */
    fun blend(k: Float) {
        holding = true
        hold.onHold()
        back.finish(planRate)?.let(::write)
        blendActive = true
        // B ставится на темп A, пока тихий — это делает сведение, не `applySound`
        deckSpeed = k
        deckPitch = SoundMath.playbackParams(k.toDouble(), prefs.state.value.pitch, prefs.state.value.pitchLinked).second
        writes.clear()
        // onDecksPromoted
        hold.onNewTrack()
        back.cancel()
        prefs.resetRate()
        hold.onPromoted(prefs.state.value)
        applySound()
        // wrapUp → hold(false)
        holding = false
        val r = hold.release(prefs.state.value, inRoom = false, deckSpeed = deckSpeed, deckPitch = deckPitch)
        if (r.outcome == HoldOutcome.GLIDE) back.begin(r.speed, now)
        applySound()
    }

    fun tick(sec: Double) {
        val end = now + sec
        while (now < end - 1e-9) {
            now += BlendRateReturn.STEP_MS / 1000.0
            back.step(now, planRate, quiet = !holding && !blendActive, playing = playing)?.let(::write)
        }
    }
}

class BlendRateReturnTest {
    private val full = BlendRateReturn.QUIET_SEC + BlendRateReturn.GLIDE_SEC + 0.5

    private fun assertSmooth(writes: List<Pair<Float, Float>>, from: Double, to: Double) {
        assertTrue(writes.isNotEmpty())
        assertEquals(to.toFloat(), writes.last().first)
        // каждая запись сбрасывает цепочку — их немного: не больше шагов таймера за выезд
        assertTrue(writes.size <= (BlendRateReturn.GLIDE_SEC * 1000 / BlendRateReturn.STEP_MS).toInt() + 1, "записей ${writes.size}")
        var prev = from
        for ((speed, _) in writes) {
            // smoothstep шагом 0,1 с за 2 с: не больше 8 % разницы за шаг, монотонно к цели
            assertTrue(abs(speed - prev) <= abs(to - from) * 0.08 + 1e-6, "скачок $prev → $speed")
            assertTrue(Math.signum(to - from) * (speed - prev) >= -1e-6)
            prev = speed.toDouble()
        }
    }

    @Test
    fun eachCoefficientReturnsToOneAndNeverReachesSoundPrefs() {
        for (k in listOf(1.05f, 0.97f, 0.93f)) {
            val sim = ServiceSim()
            sim.blend(k)
            // сразу после передачи дека: экран и план следующего перехода — 1×, дек ещё на коэффициенте
            assertEquals(1.0, sim.planRate, "коэффициент $k")
            assertEquals(1.0, sim.prefs.state.value.rate)
            assertEquals(k, sim.deckSpeed)
            sim.blendActive = false
            sim.tick(full)
            assertSmooth(sim.writes, k.toDouble(), 1.0)
            assertEquals(1f, sim.deckSpeed)
            assertFalse(sim.back.active)
            assertEquals(1.0, sim.planRate)
        }
    }

    @Test
    fun waitsForBlendChainToSettleBeforeWriting() {
        val sim = ServiceSim()
        sim.blend(1.05f)
        // сдвиг тона B ещё уходит (8 тактов) — цепочку не сбрасываем, сколько бы это ни длилось
        sim.tick(6.0)
        assertTrue(sim.writes.isEmpty())
        sim.blendActive = false
        sim.tick(BlendRateReturn.GLIDE_SEC + 0.5)
        assertSmooth(sim.writes, 1.05, 1.0)

        // сдвига тона нет — сведение кончается сразу, но рампы громкости после передачи дека идут ещё QUIET_SEC
        val quick = ServiceSim()
        quick.blend(0.93f)
        quick.blendActive = false
        quick.tick(BlendRateReturn.QUIET_SEC - 0.3)
        assertTrue(quick.writes.isEmpty())
        quick.tick(BlendRateReturn.GLIDE_SEC + 0.8)
        assertSmooth(quick.writes, 0.93, 1.0)
    }

    @Test
    fun chainAtoBtoCDoesNotInherit() {
        val sim = ServiceSim()
        sim.blend(1.05f)
        sim.blendActive = false
        sim.tick(full)
        assertEquals(1f, sim.deckSpeed)
        // план B→C — от 1×, а не от 1.05
        assertEquals(1.0, sim.planRate)
        sim.blend(0.93f)
        assertEquals(1.0, sim.planRate)
        sim.blendActive = false
        sim.tick(full)
        assertSmooth(sim.writes, 0.93, 1.0)
        sim.blend(0.97f)
        sim.blendActive = false
        sim.tick(full)
        assertEquals(1f, sim.deckSpeed)
        assertEquals(1.0, sim.planRate)
    }

    @Test
    fun userTargetOtherThanOne() {
        val back = BlendRateReturn()
        back.begin(1.26, 0.0)
        var t = 0.0
        var last = 1.26
        while (back.active) {
            t += 0.1
            back.step(t, 1.2, quiet = true, playing = true)?.let { last = it }
            assertTrue(t < 10)
        }
        assertEquals(1.2, last)
    }

    @Test
    fun linkedPitchFollowsSpeedOwnPitchStays() {
        val linked = ServiceSim()
        linked.prefs.setPitchLinked(true)
        linked.blend(1.05f)
        linked.blendActive = false
        linked.tick(full)
        linked.writes.forEach { (speed, pitch) -> assertEquals(speed, pitch) }

        val own = ServiceSim()
        own.prefs.setPitch(2.0)
        own.blend(0.93f)
        own.blendActive = false
        own.tick(full)
        val ratio = SoundMath.pitchRatio(2.0).toFloat()
        own.writes.forEach { (_, pitch) -> assertEquals(ratio, pitch) }
        assertEquals(2.0, own.prefs.state.value.pitch)
    }

    @Test
    fun pauseFinishesAtTargetWithoutResuming() {
        val sim = ServiceSim()
        sim.blend(1.05f)
        sim.blendActive = false
        sim.tick(BlendRateReturn.QUIET_SEC + 0.6)
        val mid = sim.deckSpeed
        assertTrue(mid < 1.05f && mid > 1f)
        sim.playing = false
        sim.tick(0.1)
        assertEquals(1f, sim.deckSpeed)
        assertFalse(sim.back.active)
        assertFalse(sim.playing)
        val count = sim.writes.size
        sim.tick(3.0)
        assertEquals(count, sim.writes.size)
    }

    @Test
    fun seekOrNextTransitionFinishAtTarget() {
        val back = BlendRateReturn()
        back.begin(0.93, 0.0)
        assertNull(back.step(0.1, 1.0, quiet = true, playing = true))
        assertEquals(1.0, back.finish(1.0))
        assertFalse(back.active)
        assertNull(back.finish(1.0))
        assertNull(back.step(5.0, 1.0, quiet = true, playing = true))
    }

    @Test
    fun manualChangeDuringReturnCancelsIt() {
        val sim = ServiceSim()
        sim.blend(1.05f)
        sim.blendActive = false
        sim.tick(BlendRateReturn.QUIET_SEC + 0.6)
        sim.prefs.setRate(1.3)
        sim.applySound()
        assertEquals(1.3f, sim.deckSpeed)
        assertFalse(sim.back.active)
        val count = sim.writes.size
        sim.tick(full)
        assertEquals(count, sim.writes.size)
        assertEquals(1.3f, sim.deckSpeed)
    }

    @Test
    fun manualChangeDuringTransitionIsApplied() {
        val sim = ServiceSim()
        sim.holding = true
        sim.hold.onHold()
        sim.deckSpeed = 0.97f
        sim.hold.onNewTrack()
        sim.prefs.resetRate()
        sim.hold.onPromoted(sim.prefs.state.value)
        sim.prefs.setRate(1.1)
        sim.applySound()
        assertEquals(0.97f, sim.deckSpeed)
        sim.holding = false
        val r = sim.hold.release(sim.prefs.state.value, false, sim.deckSpeed, sim.deckPitch)
        assertEquals(HoldOutcome.WRITE, r.outcome)
        sim.applySound()
        assertEquals(1.1f, sim.deckSpeed)
    }

    @Test
    fun newTrackOrQueueCancelsReturn() {
        val sim = ServiceSim()
        sim.blend(1.05f)
        // resetTrackRate: новый трек / новая очередь
        sim.hold.onNewTrack()
        sim.back.cancel()
        sim.prefs.resetRate()
        sim.blendActive = false
        sim.tick(full)
        assertTrue(sim.writes.isEmpty())
    }

    @Test
    fun cancelledTransitionLeavesAOnItsOwnSpeed() {
        val sim = ServiceSim()
        sim.prefs.setRate(1.15)
        sim.applySound()
        sim.writes.clear()
        sim.holding = true
        sim.hold.onHold()
        // переход сорван до передачи дека: A не трогали, B затих
        sim.holding = false
        val r = sim.hold.release(sim.prefs.state.value, false, sim.deckSpeed, sim.deckPitch)
        assertEquals(HoldOutcome.WRITE, r.outcome)
        assertFalse(sim.back.active)
        sim.applySound()
        sim.tick(full)
        assertTrue(sim.writes.isEmpty())
        assertEquals(1.15f, sim.deckSpeed)
    }

    @Test
    fun targetChangeMidGlideContinuesFromWrittenSpeed() {
        val back = BlendRateReturn()
        back.begin(1.05, 0.0)
        var t = BlendRateReturn.QUIET_SEC
        back.step(t, 1.0, quiet = true, playing = true)
        var last = 1.05
        repeat(8) {
            t += 0.1
            back.step(t, 1.0, quiet = true, playing = true)?.let { last = it }
        }
        // цель сменилась (комната): без скачка — дальше от записанного
        val writes = mutableListOf<Double>()
        while (back.active) {
            t += 0.1
            back.step(t, 1.1, quiet = true, playing = true)?.let { writes += it }
        }
        assertTrue(abs(writes.first() - last) < 0.01, "скачок $last → ${writes.first()}")
        assertEquals(1.1, writes.last())
    }

    @Test
    fun negligibleDifferenceFinishesWithoutGlide() {
        val back = BlendRateReturn()
        back.begin(1.0004, 0.0)
        assertEquals(1.0, back.step(BlendRateReturn.QUIET_SEC + 0.1, 1.0, quiet = true, playing = true))
        assertFalse(back.active)
    }

    /** Пауза и буферизация (`exo.isPlaying == false`) посреди сведения: запись сбросила бы работающую цепочку — ждём. */
    @Test
    fun pauseOrBufferingDuringActiveBlendWaitsForQuietChain() {
        val sim = ServiceSim()
        sim.blend(1.05f)
        sim.playing = false
        // цепочка B ещё работает (сдвиг тона, рампы): ни паузой, ни буферизацией писать нельзя, сколько бы они ни шли
        sim.tick(6.0)
        assertTrue(sim.writes.isEmpty())
        assertEquals(1.05f, sim.deckSpeed)
        assertTrue(sim.back.active)
        // сведение кончилось, дек всё ещё стоит (пауза / буферизация) — сразу цель, не дожидаясь QUIET_SEC и глайда
        sim.blendActive = false
        sim.tick(0.1)
        assertEquals(1f, sim.deckSpeed)
        assertEquals(1, sim.writes.size)
        assertFalse(sim.back.active)
    }

    @Test
    fun pauseAfterQuietFinishesWithoutWaitingQuietSec() {
        val back = BlendRateReturn()
        back.begin(1.05, 0.0)
        // сразу после конца сведения (до QUIET_SEC): на паузе запись не слышна — цель сейчас
        assertEquals(1.0, back.step(0.1, 1.0, quiet = true, playing = false))
        assertFalse(back.active)
        val busy = BlendRateReturn()
        busy.begin(1.05, 0.0)
        assertNull(busy.step(5.0, 1.0, quiet = false, playing = false))
        assertTrue(busy.active)
    }

    @Test
    fun heardSpeedFollowsWrittenValueWhileActive() {
        val back = BlendRateReturn()
        assertNull(back.heardSpeed)
        back.begin(1.05, 0.0)
        assertEquals(1.05, back.heardSpeed)
        var t = BlendRateReturn.QUIET_SEC
        back.step(t, 1.0, quiet = true, playing = true)
        var last = 1.05
        while (back.active) {
            t += 0.1
            back.step(t, 1.0, quiet = true, playing = true)?.let { last = it }
            if (back.active) assertEquals(last, back.heardSpeed)
        }
        assertNull(back.heardSpeed)
    }
}
