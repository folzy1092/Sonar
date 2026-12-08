package com.folzy.sonar.core.offline

import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.format.tracksCount

// Порт `ios/Sonar/Core/Offline/OfflineFilter.swift` (там же `OfflineQueue`, `OfflineSuggest`, `OfflineSearch`) — чистые
// правила офлайна (`docs/OFFLINE.md` §6, §9): что показывать и как подписать. **Менять в обоих местах: iOS и Android.**
// Доступен — есть на телефоне файлом (скачан, в кэше волны). Недоступное скрыто, не серое.

class OfflineFilter(private val isAvailable: (String) -> Boolean) {
    fun tracks(list: List<Track>): List<Track> = list.filter { isAvailable(it.ref) }

    fun count(list: List<Track>): Int = list.count { isAvailable(it.ref) }

    companion object {
        /** Всё доступно — фильтр ничего не прячет (офлайн выключен). */
        val all = OfflineFilter { true }

        /** «12 из 40 · офлайн»; доступно всё — просто число треков. */
        fun countText(available: Int, total: Int): String =
            if (available == total) tracksCount(total)
            else t("{n} из {m} · офлайн", mapOf("n" to "$available", "m" to "$total"))
    }
}

/**
 * Очередь при включении офлайна (§9): из «Далее» и «Было» уходит недоступное, текущий трек остаётся на месте
 * (недоступный затихает и встаёт на паузу — это дело плеера).
 */
object OfflineQueue {
    /** Затухание недоступного трека: 12 шагов по 50 мс ≈ 0,6 с. */
    const val FADE_STEPS = 12
    const val FADE_STEP_MS = 50

    data class Pruned(val order: List<Int>, val pos: Int)

    fun prune(order: List<Int>, pos: Int, isAvailable: (Int) -> Boolean): Pruned {
        if (pos !in order.indices) return Pruned(order.filter(isAvailable), 0)
        val before = order.subList(0, pos).filter(isAvailable)
        val after = order.subList(pos + 1, order.size).filter(isAvailable)
        return Pruned(before + order[pos] + after, before.size)
    }
}

/**
 * Предложить офлайн-режим, когда пропала сеть (`general.offline_suggest`): одна плашка на одну пропажу
 * (`shown` — уже предлагали), сеть вернулась — счёт сначала.
 */
object OfflineSuggest {
    const val KEY = "general.offline_suggest"

    data class Step(val shown: Boolean, val show: Boolean)

    fun next(shown: Boolean, online: Boolean, modeOn: Boolean, enabled: Boolean): Step {
        if (online) return Step(shown = false, show = false)
        if (shown || modeOn || !enabled) return Step(shown, show = false)
        return Step(shown = true, show = true)
    }
}

/**
 * Поиск в офлайне (§6): только среди того, что есть на телефоне, по названию, артисту и альбому — каждое слово запроса
 * должно найтись. Порядок — как в списке (скачанное сверху).
 */
object OfflineSearch {
    fun match(list: List<Track>, query: String): List<Track> {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        return list.filter { track ->
            val text = listOf(track.title, track.artist, track.album?.title.orEmpty()).joinToString(" ").lowercase()
            words.all { text.contains(it) }
        }
    }
}
