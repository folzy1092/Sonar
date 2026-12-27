package com.folzy.sonar.playback

/**
 * Только последний явный запуск Mix или подбора по темпу может заменить будущую очередь.
 * Все вызовы с главного потока. Пауза блокирует отложенный запуск другой записи, но для
 * текущего трека можно спокойно закончить подбор без начала воспроизведения.
 */
internal class PlaybackModeStart {
    class Ticket internal constructor(internal val cancel: () -> Unit) {
        internal var paused = false
    }

    private var current: Ticket? = null

    fun begin(onSuperseded: () -> Unit): Ticket {
        val old = current
        val next = Ticket(onSuperseded)
        current = next
        // Отмена может синхронно вызвать finish старого запроса. Новый уже владеет очередью.
        old?.cancel?.invoke()
        return next
    }

    fun pause() {
        current?.paused = true
    }

    fun owns(ticket: Ticket, startsAudio: Boolean = false) =
        current === ticket && (!startsAudio || !ticket.paused)

    fun finish(ticket: Ticket) {
        if (owns(ticket)) current = null
    }
}
