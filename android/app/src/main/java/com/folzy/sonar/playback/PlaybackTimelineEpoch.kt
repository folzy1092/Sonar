package com.folzy.sonar.playback

import java.util.concurrent.atomic.AtomicLong

/** Main-thread identity of this loaded playback instance, not a catalog ref or a position in the queue. */
internal class PlaybackTimelineEpoch {
    var current: Long = sequence.incrementAndGet()
        private set

    fun replace() {
        current = sequence.incrementAndGet()
    }

    fun accepts(expected: Long): Boolean = current == expected

    fun runIfCurrent(expected: Long, expectedRef: String, currentRef: String?, action: () -> Unit) {
        if (accepts(expected) && currentRef == expectedRef) action()
    }

    private companion object {
        // Commands may outlive a service instance; a new service must not reuse an old ticket.
        val sequence = AtomicLong()
    }
}
