package com.folzy.sonar.playback

import kotlin.math.abs

// Возврат скорости дека после сведения (P0, docs/SONAR_PARALLEL_PLAYER_MIX_DEEP.md «C и D»): B играет на временном
// коэффициенте перехода (1.05 / 0.97 / 0.93), а после передачи дека плавно уходит к цели — скорости пользователя или 1×.
// Коэффициент не попадает в `SoundPrefs`, план следующего перехода и стартовую скорость «В темпе трека».
// Чистая логика без Android: время — секунды, которые даёт сервис.
//
// Почему ступенями и не сразу: у ExoPlayer каждая запись `PlaybackParameters` сливает цепочку процессоров и сбрасывает
// её (`DefaultAudioSink.afterDrainParameters` → `AudioProcessingPipeline.flush` → `BlendDeckDsp.clear()`). Пока цепочка
// сведения на деке B работает (рампы громкости и фильтров, уход сдвига тона за 8 тактов), сброс — это щелчок или дыра
// (обрыв ~100 мс в 1.0.1). Поэтому возврат ждёт, пока сведение закончится и дек станет обычным (`quiet`) и рампы
// конца перехода доиграют ([QUIET_SEC]), и только потом едет мелкими шагами по smoothstep: у краёв шаги почти нулевые.
// ПК делает то же своим механизмом (`windows/src/player/rate-glide.ts`, `<audio>` меняет скорость без сброса).

internal class BlendRateReturn {
    /** Возврат ещё не закончен: скоростью дека правит он, а не `applySound`. */
    var active: Boolean = false
        private set

    private var from = 1.0
    private var releasedAt = 0.0
    private var startAt: Double? = null
    private var lastTarget = Double.NaN
    private var written = Double.NaN

    /** Скорость, на которой дек играет сейчас (записанная возвратом), пока возврат идёт; иначе null. Для экрана и часов текста. */
    val heardSpeed: Double? get() = if (active && !written.isNaN()) written else null

    /** Удержание снято после передачи дека: дек играет на [deckSpeed], возврат начнётся, когда цепочка успокоится. */
    fun begin(deckSpeed: Double, now: Double) {
        active = true
        from = deckSpeed
        written = deckSpeed
        releasedAt = now
        startAt = null
        lastTarget = Double.NaN
    }

    /** Отменить без записи: новый трек, ручная смена звука (её пишет `applySound`), комната. */
    fun cancel() {
        active = false
        startAt = null
    }

    /**
     * Дописать сразу: следующий переход (скоростью дальше правит сведение), перемотка (плеер и так сбрасывает цепочку).
     * Возвращает цель, если возврат шёл, иначе null.
     */
    fun finish(target: Double): Double? {
        if (!active) return null
        cancel()
        return target
    }

    /**
     * Шаг таймера. [target] — цель сейчас (`SoundPrefs` с учётом комнаты), [quiet] — сведение закончилось и дек обычный,
     * [playing] — дек играет (`exo.isPlaying`: false и на паузе, и пока плеер буферизует). Возвращает скорость, которую
     * надо записать в дек, или null — писать нечего.
     */
    fun step(now: Double, target: Double, quiet: Boolean, playing: Boolean): Double? {
        if (!active) return null
        // на паузе и при буферизации запись не слышна — сразу цель, не ждём [QUIET_SEC]. Но если цепочка сведения ещё
        // работает (рампы, уход сдвига тона B), её сброс — щелчок или дыра: ждём, пока она станет тихой
        if (!playing) return if (quiet) finish(target) else null
        val started = startAt
        if (started == null) {
            if (!quiet || now - releasedAt < QUIET_SEC) return null
            if (abs(from - target) < MIN_STEP) return finish(target)
            startAt = now
            lastTarget = target
            return null
        }
        // цель сменилась на ходу (не человеком — например, вошли в комнату): едем к новой от того, что уже записано
        if (abs(target - lastTarget) > TARGET_EPS) {
            from = written
            startAt = now
            lastTarget = target
            return null
        }
        val k = (now - started) / GLIDE_SEC
        if (k >= 1) return finish(target)
        val v = from + (target - from) * smoothstep(k)
        if (abs(v - written) < MIN_STEP) return null
        written = v
        return v
    }

    companion object {
        /** Сколько длится выезд, с. Как ПК (1,5 с), плюс запас на редкие шаги. */
        const val GLIDE_SEC = 2.0

        /** Шаг таймера сервиса, мс. */
        const val STEP_MS = 100L

        /** Пауза после конца сведения: рампы громкости B (`GAIN_SETTLE_SEC`) и хвост A (`A_REST_SEC`) доиграли. */
        const val QUIET_SEC = 2.0

        /** Разница меньше — не пишем: каждая запись сбрасывает цепочку. */
        const val MIN_STEP = 0.001

        private const val TARGET_EPS = 1e-6

        private fun smoothstep(k: Double): Double = k * k * (3 - 2 * k)
    }
}
