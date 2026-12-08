package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.ServiceID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test

class FallbackAnnouncerTest {
    private val translate: Translate = { key, params ->
        var text = key
        params.forEach { (name, value) -> text = text.replace("{$name}", value) }
        text
    }

    private fun via(ref: String, reason: FallbackReason = FallbackReason.Unavailable) =
        FallbackVia(ref, ServiceID.Yt, ServiceID.Sc, reason)

    @Test
    fun saysWhenCurrentTrackResolvedWithFallback() {
        val announcer = FallbackAnnouncer(translate)
        assertNull(announcer.currentChanged("sc:1"))
        val text = announcer.resolved("sc:1", via("yt:1"))
        assertNotNull(text)
        assertEquals("Играет из YouTube Music — в SoundCloud недоступен", text)
    }

    @Test
    fun preloadedTrackIsAnnouncedWhenItBecomesCurrent() {
        val announcer = FallbackAnnouncer(translate)
        announcer.currentChanged("sc:1")
        assertNull(announcer.resolved("sc:2", via("yt:2")), "подгрузка следующего молчит")
        assertNotNull(announcer.currentChanged("sc:2"), "заиграл — говорим")
    }

    @Test
    fun sameTrackIsAnnouncedOnce() {
        val announcer = FallbackAnnouncer(translate)
        announcer.currentChanged("sc:1")
        assertNotNull(announcer.resolved("sc:1", via("yt:1")))
        assertNull(announcer.resolved("sc:1", via("yt:1")), "свежая ссылка того же трека молчит")
    }

    @Test
    fun ownStreamAndChosenFallbackAreSilentAndResetMemory() {
        val announcer = FallbackAnnouncer(translate)
        announcer.currentChanged("sc:1")
        assertNull(announcer.resolved("sc:1", null))
        assertNull(announcer.resolved("sc:1", via("ym:1", FallbackReason.Preferred)))
        assertNull(announcer.currentChanged(null))
        assertNull(announcer.currentChanged("sc:3"))
        assertNotNull(announcer.resolved("sc:3", via("yt:3")))
        announcer.currentChanged("sc:4")
        announcer.resolved("sc:4", null)
        // вернулись к треку с резервом — память сброшена свободным треком, говорим снова
        assertNotNull(announcer.currentChanged("sc:3"))
    }
}
