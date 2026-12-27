package com.folzy.sonar.playback

/** Намерение для открываемого трека. Пока ищем поток, в ExoPlayer может еще лежать прежний элемент. */
internal class PendingLoadTransport {
    var wantsPlay = false
    var positionMs = 0L
        private set

    fun begin(autoplay: Boolean, startMs: Long) {
        wantsPlay = autoplay
        seek(startMs)
    }

    fun seek(ms: Long) {
        positionMs = ms.coerceAtLeast(0)
    }

    /** При ошибке декодера актуальна команда уже открытого плеера, при ошибке поиска — ожидающего запроса. */
    fun playAfterFailure(loading: Boolean, decoderWantsPlay: Boolean): Boolean =
        if (loading) wantsPlay else decoderWantsPlay

    /** При откате ссылки пауза важнее решения, снятого до начала запроса. */
    fun resumePrevious(wasPlaying: Boolean, loading: Boolean, decoderWantsPlay: Boolean): Boolean =
        wasPlaying && playAfterFailure(loading, decoderWantsPlay)

    fun clear() = begin(false, 0)
}

/** Изменение playWhenReady при замене MediaItem — внутренняя команда, а не потеря выхода. */
internal object TransportInterruption {
    fun blocksAutoplay(playWhenReady: Boolean, reason: Int): Boolean = !playWhenReady &&
        (reason == androidx.media3.common.Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
            reason == androidx.media3.common.Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
}
