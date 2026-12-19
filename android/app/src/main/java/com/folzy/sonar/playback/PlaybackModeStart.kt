package com.folzy.sonar.playback

/**
 * Только последний явный запуск Mix или подбора по темпу может заменить будущую очередь.
 * Все вызовы с главного потока; пауза, перемотка и автодогрузка не участвуют.
 */
internal class PlaybackModeStart {
    class Ticket internal constructor(internal val cancel: () -> Unit)

    private var current: Ticket? = null

    fun begin(onSuperseded: () -> Unit): Ticket {
        val old = current
        val next = Ticket(onSuperseded)
        current = next
        // Отмена может синхронно вызвать finish старого запроса. Новый уже владеет очередью.
        old?.cancel?.invoke()
        return next
    }

    fun owns(ticket: Ticket) = current === ticket

    fun finish(ticket: Ticket) {
        if (owns(ticket)) current = null
    }
}
