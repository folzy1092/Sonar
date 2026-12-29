package com.folzy.sonar.features.settings

/** Pure presentation/row selection only. Never changes the prepared deck or starts playback. */
internal object MobilePlaybackRules {
    fun <T> row(items: List<T>, index: Int, following: Boolean, play: (List<T>, Int) -> Unit) {
        if (index !in items.indices) return
        if (following) play(items, index) else play(listOf(items[index]), 0)
    }
}
