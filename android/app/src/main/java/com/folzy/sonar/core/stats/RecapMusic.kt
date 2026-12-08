package com.folzy.sonar.core.stats

import com.folzy.sonar.core.history.TrackStat
import com.folzy.sonar.core.model.Track
import kotlin.math.pow

// Музыка итогов (docs/COMMUNITY.md Э7): с первого слайда играет трек №1 периода. Чистые правила — порт
// `ios/Sonar/Core/Stats/RecapMusic.swift` (там — порт `windows/src/lib/recap-music.ts`), **менять в обоих местах**.
// Сам плеер итогов — `features/stats/RecapMusicSession.kt` и `playback/RecapSession.kt`.

object RecapMusic {
    /** Сколько секунд трек плавно набирает громкость. */
    const val FADE_IN_SECONDS = 1.5

    /** Затухание при закрытии короче входа: итоги уже ушли с экрана. */
    const val FADE_OUT_SECONDS = 0.8

    /** Первый трек топа, который можно играть ([allowed]) и который ещё не пробовали ([skip]); нет — null. */
    fun pick(top: List<TrackStat>, allowed: (Track) -> Boolean, skip: Set<String> = emptySet()): Track? =
        top.asSequence().map { it.track }.firstOrNull { it.ref.isNotEmpty() && it.ref !in skip && allowed(it) }

    /** Множитель громкости на доле [t] (0…1) плавного входа или выхода: кубическое замедление. */
    fun fade(t: Double, rising: Boolean): Double {
        val k = t.coerceIn(0.0, 1.0)
        val eased = 1 - (1 - k).pow(3)
        return if (rising) eased else 1 - eased
    }
}
