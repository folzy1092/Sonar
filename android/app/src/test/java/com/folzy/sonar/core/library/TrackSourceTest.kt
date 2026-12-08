package com.folzy.sonar.core.library

import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.Lang
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.providers.FallbackPlan
import com.folzy.sonar.core.providers.FallbackReason
import com.folzy.sonar.core.providers.FallbackVia
import com.folzy.sonar.core.providers.translator
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/**
 * «Играть из» — те же случаи, что `ios/SonarTests/TrackSourceTests.swift`, `windows/src/lib/track-source.test.ts` и тесты
 * `services/fallback.rs`. Хранение выбора после перезапуска (`testLibraryKeepsSourceAfterRestart`) здесь не проверяется:
 * библиотеки с `sources` на Android ещё нет.
 */
class TrackSourceTest {
    private fun via(service: ServiceID, reason: FallbackReason) = FallbackVia("x:2", service, ServiceID.Sc, reason)

    @Test
    fun pinAcceptsOnlyStreamingServices() {
        assertEquals(ServiceID.Sc, TrackSourcePlan.pin("sc"))
        assertEquals(ServiceID.Ym, TrackSourcePlan.pin("ym"))
        assertEquals(ServiceID.Yt, TrackSourcePlan.pin("yt"))
        assertNull(TrackSourcePlan.pin("sp"))
        assertNull(TrackSourcePlan.pin("vk"))
        assertNull(TrackSourcePlan.pin("local"))
        assertNull(TrackSourcePlan.pin("???"))
        assertNull(TrackSourcePlan.pin(null))
    }

    @Test
    fun routedFollowsPin() {
        // «Авто» — как раньше
        assertTrue(TrackSourcePlan.keeps(via(ServiceID.Ym, FallbackReason.Preferred), null, scViaYandex = true, fallbackOn = true))
        assertFalse(TrackSourcePlan.keeps(via(ServiceID.Ym, FallbackReason.Preferred), null, scViaYandex = false, fallbackOn = true))
        // закрепили SoundCloud — повышение качества с Яндекса больше не играет, резерв по беде — играет
        assertFalse(TrackSourcePlan.keeps(via(ServiceID.Ym, FallbackReason.Preferred), ServiceID.Sc, scViaYandex = true, fallbackOn = true))
        assertTrue(TrackSourcePlan.keeps(via(ServiceID.Ym, FallbackReason.Unavailable), ServiceID.Sc, scViaYandex = true, fallbackOn = true))
        // закреплён YouTube — замена с Яндекса не годится даже по беде
        assertFalse(TrackSourcePlan.keeps(via(ServiceID.Ym, FallbackReason.Unavailable), ServiceID.Yt, scViaYandex = true, fallbackOn = true))
        // выбор держится и при выключенном резерве; «Авто» его снимает
        assertTrue(TrackSourcePlan.keeps(via(ServiceID.Ym, FallbackReason.Pinned), ServiceID.Ym, scViaYandex = false, fallbackOn = false))
        assertFalse(TrackSourcePlan.keeps(via(ServiceID.Ym, FallbackReason.Pinned), null, scViaYandex = true, fallbackOn = true))
    }

    @Test
    fun choices() {
        fun ids(list: List<TrackSourcePlan.Choice>) = list.map { it.id }
        assertEquals(listOf("auto", "sc", "ym"), ids(TrackSourcePlan.choices("sc:1", listOf(ServiceID.Sc, ServiceID.Ym), null)))
        assertEquals(emptyList(), TrackSourcePlan.choices("sc:1", listOf(ServiceID.Sc), null), "выбирать не из чего")
        assertEquals(
            listOf("auto", "sc", "ym"),
            ids(TrackSourcePlan.choices("sc:1", listOf(ServiceID.Sc), ServiceID.Ym)),
            "закреплённое видно, даже если двойник сейчас не нашёлся",
        )
    }

    @Test
    fun pinnedOwnServiceIsLabeled() {
        val src = StreamSource.File("/x", "AAC 160")
        assertEquals("AAC 160 · SoundCloud", TrackSourcePlan.labeled(src, "sc:1", null, ServiceID.Sc).quality)
        assertEquals("AAC 160", TrackSourcePlan.labeled(src, "sc:1", null, null).quality, "«Авто» — как раньше")
    }

    @Test
    fun pinnedIsNotAFallbackToast() {
        val dir = File(requireNotNull(System.getProperty("sonar.assets")), "i18n")
        val i18n = I18n.load { name -> File(dir, name).takeIf { it.exists() }?.inputStream() }
        assertNull(FallbackPlan.toast(via(ServiceID.Ym, FallbackReason.Pinned), i18n.translator(Lang.Ru)))
    }
}
