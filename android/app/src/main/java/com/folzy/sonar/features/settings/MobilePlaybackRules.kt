package com.folzy.sonar.features.settings

/** Pure presentation/row selection only. Never changes the prepared deck or starts playback. */
internal object MobilePlaybackRules {
    fun preview(positionMs: Long, durationMs: Long): Boolean =
        durationMs > 0 && positionMs in 1..durationMs && durationMs - positionMs <= 10_000

    fun <T> row(items: List<T>, index: Int, following: Boolean, play: (List<T>, Int) -> Unit) {
        if (index !in items.indices) return
        if (following) play(items, index) else play(listOf(items[index]), 0)
    }
}
