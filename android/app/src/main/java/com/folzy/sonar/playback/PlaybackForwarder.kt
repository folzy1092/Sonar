package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track

// Пересылка воспроизведения на ПК (пульт). Правило — как `RemoteControl.forward*` в iOS `PlaybackEngine`, менять в обоих местах.

/** Пульт ПК глазами плеера: каждый `forward*` вернёт true, если команда ушла на ПК и телефон играть не должен. */
interface PlaybackForwarder {
    /** Пульт включён: звук идёт на ПК. */
    val isActive: Boolean

    /** Список с трека [index] — на ПК. */
    fun forward(list: List<Track>, index: Int): Boolean

    /** «Следующим» ([next]) / «В очередь» — на ПК. */
    fun forwardEnqueue(track: Track, next: Boolean): Boolean

    fun forwardAppend(tracks: List<Track>): Boolean {
        if (!isActive) return false
        tracks.forEach { forwardEnqueue(it, next = false) }
        return true
    }

    /** «Моя волна» — ПК собирает её сама. */
    fun forwardWave(): Boolean
}
