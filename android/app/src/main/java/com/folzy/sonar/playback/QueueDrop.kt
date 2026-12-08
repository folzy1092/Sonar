package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track

// «Нет» оттенку и «Никогда» артисту убирают из «Далее» уже поставленные треки артиста — порт `PlaybackEngine.dropArtists`
// iPhone и `ArtistTaste.dropArtists` на ПК (`windows/src/lib/artist-prefs.svelte.ts`), **менять во всех местах**. Как и там,
// трогаем только очередь волны (на iPhone — ещё «Авто похожие», их на Android пока нет): своя очередь — ручное главнее.
// Играющий трек не убирается из очереди — если он под правилом, сервис просто переходит дальше.

object QueueDrop {
    /** Трек под правилом: играет волна ([waveActive]) и среди артистов трека есть ключ из [keys] (`ArtistPrefs.key`). */
    fun hit(track: Track, keys: Set<String>, waveActive: Boolean): Boolean =
        waveActive && keys.isNotEmpty() && track.artistKeys.any { it in keys }

    /** Индексы в `QueueModel.items` треков «Далее» (строго после текущего), которые надо убрать. */
    fun <T> upcomingIndices(queue: QueueModel<T>, hit: (T) -> Boolean): Set<Int> {
        if (queue.pos !in queue.order.indices) return emptySet()
        return queue.order.drop(queue.pos + 1).filterTo(HashSet()) { index -> queue.items.getOrNull(index)?.let(hit) == true }
    }
}

/**
 * Убрать из «Далее» треки, для которых [hit]; текущий и сыгранные остаются. Треки уходят и из [QueueModel.items] — иначе
 * перемешивание вернуло бы их (как в `truncated`). Нечего убирать — та же очередь.
 */
fun <T> QueueModel<T>.droppingUpcoming(hit: (T) -> Boolean): QueueModel<T> {
    val gone = QueueDrop.upcomingIndices(this, hit)
    if (gone.isEmpty()) return this
    val remap = HashMap<Int, Int>()
    val kept = ArrayList<T>(items.size - gone.size)
    items.forEachIndexed { index, item ->
        if (index in gone) return@forEachIndexed
        remap[index] = kept.size
        kept.add(item)
    }
    return copy(items = kept, order = order.filter { it !in gone }.map { remap.getValue(it) }, pos = pos)
}
