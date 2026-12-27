package com.folzy.sonar.playback

/** Конкретное вхождение, а не только ref. Две одинаковые строки очереди могут идти подряд. */
data class LyricsTarget(
    val ref: String, val position: Int, val context: String?, val durationMs: Long,
    val epoch: Long, val owner: Long,
)

data class LyricsLoop(val target: LyricsTarget, val startMs: Long, val endMs: Long) {
    internal fun validFor(live: LyricsTarget?) =
        live == target && startMs >= 0L && endMs <= target.durationMs && endMs > startMs

    /** Старое сообщение Media3 может прийти после снятия повтора или уже на другом экземпляре песни. */
    internal fun rewind(
        active: LyricsLoop?, live: LyricsTarget?, playing: Boolean, positionMs: Long, seek: (Long) -> Unit,
    ): Boolean {
        if (active !== this || !playing || !validFor(live) || positionMs < endMs) return false
        seek(startMs)
        return true
    }
}
