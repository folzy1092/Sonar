package com.folzy.sonar.features.shortcuts

import com.folzy.sonar.core.model.Track

// Что делать по `sonar://play/<цель>` — порт `QuickPlay.play` iPhone без экранов. Решение чистое (тестируется на JVM):
// списки и «перемешано ли» приходят снаружи, результат — что включить или что сказать тостом.

sealed interface QuickPlayPlan {
    /** Играть [tracks] с [index]; [contextKey] — подпись очереди (ключ словаря `t()`). */
    data class Queue(val tracks: List<Track>, val index: Int, val contextKey: String) : QuickPlayPlan

    /** Sonar Mix не играет — запустить заново (в сохранённом режиме). */
    data object WaveStart : QuickPlayPlan

    /** Sonar Mix на паузе — продолжить. */
    data object WaveResume : QuickPlayPlan

    /** Sonar Mix уже играет — ничего не делать (ярлык не должен ставить на паузу, в отличие от кнопки в приложении). */
    data object WaveKeep : QuickPlayPlan

    /** Включать нечего: [messageKey] — тост (ключ словаря `t()`). */
    data class Empty(val messageKey: String) : QuickPlayPlan
}

/** Что сейчас с Sonar Mix (не «волной по треку»): нет, на паузе или играет. */
enum class WaveMix {
    Off,
    Paused,
    Playing,
    ;

    companion object {
        /** Активна волна по лайкам ([ownWave]: `active` и без трека-основы) и есть текущий трек — иначе Mix не идёт. */
        fun of(ownWave: Boolean, hasCurrent: Boolean, isPlaying: Boolean): WaveMix = when {
            !ownWave || !hasCurrent -> Off
            isPlaying -> Playing
            else -> Paused
        }
    }
}

object QuickPlayLogic {
    private const val EMPTY_LIKED = "В Любимых пока пусто"

    /**
     * С какого трека начинать: с начала, а при включённом ⤮ — со случайного (как `playList` iPhone).
     * [random] получает размер списка и отдаёт индекс `0 until size`.
     */
    fun startIndex(size: Int, shuffle: Boolean, random: (Int) -> Int): Int =
        if (shuffle && size > 1) random(size).coerceIn(0, size - 1) else 0

    fun plan(
        target: PlayTarget,
        liked: List<Track>,
        capsule: List<Track>,
        shuffle: Boolean,
        waveMix: WaveMix = WaveMix.Off,
        random: (Int) -> Int,
    ): QuickPlayPlan = when (target) {
        // как `QuickPlay.swift`: Mix на паузе — продолжить, играет — не трогать, иначе запуск
        PlayTarget.Wave -> when (waveMix) {
            WaveMix.Off -> QuickPlayPlan.WaveStart
            WaveMix.Paused -> QuickPlayPlan.WaveResume
            WaveMix.Playing -> QuickPlayPlan.WaveKeep
        }
        PlayTarget.Liked -> queue(liked, shuffle, random, contextKey = "Любимые")
        PlayTarget.Capsule -> queue(capsule, shuffle, random, contextKey = "Капсула дня")
    }

    private fun queue(list: List<Track>, shuffle: Boolean, random: (Int) -> Int, contextKey: String): QuickPlayPlan =
        if (list.isEmpty()) {
            QuickPlayPlan.Empty(EMPTY_LIKED)
        } else {
            QuickPlayPlan.Queue(list, startIndex(list.size, shuffle, random), contextKey)
        }
}
