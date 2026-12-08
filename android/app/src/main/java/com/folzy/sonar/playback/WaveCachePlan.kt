package com.folzy.sonar.playback

// Порт `WaveCachePlan` (`ios/Sonar/Playback/PlayerExtras.swift`) — **менять в обоих местах: iOS и Android.** Какие треки волны
// держать на диске: следующие [AHEAD] (на безлимитной сети подкачиваются заранее), остальное из кэша уходит — волна не
// повторяется, сыгранное больше не нужно. Скачанные вручную (`DownloadStore`) не трогаем.

object WaveCachePlan {
    const val AHEAD = 15

    /** Сколько качать одновременно. */
    const val PARALLEL = 2

    data class Plan(val fetch: List<String>, val evict: List<String>)

    /**
     * [upcoming] — ref'ы «Далее» волны по порядку; [cached] — что уже в кэше; [downloaded] — скачанные вручную;
     * [attempted] — уже пробовали в эту сессию (HLS без файла и ошибки не долбим).
     */
    fun plan(
        upcoming: List<String>,
        current: String?,
        cached: Set<String>,
        downloaded: Set<String>,
        attempted: Set<String>,
        enabled: Boolean,
    ): Plan {
        if (!enabled) return Plan(fetch = emptyList(), evict = cached.sorted())
        val window = upcoming.take(AHEAD)
        val keep = HashSet(window)
        if (current != null) keep.add(current)
        val seen = HashSet<String>()
        val fetch = window.filter { ref ->
            seen.add(ref) && ref !in cached && ref !in downloaded && ref !in attempted
        }
        return Plan(fetch = fetch, evict = cached.filter { it !in keep }.sorted())
    }

    /** Без сети: ближайшая позиция в «Далее», у которой файл на телефоне (null — нет такой). */
    fun nextPlayable(from: Int, refs: List<String>, isLocal: (String) -> Boolean): Int? {
        if (from + 1 >= refs.size) return null
        return (from + 1 until refs.size).firstOrNull { isLocal(refs[it]) }
    }

    /**
     * Куда перейти при загрузке трека на позиции [pos], если волна идёт без сети: этого трека на телефоне нет — к
     * ближайшему подкачанному (как в `load` на iPhone). null — остаёмся: не волна, повтор со свежей ссылкой, сеть есть,
     * трек локальный или локальных впереди нет.
     */
    fun skipTarget(isWave: Boolean, fresh: Boolean, online: Boolean, pos: Int, refs: List<String>, isLocal: (String) -> Boolean): Int? {
        val wanted = refs.getOrNull(pos) ?: return null
        if (!isWave || fresh || online || isLocal(wanted)) return null
        return nextPlayable(pos, refs, isLocal)
    }
}
