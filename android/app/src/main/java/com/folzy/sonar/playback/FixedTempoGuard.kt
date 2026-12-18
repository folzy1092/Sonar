package com.folzy.sonar.playback

import com.folzy.sonar.core.rooms.RoomContext
import kotlin.math.abs

/**
 * Что должно остаться неизменным, пока идёт подбор «В темпе трека» (`PlayerController.prepareFixedTempo`).
 * Очередь, пауза и перемотка сюда не входят: автоплей дописывает хвост очереди, пауза и seek — воля человека, а запуск
 * режима очередь всё равно заменяет; next/previous ловятся сменой трека. Сверено с ПК (`fixed-tempo-wave.svelte.ts`, `unchanged()`).
 */
data class FixedTempoSnapshot(
    val account: String?,
    val currentRef: String?,
    val context: String?,
    val isRecap: Boolean,
    val forwarding: Boolean,
    val rate: Double,
) {
    companion object {
        fun of(state: PlaybackState, account: String?, forwarding: Boolean, rate: Double) =
            FixedTempoSnapshot(account, state.current?.ref, state.context, state.isRecap, forwarding, rate)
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

    /** Скорость исходного трека поменяли руками. */
    Unsafe,
}

object FixedTempoGuard {
    private const val RATE_EPSILON = 0.0001

    fun check(initial: FixedTempoSnapshot, now: FixedTempoSnapshot, taskActive: Boolean, offline: Boolean): FixedTempoVerdict = when {
        !taskActive -> FixedTempoVerdict.Cancelled
        offline -> FixedTempoVerdict.Offline
        initial.account != now.account || initial.currentRef != now.currentRef || initial.context != now.context ||
            now.isRecap || RoomContext.isRoom(now.context) || now.forwarding -> FixedTempoVerdict.Changed
        abs(initial.rate - now.rate) >= RATE_EPSILON -> FixedTempoVerdict.Unsafe
        else -> FixedTempoVerdict.Ok
    }

    /** Русский текст-ключ итога для отмены; `null` — молча. Те же строки, что на ПК (`TrackMenu.svelte`). */
    fun message(verdict: FixedTempoVerdict): String? = when (verdict) {
        FixedTempoVerdict.Ok, FixedTempoVerdict.Cancelled -> null
        FixedTempoVerdict.Offline -> "Нет сети для подбора по темпу"
        FixedTempoVerdict.Changed -> "Подбор по темпу отменён: сменился трек"
        FixedTempoVerdict.Unsafe -> "Сейчас режим не включился. Попробуй ещё раз."
    }
}

/** Итог подбора: [text] уже на языке интерфейса (`null` — отмена пользователем, молча); [started] — режим включён. */
data class FixedTempoResult(val text: String?, val started: Boolean = false)
