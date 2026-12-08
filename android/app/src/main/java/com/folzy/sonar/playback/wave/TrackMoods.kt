package com.folzy.sonar.playback.wave

// Свои теги настроения трека и то, как волна им верит — порт `ios/Sonar/Core/Library/TrackMoods.swift` (только то, что
// нужно `WaveMath.moodScore`). **Правила менять во всех местах: ПК `windows/src/lib/track-moods.ts` и
// `store/track_moods.rs`, iPhone `TrackMoods.swift`, Android — здесь.** Ключи в порядке показа, `normalizeMoods` и запись
// тегов — `core/storage/LibraryStore.kt`; подписи тегов (`тег::Бег` …) появятся вместе с шторкой тегов трека.
object TrackMoods {
    /** Свой тег подходит настроению — сильнее любого совпадения по жанру (`moodFit` не выше 2.2). */
    const val OWN_FIT = 3.0

    /** Свои теги есть, но все про другое — трек точно не под это настроение. */
    const val OWN_MISS = -1.5

    /** Каким настроениям Sonar Mix ([WaveMode.raw]) подходит тег. */
    fun modes(tag: String): List<String> = when (tag) {
        "run" -> listOf("hard", "fun")
        "work" -> listOf("focus")
        "night" -> listOf("night")
        "sleep" -> listOf("sleep")
        "chill" -> listOf("calm")
        "sad" -> listOf("sad")
        "party" -> listOf("fun", "popular")
        else -> emptyList()
    }

    fun fits(tag: String, mode: String): Boolean = mode in modes(tag)
}
