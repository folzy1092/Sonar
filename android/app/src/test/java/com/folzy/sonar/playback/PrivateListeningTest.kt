package com.folzy.sonar.playback

import com.folzy.sonar.core.account.NowPushTrigger
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.features.widget.WidgetView
import kotlin.test.*
import org.junit.Test

class PrivateListeningTest {
    @Test fun privateBoundariesCannotBeUndoneBySwitchingBack() {
        val session = PrivateListening()
        val public = session.mark()
        assertTrue(session.publicSince(public))
        session.set(false)
        assertTrue(session.publicSince(public))
        session.set(true)
        assertNull(session.mark())
        assertFalse(session.publicSince(null))
        assertFalse(session.publicSince(public))
        session.set(false)
        assertFalse(session.publicSince(public))
        assertFalse(session.publicSince(null))
        assertTrue(session.publicSince(session.mark()))
        val before = session.mark()
        session.changeOwner()
        assertFalse(session.publicSince(before))
        session.set(true)
        session.changeOwner()
        assertFalse(session.active)
        assertTrue(session.publicSince(session.mark()))
    }

    @Test fun widgetAndPresenceExcludeOldPrivateStateAndFirstTickAfterSwitch() {
        fun playing(ref: String) = PlaybackState(Track(ref, "Песня", "Артист"), isPlaying = true)
        val trigger = NowPushTrigger()
        val a = playing("sc:1")
        try {
            assertTrue(trigger.shouldPush(a, 0))
            privateListening.set(true)
            val b = playing("sc:2")
            assertNull(WidgetView.from(a).title)
            assertNull(WidgetView.from(b).title)
            assertFalse(trigger.shouldPush(a, 1_000_000))
            assertFalse(trigger.shouldPush(b, 1_000_001))
            privateListening.set(false)
            assertFalse(trigger.shouldPush(a, 2_000_000))
            assertFalse(trigger.shouldPush(b, 2_000_001))
            assertNull(WidgetView.from(b).title)
            val c = playing("sc:2")
            assertTrue(trigger.shouldPush(c, 2_000_002))
            assertEquals(c.current?.title, WidgetView.from(c).title)
        } finally {
            privateListening.set(false)
        }
    }
}
