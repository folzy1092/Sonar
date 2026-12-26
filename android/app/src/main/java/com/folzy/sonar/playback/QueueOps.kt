package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track

// Правки очереди без побочных эффектов: «Следующим», «В очередь», убрать, переставить, перейти. Поверх `QueueMath` (те же
// правила, что `PlaybackEngine.enqueue / removeUpcoming / moveUpcoming / jump(toUpcoming:)` на iPhone). Сервис держит
// те же три поля (`items`, `order`, `pos`) и собирает из них [QueueModel].

/**
 * Очередь: [items] — как добавляли, [order] — индексы [items] в порядке игры (с перемешиванием), [pos] — позиция
 * текущего трека в [order]. Каждая операция возвращает новую очередь.
 */
data class QueueModel<T>(
    val items: List<T>,
    val order: List<Int>,
    val pos: Int,
    val origins: QueueOrigins = QueueOrigins(),
) {
    /** Очередь в порядке игры: то же, что `PlaybackState.queue`. */
    val ordered: List<T> get() = order.mapNotNull { items.getOrNull(it) }

    /** «Далее» — всё после текущего, в порядке игры. */
    val upcoming: List<T> get() = ordered.drop(pos + 1)

    val current: T? get() = order.getOrNull(pos)?.let { items.getOrNull(it) }

    fun append(batch: List<T>): QueueModel<T> {
        if (batch.isEmpty()) return this
        val added = items.size until (items.size + batch.size)
        return copy(
            items = items + batch, order = order + added, pos = if (order.isEmpty()) 0 else pos,
            origins = origins.copy(manual = origins.manual + added),
        )
    }

    /** Добавить [item]: [next] — сразу после текущего, иначе в конец. В пустой очереди он становится текущим. */
    fun enqueue(item: T, next: Boolean): QueueModel<T> {
        val newIndex = items.size
        val newOrder = QueueMath.enqueue(order, pos, newIndex, next)
        return copy(
            items = items + item, order = newOrder, pos = if (order.isEmpty()) 0 else pos,
            origins = origins.copy(manual = origins.manual + newIndex),
        )
    }

    /**
     * Убрать трек «Далее» со смещением [offset] (0 — ближайший). Текущий и прошлые не трогаются. Трек убирается и из
     * [items] — иначе перемешивание вернуло бы его в очередь.
     */
    fun removeUpcoming(offset: Int): QueueModel<T> {
        if (offset < 0 || offset >= order.size - pos - 1) return this
        val removed = order[pos + 1 + offset]
        return withoutUpcoming(setOf(removed))
    }

    /** Индексы берутся только из «Далее». Меняем номера треков и их источников за один проход. */
    internal fun withoutUpcoming(gone: Set<Int>): QueueModel<T> {
        if (gone.isEmpty()) return this
        val remap = HashMap<Int, Int>(items.size - gone.size)
        val kept = ArrayList<T>(items.size - gone.size)
        items.forEachIndexed { index, item ->
            if (index !in gone) {
                remap[index] = kept.size
                kept.add(item)
            }
        }
        return copy(items = kept, order = order.mapNotNull(remap::get), origins = origins.remap(remap::get))
    }

    /** Переставить трек «Далее» со смещением [offset] сразу за текущий ([toEnd] — в конец). */
    fun moveUpcoming(offset: Int, toEnd: Boolean): QueueModel<T> {
        val after = QueueMath.moveUpcoming(order, pos, offset, toEnd)
        return if (after == order) this else copy(order = after)
    }

    /** Перейти на позицию [target] в порядке игры (тап по треку в очереди — и «Далее», и уже сыгранные); вне очереди — без изменений. */
    fun jumpTo(target: Int): QueueModel<T> = if (target in order.indices) copy(pos = target) else this
}

/** Только одно автоматическое место. При поздней карте его меняем за одну правку, без ручного удаления. */
internal fun QueueModel<Track>.partyNext(track: Track, replacing: String?): QueueModel<Track> {
    if (current == null || !track.available) return this
    if (replacing == null) {
        if (pos != order.lastIndex) return this
        // Это трек исходного списка, а не рекомендация автовоспроизведения.
        return copy(items = items + track, order = order + items.size)
    }
    if (pos + 1 != order.lastIndex) return this
    val head = order.last()
    if (head in origins.manual || items[head].ref != replacing) return this
    return copy(items = items.toMutableList().apply { this[head] = track })
}

/** Снимаем лишь автокопию того же ref. Остальные ручные повторы остаются в исходных местах. */
internal fun QueueModel<Track>.partyManual(batch: List<Track>, next: Boolean, queued: String?): QueueModel<Track> {
    if (batch.isEmpty()) return this
    val replace = if (queued == null || batch.none { it.ref == queued }) null else {
        (pos + 1..order.lastIndex).firstOrNull { index ->
            order[index] !in origins.manual && items[order[index]].ref == queued
        }
    }
    val base = if (replace == null) this else removeUpcoming(replace - pos - 1)
    return if (next) base.enqueue(batch.single(), next = true) else base.append(batch)
}

/** A queued tap must never reinterpret the row's old ordinal against a different queue. */
internal object QueueRowSelection {
    fun sameUpcoming(shown: PlaybackState, live: PlaybackState): Boolean =
        shown.accountGeneration == live.accountGeneration && shown.queueLayoutEpoch == live.queueLayoutEpoch && shown.pos == live.pos

    fun accepts(target: Int, expectedEpoch: Long, liveEpoch: Long, size: Int): Boolean =
        expectedEpoch == liveEpoch && target in 0 until size
}

/** Решения по подгруженному в ExoPlayer следующему треку после правки очереди. */
object PreloadSync {
    /**
     * Нужно ли выкинуть подгруженное и взять заново. [plannedBefore] — ref того, кто шёл следом до правки (его могли
     * как подгрузить, так и ещё грузить), [plannedAfter] — после правки, [loaded] — ref второго элемента ExoPlayer, если он
     * есть. Сравниваются именно треки, а не номера в списке: после удаления следующего номер тот же, а трек другой.
     */
    fun isStale(plannedBefore: String?, plannedAfter: String?, loaded: String?): Boolean =
        plannedBefore != plannedAfter || (loaded != null && loaded != plannedAfter)
}
