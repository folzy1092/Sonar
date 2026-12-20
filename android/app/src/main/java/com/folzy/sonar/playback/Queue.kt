package com.folzy.sonar.playback

import kotlin.random.Random
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Очередь без побочных эффектов — порт `ios/Sonar/Playback/Queue.swift` и `windows/src/player/queue.ts` (с теми же
// тестами). **Менять во всех местах: Windows, iOS, Android.**

/** Повтор: выключен → весь список → один трек (как кнопка в Windows-клиенте). `raw` — как `rawValue` на iPhone. */
@Serializable
enum class RepeatMode(val raw: String) {
    @SerialName("off") Off("off"),
    @SerialName("all") All("all"),
    @SerialName("one") One("one"),
    ;

    val next: RepeatMode
        get() = when (this) {
            Off -> All
            All -> One
            One -> Off
        }
}

object QueueMath {
    /** Порядок индексов треков. При перемешивании текущий трек остаётся первым. */
    fun makeOrder(length: Int, current: Int, shuffle: Boolean, random: () -> Double = { Random.nextDouble() }): List<Int> {
        val order = List(length) { it }
        if (!shuffle || length < 2) return order
        val rest = order.filter { it != current }.toMutableList()
        var i = rest.size - 1
        while (i > 0) {
            val j = (random() * (i + 1)).toInt()
            val swap = rest[i]
            rest[i] = rest[j]
            rest[j] = swap
            i -= 1
        }
        return listOf(current) + rest
    }

    /** The next distinct queue entry that will start at natural end, not the next row in the list. */
    fun nextPreviewPos(pos: Int, length: Int, repeat: RepeatMode, stopAtEnd: Boolean): Int? =
        if (stopAtEnd || pos !in 0 until length) null
        else nextPos(pos, length, repeat, manual = false)?.takeIf { it != pos }

    /** Следующая позиция в порядке. manual — нажали «вперёд» (повтор трека не держит). null — очередь кончилась. */
    fun nextPos(pos: Int, length: Int, repeat: RepeatMode, manual: Boolean): Int? {
        if (length <= 0) return null
        if (repeat == RepeatMode.One && !manual) return pos
        if (pos + 1 < length) return pos + 1
        return if (repeat == RepeatMode.Off) null else 0
    }

    /**
     * «Назад»: на первой позиции остаёмся на ней (трек лишь перематывается в начало) — при любом повторе;
     * на конец очереди (там похожие автоплея) не разворачиваемся. Как `prevPos` на ПК.
     */
    @Suppress("UNUSED_PARAMETER")
    fun prevPos(pos: Int, length: Int, repeat: RepeatMode): Int = if (pos > 0) pos - 1 else 0

    /** Засчитать прослушивание: дослушал хотя бы до min(30 с, половины трека) — SPEC §3.8. */
    fun countsAsPlay(listenedMs: Int, durationMs: Int): Boolean =
        listenedMs >= minOf(COUNT_AS_PLAY_MS, if (durationMs > 0) durationMs / 2 else COUNT_AS_PLAY_MS)

    private const val COUNT_AS_PLAY_MS = 30_000

    /**
     * Вставить трек в очередь: next — сразу после текущего, иначе в конец. Трек дописывается в конец
     * списка; меняется только порядок.
     */
    fun enqueue(order: List<Int>, pos: Int, newIndex: Int, next: Boolean): List<Int> {
        if (order.isEmpty()) return listOf(newIndex)
        val out = order.toMutableList()
        out.add(if (next) minOf(pos + 1, out.size) else out.size, newIndex)
        return out
    }

    /** Убрать из порядка трек «Далее» со смещением offset (0 — ближайший). Текущий и прошлые не трогаются. */
    fun removeUpcoming(order: List<Int>, pos: Int, offset: Int): List<Int> {
        val at = pos + 1 + offset
        if (offset < 0 || at !in order.indices) return order
        return order.toMutableList().also { it.removeAt(at) }
    }

    /** Переставить трек «Далее» со смещением offset сразу за текущий (toEnd — в конец очереди). */
    fun moveUpcoming(order: List<Int>, pos: Int, offset: Int, toEnd: Boolean): List<Int> {
        val at = pos + 1 + offset
        if (offset < 0 || at !in order.indices) return order
        val out = order.toMutableList()
        val index = out.removeAt(at)
        out.add(if (toEnd) out.size else minOf(pos + 1, out.size), index)
        return out
    }
}
