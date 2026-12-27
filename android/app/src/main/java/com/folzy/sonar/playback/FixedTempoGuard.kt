package com.folzy.sonar.playback

import com.folzy.sonar.core.rooms.RoomContext
import kotlin.math.abs

/**
 * Что должно остаться неизменным, пока идёт подбор «В темпе трека» (`PlayerController.prepareFixedTempo`).
 * Автодогрузка, пауза, перемотка и repeat/shuffle не мешают. Более поздние ручные правки списка или явный запуск другой
 * очереди не затираются готовым подбором, даже когда текущий трек и контекст остались прежними.
 */
data class FixedTempoSnapshot(
    val account: String?,
    val currentRef: String?,
    val context: String?,
    val isRecap: Boolean,
    val forwarding: Boolean,
    val rate: Double,
    val queueRevision: Long,
    val timeline: Long = 0,
    val accountGeneration: Long = 0,
    val options: Long = 0,
    val seedRef: String? = null,
) {
    companion object {
        fun of(state: PlaybackState, account: String?, forwarding: Boolean, rate: Double, queueRevision: Long) =
            FixedTempoSnapshot(account, state.current?.ref, state.context, state.isRecap, forwarding, rate, queueRevision,
                state.timelineEpoch, state.accountGeneration)
    }
}

enum class FixedTempoVerdict {
    /** Можно продолжать. */
    Ok,

    /** Корутину отменили («Отменить подбор по темпу» или новый запуск): итог не нужен. */
    Cancelled,

    /** Пропала сеть. */
    Offline,

    /** Сменился трек, контекст, аккаунт или режим. */
    Changed,

    /** Человек явно изменил состав или порядок очереди. */
    QueueEdited,

    /** Скорость исходного трека поменяли руками. */
    Unsafe,
}

object FixedTempoGuard {
    private const val RATE_EPSILON = 0.0001

    fun check(initial: FixedTempoSnapshot, now: FixedTempoSnapshot, taskActive: Boolean, offline: Boolean): FixedTempoVerdict = when {
        !taskActive -> FixedTempoVerdict.Cancelled
        offline -> FixedTempoVerdict.Offline
        initial.seedRef != now.seedRef || initial.accountGeneration != now.accountGeneration ||
            (initial.currentRef != null && initial.timeline != now.timeline) ||
            initial.account != now.account || initial.currentRef != now.currentRef || initial.context != now.context ||
            now.isRecap || RoomContext.isRoom(now.context) || now.forwarding -> FixedTempoVerdict.Changed
        initial.queueRevision != now.queueRevision || initial.options != now.options -> FixedTempoVerdict.QueueEdited
        abs(initial.rate - now.rate) >= RATE_EPSILON -> FixedTempoVerdict.Unsafe
        else -> FixedTempoVerdict.Ok
    }

    /** Русский текст-ключ итога для отмены; `null` — молча. Те же строки, что на ПК (`TrackMenu.svelte`). */
    fun message(verdict: FixedTempoVerdict): String? = when (verdict) {
        FixedTempoVerdict.Ok, FixedTempoVerdict.Cancelled -> null
        FixedTempoVerdict.Offline -> "Нет сети для подбора по темпу"
        FixedTempoVerdict.Changed -> "Подбор по темпу отменён: сменился трек"
        FixedTempoVerdict.QueueEdited, FixedTempoVerdict.Unsafe -> "Сейчас режим не включился. Попробуй ещё раз."
    }
}

/** Итог подбора: [text] уже на языке интерфейса (`null` — отмена пользователем, молча); [started] — режим включён. */
data class FixedTempoResult(val text: String?, val started: Boolean = false)
