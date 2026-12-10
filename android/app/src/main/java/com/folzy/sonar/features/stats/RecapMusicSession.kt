package com.folzy.sonar.features.stats

import android.content.Context
import com.folzy.sonar.core.history.TrackStat
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.stats.RecapMusic
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.PlayerController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Музыка итогов — порт `RecapMusicSession` iPhone (`ios/Sonar/Features/Stats/RecapMusicSession.swift`), менять в обоих
// местах: включает трек №1 периода через обычный плеер (`PlayerController.beginRecap`), плавно набирает громкость и при
// закрытии гасит и возвращает то, что играло до итогов. Листание карточек её не трогает. Очередь, историю и возврат
// прежнего ведёт `playback/RecapSession.kt`; здесь — выбор трека, ожидание старта и кривая громкости (`RecapMusic.fade`).

/** Как идёт запуск трека итогов: ждём, пошёл, не открылся или его место заняло своё. */
internal enum class RecapStart { Waiting, Started, Failed, TakenOver }

/**
 * Что сказать о запуске [ref] по состоянию плеера. [seen] — состояние с этим треком итогов уже видели: после этого
 * «итоги закончились» значит, что пользователь включил своё (до этого — просто команда ещё не дошла до плеера).
 */
internal fun recapStartVerdict(state: PlaybackState, ref: String, seen: Boolean): RecapStart {
    if (!state.isRecap || state.current?.ref != ref) return if (seen) RecapStart.TakenOver else RecapStart.Waiting
    if (state.failedRef == ref) return RecapStart.Failed
    return if (state.isPlaying && !state.isLoading) RecapStart.Started else RecapStart.Waiting
}

object RecapMusicSession {
    /** Настройка `stats.recap_music` (SharedPreferences "settings"), по умолчанию включена — как на iPhone и ПК. */
    const val SETTING_KEY = "stats.recap_music"
    private const val PREFS = "settings"
    private const val STEP_MS = 30L
    private const val POLL_MS = 100L

    /** Сколько ждём, пока трек запустится, прежде чем считать, что он не играет. */
    private const val START_TIMEOUT_MS = 10_000L
    private const val NANOS_PER_SECOND = 1_000_000_000.0

    /** Одна на приложение: закрыли и сразу открыли итоги — второе открытие не гасит свою музыку. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var active = false
    private var generation = 0

    /** Последний выставленный множитель громкости — затухание начинается с него, без скачка. */
    private var gain = 0.0

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(SETTING_KEY, true)

    /** Кнопка звука: переключить настройку; включили — играть, выключили — погасить. Вернёт новое значение. */
    fun toggle(context: Context, player: PlayerController, top: List<TrackStat>): Boolean {
        val on = !isEnabled(context)
        prefs(context).edit().putBoolean(SETTING_KEY, on).apply()
        if (on) start(context, player, top) else close()
        return on
    }

    /** Включить трек №1; повторный вызов (листание, перерисовка) ничего не делает. */
    fun start(context: Context, player: PlayerController, top: List<TrackStat>) {
        if (active || !isEnabled(context) || top.isEmpty()) return
        active = true
        generation += 1
        val run = generation
        gain = 0.0
        scope.launch { playFirstAvailable(player, top, run) }
    }

    /** Закрыли итоги или выключили звук (из любого места: гасим на своём scope, экран к этому моменту уже ушёл). */
    fun close() {
        scope.launch { stop() }
    }

    private suspend fun playFirstAvailable(player: PlayerController, top: List<TrackStat>, run: Int) {
        val tried = HashSet<String>()
        while (true) {
            val track = RecapMusic.pick(top, allowed = { !OfflineFlag.isOn }, skip = tried) ?: break
            tried.add(track.ref)
            if (run != generation) return
            // пульт включён (звук на ПК) — музыки итогов не будет, остальные треки топа не пробуем
            if (!player.beginRecap(track, t("Итоги"))) break
            when (waitStarted(track, run)) {
                RecapStart.Started -> return ramp(rising = true, RecapMusic.FADE_IN_SECONDS, run)
                RecapStart.TakenOver -> {
                    // пока грузилось, включили своё — не перебиваем
                    if (run != generation) return
                    active = false
                    PlaybackService.commands.endRecap()
                    return
                }
                else -> if (run != generation) return
            }
        }
        // играть нечем — итоги без музыки, прежнее состояние на месте
        if (run == generation) stop(instant = true)
    }

    /** Закрыли итоги или выключили звук: гасим и возвращаем прежнюю очередь на паузе. */
    private suspend fun stop(instant: Boolean = false) {
        if (!active) return
        active = false
        generation += 1
        val run = generation
        if (!instant && PlaybackService.state.value.isRecap) ramp(rising = false, RecapMusic.FADE_OUT_SECONDS, run)
        // перезапустили — снимок остаётся следующему start
        if (run != generation) return
        PlaybackService.commands.endRecap()
    }

    /** Ждём, пока трек пойдёт; [RecapStart.Failed] — не открылся или вышло время, [RecapStart.TakenOver] — его заменил чужой. */
    private suspend fun waitStarted(track: Track, run: Int): RecapStart {
        var seen = false
        var waited = 0L
        while (waited < START_TIMEOUT_MS && run == generation) {
            val state = PlaybackService.state.value
            val verdict = recapStartVerdict(state, track.ref, seen)
            if (verdict != RecapStart.Waiting) return verdict
            seen = seen || (state.isRecap && state.current?.ref == track.ref)
            delay(POLL_MS)
            waited += POLL_MS
        }
        return RecapStart.Failed
    }

    /** Плавное изменение множителя громкости; прервётся, если сессию перезапустили. */
    private suspend fun ramp(rising: Boolean, seconds: Double, run: Int) {
        val startedAt = System.nanoTime()
        val from = if (rising) 1.0 else gain
        while (run == generation) {
            val elapsed = (System.nanoTime() - startedAt) / NANOS_PER_SECOND / seconds
            gain = RecapMusic.fade(elapsed, rising) * from
            PlaybackService.commands.setRecapGain(gain.toFloat())
            if (elapsed >= 1) return
            delay(STEP_MS)
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
