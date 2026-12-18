package com.folzy.sonar.playback.wave

/** A→B→A: одинаковый итоговый выбор не делает старый запрос актуальным. */
internal class WavePickRevision {
    private var key: String? = null
    var value: Long = 0L
        private set

    fun observe(next: String): Long {
        if (key != next) {
            key = next
            value++
        }
        return value
    }
}
