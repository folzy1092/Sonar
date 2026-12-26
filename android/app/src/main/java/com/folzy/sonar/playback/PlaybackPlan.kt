package com.folzy.sonar.playback

// Решения плеера без Android: что делать после ошибки, куда прыгнуть, что подставить следующим. Сервис
// (`PlaybackService`) только исполняет их. Логика — как в `PlaybackEngine.swift` (повторы `retried` → `safeRetried` →
// `brokenTried`, «назад» после 3 с, `preloadLead`) и `windows/src/player/queue.ts` (`fallbackSkipPos`).
// **Менять во всех местах: iOS PlaybackEngine.swift, Windows, Android.**

/**
 * Попытка открыть трек: обычная → со свежей ссылкой → со свежей «безопасной» (`safe`, как `stream(safe:)`) → через
 * резерв (`broken`). Цепочка как `retried` → `safeRetried` → `brokenTried` на iPhone.
 */
enum class Attempt(val fresh: Boolean, val safe: Boolean, val broken: Boolean) {
    Plain(fresh = false, safe = false, broken = false),
    Fresh(fresh = true, safe = false, broken = false),
    Safe(fresh = true, safe = true, broken = false),
    Broken(fresh = true, safe = false, broken = true),
    ;

    /** Что пробовать, если эта попытка не заиграла; null — трек не играет, пропускаем. */
    val afterFailure: Attempt?
        get() = when (this) {
            Plain -> Fresh
            Fresh -> Safe
            Safe -> Broken
            Broken -> null
        }
}

/** За сколько до конца трека разрешать следующий (`preloadLead` на iPhone): ссылки протухают, раньше не берём. */
const val PRELOAD_LEAD_MS = 30_000L

/** Через сколько повторить подгрузку следующего, если первая не удалась (один раз, со свежей ссылкой). */
const val PRELOAD_RETRY_MS = 5_000L

/** «Назад» дольше этого после начала трека — в начало трека, раньше — на предыдущий. */
const val PREVIOUS_RESTART_MS = 3_000L

/** Что делает кнопка «назад». */
sealed interface PreviousAction {
    /** Перемотать текущий трек в начало. */
    data object Restart : PreviousAction

    /** Перейти на позицию [pos] очереди. */
    data class GoTo(val pos: Int) : PreviousAction
}

object PlaybackPlan {
    /**
     * Позиция, которую плеер играет следом сам (без нажатий) и которую пора разрешить заранее; null — следом ничего
     * или следом тот же трек (его крутит сам ExoPlayer, `loopsCurrent`).
     */
    fun preloadPos(pos: Int, length: Int, repeat: RepeatMode): Int? {
        val next = QueueMath.nextPos(pos, length, repeat, manual = false) ?: return null
        return if (next == pos) null else next
    }

    /**
     * Пора ли разрешать следующий трек: до конца меньше [PRELOAD_LEAD_MS]. Короткий трек (меньше этого) — сразу.
     * Длительность неизвестна (≤ 0, у ExoPlayer `TIME_UNSET` отрицательный) — ещё нет.
     */
    fun shouldPreload(durationMs: Long, positionMs: Long): Boolean =
        durationMs > 0 && durationMs - positionMs.coerceAtLeast(0) < PRELOAD_LEAD_MS

    /** Следом снова играет текущий трек: повтор одного или повтор всего при одном треке в очереди. */
    fun loopsCurrent(pos: Int, length: Int, repeat: RepeatMode): Boolean =
        QueueMath.nextPos(pos, length, repeat, manual = false) == pos

    /**
     * Куда уйти, если трек не играет. [failures] — сколько треков подряд не открылось, считая этот: когда их столько,
     * сколько в очереди, играть нечего — null (стоп, а не бесконечный круг). Повтор одного трека не держит.
     * Как `fallbackSkipPos` на ПК.
     */
    fun skipAfterFailure(pos: Int, length: Int, repeat: RepeatMode, failures: Int): Int? {
        if (failures >= length) return null
        val next = QueueMath.nextPos(pos, length, repeat, manual = true)
        return if (next == pos) null else next
    }

    /** «Назад»: после [PREVIOUS_RESTART_MS] — в начало трека; раньше — на предыдущий, а на первой позиции — тоже в начало. */
    fun previous(positionMs: Long, pos: Int, length: Int, repeat: RepeatMode): PreviousAction {
        if (positionMs > PREVIOUS_RESTART_MS) return PreviousAction.Restart
        val target = QueueMath.prevPos(pos, length, repeat)
        return if (target == pos) PreviousAction.Restart else PreviousAction.GoTo(target)
    }

    /** Как QueueMath.toggledOrder на iPhone: после офлайн-фильтра в order могут остаться не все индексы tracks. */
    fun reorder(order: List<Int>, pos: Int, shuffle: Boolean, random: () -> Double = { kotlin.random.Random.nextDouble() }): Pair<List<Int>, Int> {
        val current = order.getOrNull(pos) ?: return order to pos
        if (shuffle) {
            // Перемешиваем позиции в живой очереди. Две записи с одним ref сохраняют разные индексы.
            val positions = QueueMath.makeOrder(order.size, pos, true, random)
            return positions.map(order::get) to 0
        }
        val plain = order.sorted()
        return plain to plain.indexOf(current)
    }
}
