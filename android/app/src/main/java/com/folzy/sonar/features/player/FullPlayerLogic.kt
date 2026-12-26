package com.folzy.sonar.features.player

import com.folzy.sonar.core.blend.BlendPhase
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.QueueMath
import kotlin.math.abs

// Логика полноэкранного плеера без Compose (под JVM-тест): время, порог свайпа по обложке, размер названия, значок
// чипа источника, закрытие вниз. Порт `CoverSwipe` из ios/Sonar/Features/Player/PlayerCompact.swift, `time` и
// `titleBlock` из FullPlayerView.swift (IOS_COMPACT Э5). Менять в обоих местах: доли свайпа, размеры названия.

/** Куда ушёл палец по обложке: влево — следующий трек, вправо — предыдущий. */
enum class SwipeDirection { Left, Right }

object PlayerTime {
    fun blendCue(phase: BlendPhase, current: String, next: String, from: String, to: String,
                 cueMs: Double, positionMs: Long, durationMs: Long): String? {
        if (phase != BlendPhase.PLANNED && phase != BlendPhase.PREROLLING) return null
        if (from != current || to != next || !cueMs.isFinite() || cueMs <= positionMs || cueMs >= durationMs) return null
        return format(cueMs.toLong())
    }

    /** `m:ss`; минуты не обрезаются («72:05»), нет длины или NaN — «0:00». */
    fun format(ms: Long): String {
        val total = (ms.coerceAtLeast(0) / 1000).toInt()
        return "${total / 60}:${(total % 60).toString().padStart(2, '0')}"
    }

    /** Доля пройденного 0..1; неизвестная длина — 0. */
    fun fraction(positionMs: Long, durationMs: Long): Float =
        if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f

    /** Куда перемотать при пальце на доле [fraction] полоски. */
    fun seekTarget(fraction: Float, durationMs: Long): Long = (fraction.coerceIn(0f, 1f) * durationMs).toLong().coerceAtLeast(0)

}

/** Ширина уже без выреза и навигационной панели. В узкой половине окна оставляем портретную раскладку. */
internal fun splitPlayer(widthDp: Float, heightDp: Float): Boolean =
    widthDp >= 720f || (widthDp >= 560f && widthDp > heightDp)

/** На широком экране обложка уже есть слева. Светлое пятно на второй копии может скрыть текст справа. */
internal fun playerBackdrop(split: Boolean, separateCover: Boolean, lyricsOpen: Boolean): PlayerBackdropKind =
    if (split || separateCover || lyricsOpen) PlayerBackdropKind.Gradient else PlayerBackdropKind.Artwork

internal enum class PlayerFooterLayout { Inline, SeparateFooter, StackedTimes }

/** Leave both marks their full measured width before assigning the center slot. */
internal fun playerFooterLayout(widthDp: Float, timeReserveDp: Float, footerMinDp: Float): PlayerFooterLayout = when {
    widthDp < timeReserveDp * 2 -> PlayerFooterLayout.StackedTimes
    widthDp - timeReserveDp * 2 < footerMinDp -> PlayerFooterLayout.SeparateFooter
    else -> PlayerFooterLayout.Inline
}

object CoverSwipe {
    /** Доля ширины обложки, после которой свайп засчитан. */
    const val SHARE = 1f / 3f

    /** «Быстро»: куда палец долетел бы по инерции — дальше этой доли ширины. */
    const val FLING_SHARE = 0.8f

    /** Сколько секунд скорости пальца добавляем к сдвигу, чтобы прикинуть, куда он долетел бы (`predictedEndTranslation`). */
    const val FLING_PROJECTION_S = 0.4f

    /** Резинка, когда соседнего трека нет: дальше этой доли ширины обложка не уходит. */
    const val RESIST_SHARE = 0.15f
    private const val RESIST_FACTOR = 0.55f

    fun predicted(dx: Float, velocity: Float): Float = dx + velocity * FLING_PROJECTION_S

    /** Куда засчитан свайп; `null` — не дотянули. */
    fun direction(dx: Float, predicted: Float, width: Float): SwipeDirection? {
        if (width <= 0f || dx == 0f) return null
        val far = abs(dx) > width * SHARE
        val fling = abs(predicted) > width * FLING_SHARE && (predicted < 0) == (dx < 0)
        if (!far && !fling) return null
        return if (dx < 0) SwipeDirection.Left else SwipeDirection.Right
    }

    /** Сдвиг под пальцем: есть куда ехать — 1:1; нет (начало / конец очереди) — резинка до [RESIST_SHARE] ширины. */
    fun offset(dx: Float, width: Float, free: Boolean): Float {
        if (free) return dx
        if (width <= 0f || dx == 0f) return 0f
        val limit = width * RESIST_SHARE
        val pulled = limit * (1 - 1 / (abs(dx) * RESIST_FACTOR / limit + 1))
        return if (dx < 0) -pulled else pulled
    }

    /** Есть ли трек в эту сторону: влево — следующий (с учётом повтора), вправо — предыдущий в порядке очереди. */
    fun hasNeighbor(direction: SwipeDirection, state: PlaybackState): Boolean = when (direction) {
        SwipeDirection.Left -> QueueMath.nextPos(state.pos, state.queue.size, state.repeat, manual = true)
            ?.let { it != state.pos } == true
        SwipeDirection.Right -> state.pos > 0 && state.pos < state.queue.size
    }
}

/** Название: 22 sp, не влезло в две строки — 18 sp, дальше многоточие (IOS_COMPACT Э5 п.2). */
object TitleFit {
    const val MAX_SP = 22f
    const val MIN_SP = 18f
    const val MAX_LINES = 2

    /** Размер после проверки: [overflow] — текст при [current] не влез; на минимуме остаёмся (дальше — многоточие). */
    fun next(current: Float, overflow: Boolean): Float = if (overflow) MIN_SP else current.coerceIn(MIN_SP, MAX_SP)
}

/** Значок чипа источника: Sonar Mix — волна, Любимые — сердце, остальное — очередь (`PlayerContextIcon` iPhone). */
enum class ContextIcon { Wave, Heart, Queue }

object PlayerContext {
    fun icon(context: String?, likedLabel: String, mixLabel: String): ContextIcon = when (context) {
        mixLabel -> ContextIcon.Wave
        likedLabel -> ContextIcon.Heart
        else -> ContextIcon.Queue
    }

    /** Подпись чипа: откуда играет; не сказали — «Очередь». */
    fun label(context: String?, fallback: String): String = context?.takeIf { it.isNotBlank() } ?: fallback
}

/** Состояние без позиции: экран перерисовывается от смены трека и кнопок, а не от тиков позиции (раз в 500 мс). */
fun PlaybackState.withoutPosition(): PlaybackState = if (positionMs == 0L) this else copy(positionMs = 0)

/** Что можно сделать с треком «Далее» (меню строки очереди). */
enum class QueueAction { PlayNext, ToEnd, Remove }

object QueueLogic {
    /** Действия строки «Далее» с номером [offset] из [count]: «следующим» — не для ближайшего, «в конец» — не для последнего. */
    fun actions(offset: Int, count: Int, keepNext: Boolean = false): List<QueueAction> = buildList {
        val firstFree = if (keepNext) 1 else 0
        if (offset < firstFree) return@buildList
        if (offset > firstFree) add(QueueAction.PlayNext)
        if (offset < count - 1) add(QueueAction.ToEnd)
        add(QueueAction.Remove)
    }

    /** Позиция в `state.queue` трека «Далее» с номером [offset]. */
    fun upcomingPos(pos: Int, offset: Int): Int = pos + 1 + offset

    /** Индекс заголовка «Сейчас играет» в списке листа: сыгранные (если есть) — раздел «Ранее» над ним. */
    fun currentSectionIndex(historySize: Int): Int = if (historySize > 0) historySize + 1 else 0

    /** Ключи строк списка: один трек в очереди может стоять дважды, поэтому к ref добавляется номер повтора. */
    fun keys(refs: List<String>, prefix: String): List<String> {
        val seen = HashMap<String, Int>()
        return refs.map { ref ->
            val n = seen.merge(ref, 1, Int::plus)!!
            "$prefix$ref#$n"
        }
    }
}
