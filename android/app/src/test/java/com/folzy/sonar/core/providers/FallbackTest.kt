package com.folzy.sonar.core.providers

import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.Lang
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineException
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** Резервный сервис — те же случаи, что `ios/SonarTests/FallbackTests.swift`, `windows/src/lib/fallback.test.ts` и тесты `services/fallback.rs`. */
class FallbackTest {
    private val i18n: I18n by lazy {
        val dir = File(requireNotNull(System.getProperty("sonar.assets")), "i18n")
        I18n.load { name -> File(dir, name).takeIf { it.exists() }?.inputStream() }
    }

    private fun toast(via: FallbackVia?, lang: Lang) = FallbackPlan.toast(via, i18n.translator(lang))

    private fun track(ref: String, artist: String, title: String, ms: Int, available: Boolean = true) = Track(
        ref = ref,
        title = title,
        artist = artist,
        artists = listOf(ArtistRef("yma:1", artist)),
        durationMs = ms,
        available = available,
    )

    // Порядок

    @Test
    fun defaultOrderComesFromRegistry() {
        assertEquals(listOf(ServiceID.Sc, ServiceID.Ym, ServiceID.Yt), FallbackPlan.defaultOrder, "VK убран — в резерве его нет")
        assertFalse(ServiceID.Sp in FallbackPlan.defaultOrder)
        assertFalse(ServiceID.Local in FallbackPlan.defaultOrder)
    }

    @Test
    fun savedOrderDropsUnknownAndRepeatsAndAppendsForgotten() {
        assertEquals(listOf(ServiceID.Yt, ServiceID.Ym, ServiceID.Sc), FallbackPlan.order("yt,yandex,sp,yt,nope"))
        assertEquals(listOf(ServiceID.Sc, ServiceID.Ym, ServiceID.Yt), FallbackPlan.order(" vk , sc "), "сохранённый VK отбрасывается")
    }

    @Test
    fun emptyOrderIsDefault() {
        assertEquals(FallbackPlan.defaultOrder, FallbackPlan.order(""))
        assertEquals(FallbackPlan.defaultOrder, FallbackPlan.order(null))
    }

    @Test
    fun encodeRoundTrips() {
        val order = listOf(ServiceID.Yt, ServiceID.Sc, ServiceID.Ym)
        assertEquals("yt,sc,ym", FallbackPlan.encode(order))
        assertEquals(order, FallbackPlan.order(FallbackPlan.encode(order)))
    }

    @Test
    fun settingsParseOrder() {
        val settings = FallbackSettings.parse(enabled = false, saved = "ym")
        assertFalse(settings.enabled)
        assertEquals(listOf(ServiceID.Ym, ServiceID.Sc, ServiceID.Yt), settings.order)
        assertEquals(FallbackSettings(), FallbackSettings.parse(enabled = true, saved = ""))
    }

    @Test
    fun candidatesSkipSourceAndTried() {
        val order = listOf(ServiceID.Sc, ServiceID.Ym, ServiceID.Yt)
        assertEquals(listOf(ServiceID.Ym, ServiceID.Yt), FallbackPlan.candidates(order, ServiceID.Sc, emptyList()))
        assertEquals(listOf(ServiceID.Sc, ServiceID.Yt), FallbackPlan.candidates(order, ServiceID.Sp, listOf(ServiceID.Ym)))
        assertEquals(order, FallbackPlan.candidates(order, ServiceID.Vk, emptyList()), "старый трек VK уходит в резерв")
    }

    @Test
    fun movedReturnsNewList() {
        val list = listOf(ServiceID.Sc, ServiceID.Ym, ServiceID.Yt)
        assertEquals(listOf(ServiceID.Sc, ServiceID.Yt, ServiceID.Ym), FallbackPlan.moved(list, 2, -1))
        assertEquals(listOf(ServiceID.Ym, ServiceID.Sc, ServiceID.Yt), FallbackPlan.moved(list, 0, 1))
        assertEquals(list, FallbackPlan.moved(list, 0, -1))
        assertEquals(list, FallbackPlan.moved(list, 2, 1))
        assertEquals(listOf(ServiceID.Sc, ServiceID.Ym, ServiceID.Yt), list)
    }

    @Test
    fun canBackUpOnlyWithSearchAndStream() {
        assertTrue(FallbackPlan.canBackUp(ServiceRegistry.info(ServiceID.Yt)))
        assertFalse(FallbackPlan.canBackUp(ServiceRegistry.info(ServiceID.Sp)))
        assertFalse(FallbackPlan.canBackUp(ServiceRegistry.info(ServiceID.Local)))
    }

    // Правила резерва

    @Test
    fun gateLetsFailureThroughOnlyOnSecondNonNetworkAttempt() {
        assertTrue(FallbackGate.allows(FallbackReason.Unavailable, attempts = 1, network = false))
        assertTrue(FallbackGate.allows(FallbackReason.Preview, attempts = 1, network = true))
        assertTrue(FallbackGate.allows(FallbackReason.Premium, attempts = 1, network = false))
        assertFalse(FallbackGate.allows(FallbackReason.Failed, attempts = 1, network = false))
        assertFalse(FallbackGate.allows(FallbackReason.Failed, attempts = 2, network = true))
        assertTrue(FallbackGate.allows(FallbackReason.Failed, attempts = 2, network = false))
    }

    @Test
    fun routeAfterFailureSurvivesOnlyRetries() {
        assertTrue(FallbackGate.keepsRoute(FallbackReason.Failed, retry = true))
        assertFalse(FallbackGate.keepsRoute(FallbackReason.Failed, retry = false))
        assertTrue(FallbackGate.keepsRoute(FallbackReason.Unavailable, retry = false))
    }

    @Test
    fun networkErrorsAreNotAnotherServiceReason() {
        assertTrue(FallbackGate.isNetwork(OfflineException()))
        assertTrue(FallbackGate.isNetwork(UnknownHostException("x")))
        assertTrue(FallbackGate.isNetwork(InterruptedIOException("timeout")))
        assertFalse(FallbackGate.isNetwork(Unplayable(FallbackReason.Failed, "нет")))
    }

    @Test
    fun lostConnectionKeepsTheTrackEvenInsidePlayerError() {
        assertTrue(FallbackGate.keepsCurrent(UnknownHostException("x")))
        assertTrue(FallbackGate.keepsCurrent(InterruptedIOException("timeout")))
        // так сетевую причину отдаёт ExoPlayer: PlaybackException → HttpDataSourceException → SocketException
        assertTrue(FallbackGate.keepsCurrent(IllegalStateException(IOException(SocketException("reset")))))
    }

    @Test
    fun brokenTrackAndOfflineModeStillSkip() {
        assertFalse(FallbackGate.keepsCurrent(Unplayable(FallbackReason.Failed, "нет")))
        assertFalse(FallbackGate.keepsCurrent(ServiceError("HTTP 404")))
        assertFalse(FallbackGate.keepsCurrent(IllegalStateException(IOException("Response code: 403"))))
        // офлайн-режим: трека нет на телефоне — идём к следующему скачанному
        assertFalse(FallbackGate.keepsCurrent(OfflineException()))
    }

    @Test
    fun loopedCausesDoNotHang() {
        val outer = IOException("a")
        outer.initCause(IOException("b", outer))
        assertFalse(FallbackGate.keepsCurrent(outer))
    }

    // Тост и плашка

    @Test
    fun toastNamesBothServices() {
        val via = FallbackVia("yt:abc", ServiceID.Yt, ServiceID.Sc, FallbackReason.Unavailable)
        assertEquals("Играет из YouTube Music — в SoundCloud недоступен", toast(via, Lang.Ru))
        assertEquals("Playing from YouTube Music — unavailable on SoundCloud", toast(via, Lang.En))
    }

    @Test
    fun toastByReason() {
        val preview = FallbackVia("sc:1", ServiceID.Sc, ServiceID.Ym, FallbackReason.Preview)
        assertEquals("Играет из SoundCloud — в Яндекс Музыке только отрывок", toast(preview, Lang.Ru))
        assertEquals("Грає з SoundCloud — у Яндекс Музиці лише уривок", toast(preview, Lang.Uk))
        val premium = FallbackVia("ym:1", ServiceID.Ym, ServiceID.Sp, FallbackReason.Premium)
        assertEquals("Играет из Яндекс Музыка — в Spotify нужна подписка", toast(premium, Lang.Ru))
        val failed = FallbackVia("vk:1_2", ServiceID.Vk, ServiceID.Yt, FallbackReason.Failed)
        assertEquals("Играет из VK Музыка: YouTube Music не отдал поток", toast(failed, Lang.Ru))
    }

    @Test
    fun preferredAndPinnedHaveNoToast() {
        assertNull(toast(FallbackVia("ym:1", ServiceID.Ym, ServiceID.Sc, FallbackReason.Preferred), Lang.Ru))
        assertNull(toast(FallbackVia("ym:1", ServiceID.Ym, ServiceID.Sc, FallbackReason.Pinned), Lang.Ru))
        assertNull(toast(null, Lang.Ru))
    }

    @Test
    fun toastAndLabelKeysAreTranslatedEverywhere() {
        val keys = FallbackPlan.TOAST_KEYS + "играет с {service}" + "поток не открылся"
        for (lang in Lang.translated) {
            for (key in keys) {
                val value = assertNotNull(i18n.lookup(key, lang), "$lang: $key")
                assertEquals(key.contains("{to}"), value.contains("{to}"), "$lang: $key")
                assertEquals(key.contains("{from}"), value.contains("{from}"), "$lang: $key")
                assertEquals(key.contains("{service}"), value.contains("{service}"), "$lang: $key")
            }
        }
    }

    // Всплывашка резерва — одна на трек

    @Test
    fun noticeOncePerTrack() {
        val via = FallbackVia("ym:1", ServiceID.Ym, ServiceID.Sc, FallbackReason.Preview)
        val ru = i18n.translator(Lang.Ru)
        val first = FallbackNotice.next(via, "sc:1", null, ru)
        assertEquals("Играет из Яндекс Музыка — в SoundCloud только отрывок", first.text)
        assertEquals("sc:1", first.shown)
        val again = FallbackNotice.next(via, "sc:1", first.shown, ru)
        assertNull(again.text)
        assertEquals("sc:1", again.shown)
        val other = FallbackNotice.next(via, "sc:2", again.shown, ru)
        assertNotNull(other.text)
        assertEquals("sc:2", other.shown)
    }

    @Test
    fun noticeResetsOnTrackWithoutFallback() {
        val ru = i18n.translator(Lang.Ru)
        val via = FallbackVia("ym:1", ServiceID.Ym, ServiceID.Sc, FallbackReason.Unavailable)
        val plain = FallbackNotice.next(null, "sc:2", "sc:1", ru)
        assertNull(plain.text)
        assertNull(plain.shown)
        assertNotNull(FallbackNotice.next(via, "sc:1", plain.shown, ru).text)
        val preferred = FallbackVia("ym:1", ServiceID.Ym, ServiceID.Sc, FallbackReason.Preferred)
        assertNull(FallbackNotice.next(preferred, "sc:3", null, ru).text)
    }

    @Test
    fun noticeHoldsFourSeconds() {
        val note = "Играет из Яндекс Музыка — в SoundCloud только отрывок"
        assertEquals(4.0, FallbackNotice.seconds(note, note))
        assertEquals(2.6, FallbackNotice.seconds("Следующим: «Дежавю»", note))
        assertEquals(2.6, FallbackNotice.seconds(note, null))
    }

    @Test
    fun returnOfferedOnlyAfterFailure() {
        assertTrue(FallbackNotice.canReturn(FallbackVia("ym:1", ServiceID.Ym, ServiceID.Sc, FallbackReason.Failed)))
        assertFalse(FallbackNotice.canReturn(FallbackVia("ym:1", ServiceID.Ym, ServiceID.Sc, FallbackReason.Preview)))
        assertFalse(FallbackNotice.canReturn(null))
    }

    @Test
    fun labeledAddsServiceName() {
        assertEquals(
            StreamSource.File("https://x/a.mp3", "MP3 320 · Яндекс Музыка"),
            FallbackPlan.labeled(StreamSource.File("https://x/a.mp3", "MP3 320"), ServiceID.Ym),
        )
        assertEquals(
            StreamSource.Hls("https://x/a.m3u8", "AAC 160 · SoundCloud"),
            FallbackPlan.labeled(StreamSource.Hls("https://x/a.m3u8", "AAC 160"), ServiceID.Sc),
        )
    }

    @Test
    fun nameIn() {
        assertEquals("Яндекс Музыке", ServiceRegistry.info(ServiceID.Ym).nameIn)
        assertEquals("VK Музыке", ServiceRegistry.info(ServiceID.Vk).nameIn)
        assertEquals("SoundCloud", ServiceRegistry.info(ServiceID.Sc).nameIn)
        assertEquals("локальных файлах", ServiceRegistry.info(ServiceID.Local).nameIn)
    }

    // Причины

    @Test
    fun reasonOfErrors() {
        assertEquals(FallbackReason.Premium, Unplayable.reason(Unplayable(FallbackReason.Premium, "Spotify: нужен резервный сервис")))
        assertEquals(FallbackReason.Failed, Unplayable.reason(IllegalStateException("сеть")))
        assertNull(Unplayable.preview(IllegalStateException("сеть")))
        val source = StreamSource.File("https://x/p.mp3", "MP3")
        assertEquals(source, Unplayable.preview(Unplayable(FallbackReason.Preview, "отрывок", source)))
        assertEquals("нет", Unplayable(FallbackReason.Unavailable, "нет").message)
    }

    // Сверка

    @Test
    fun scoreIgnoresAvailabilityButBestDoesNot() {
        val wanted = TrackMatch.soundCloud("EsDeeKid", null, "4 Raws", 146_000)
        val gone = track("ym:1", "EsDeeKid", "4 Raws", 146_500, available = false)
        assertNotNull(wanted.score(gone))
        assertNull(wanted.best(listOf(gone)))
    }

    @Test
    fun scoreRejectsVersionsAndDuration() {
        val wanted = TrackMatch.soundCloud("A", null, "Song", 100_000)
        assertNull(wanted.score(track("ym:1", "A", "Song (Slowed)", 100_000)))
        assertNull(wanted.score(track("ym:2", "A", "Song", 104_000)))
        assertNull(wanted.score(track("ym:3", "B", "Song", 100_000)))
        assertNotNull(wanted.score(track("ym:4", "A", "Song", 101_000)))
    }

    @Test
    fun rejectsVersionSubstitutionEvenWhenTheTitleCoreMatches() {
        val plain = track("ym:1", "A", "Morning Lights", 100_000)
        for (label in listOf("Live", "Remix", "Acoustic", "Sped Up", "SpedUp", "SpeedUp", "Лайв", "Акустическая")) {
            val other = track("ym:2", "A", "Morning Lights ($label)", 100_000)
            assertFalse(TrackMatch.sameTrack(other, plain), label)
            assertNull(TrackMatch.from(other).best(listOf(plain)), label)
        }
        val joined = track("ym:3", "A", "Morning Lights (SpedUp)", 100_000)
        assertTrue(TrackMatch.sameTrack(joined, track("ym:4", "A", "Morning Lights [Sped Up]", 100_000)))
    }

    @Test
    fun separatesRecordingVersions() {
        for ((one, two) in listOf(
            "Live in Paris 2021" to "Live in Paris 2022",
            "Acoustic Session 1" to "Acoustic Session 2",
            "DJ One Mix" to "DJ Two Mix",
            "Radio Edit 1" to "Radio Edit 2",
            "2016 Remaster" to "2018 Remaster",
            "Remastered 2016" to "Remastered 2018",
            "Ремастер 2016" to "Ремастер 2018",
            "Концерт 2021" to "Концерт 2022",
        )) {
            val first = track("ym:1", "A", "Morning Lights ($one)", 180_000)
            val other = track("ym:2", "A", "Morning Lights ($two)", 180_000)
            val twin = track("ym:3", "A", "Morning Lights [${one.uppercase()}]", 180_100)
            assertFalse(TrackMatch.sameTrack(first, other), one)
            assertTrue(TrackMatch.sameTrack(first, twin), one)
            assertEquals(twin.ref, TrackMatch.from(first).best(listOf(other, twin))?.ref, one)
            val sc = TrackMatch.soundCloud("A", null, first.title, 180_000)
            assertNull(sc.score(other), one)
            assertNotNull(sc.score(twin), one)
        }
        val original = track("ym:7", "A", "Song", 200_000)
        assertTrue(TrackMatch.sameTrack(original, track("ym:8", "A", "Song (Remastered)", 201_500)))
        assertFalse(TrackMatch.sameTrack(original, track("ym:9", "A", "Song (Remastered 2016)", 201_500)))
        val dated = track("ym:4", "A", "Song Live (Paris 2021)", 180_000)
        assertFalse(TrackMatch.sameTrack(dated, track("ym:5", "A", "Song Live", 180_000)))
        assertTrue(TrackMatch.sameTrack(dated, track("ym:6", "A", "Song Live [Paris 2021]", 180_000)))
    }

    @Test
    fun rejectsNearlyIdenticalNamedRemixesAndEmptyTitles() {
        val first = track("ym:1", "A", "Morning Lights (DJ One Remix)", 100_000)
        val other = track("ym:2", "A", "Morning Lights (DJ Two Remix)", 100_000)
        assertFalse(TrackMatch.sameTrack(first, other))
        assertFalse(TrackMatch.sameTrack(first, track("ym:6", "A", "Morning Lights (DJ Two Remix Official Audio)", 100_000)))
        assertTrue(TrackMatch.sameTrack(first, track("ym:3", "A", "Morning Lights [DJ ONE Remix]", 100_000)))
        assertFalse(TrackMatch.sameTrack(track("ym:4", "A", "---", 100_000), track("ym:5", "A", "!!!", 100_000)))
    }

    @Test
    fun sameTrackAcrossServices() {
        val youtube = track("yt:abc", "Кизару", "Дежавю", 180_000)
        val yandex = track("ym:8", "Кизару", "Дежавю", 181_500)
        assertTrue(TrackMatch.sameTrack(youtube, yandex))
        assertTrue(TrackMatch.sameTrack(yandex, youtube))
        assertTrue(TrackMatch.sameTrack(yandex, yandex))
        assertFalse(TrackMatch.sameTrack(yandex, track("yt:x", "Кизару", "Дежавю (Remix)", 181_000)))
    }

    @Test
    fun fromTrackUsesArtistsAndTitle() {
        val wanted = TrackMatch.from(track("vk:1_2", "Кизару", "Дежавю", 180_000))
        assertEquals(listOf("Кизару Дежавю"), wanted.queries)
        assertEquals(180_000, wanted.durationMs)
    }

    // Подпись «играет с …»

    @Test
    fun playsFromNamesRealSource() {
        val ru = i18n.translator(Lang.Ru)
        assertEquals(ServiceID.Sc, PlaysFrom.service("sp:abc", ServiceID.Sc))
        assertEquals("играет с SoundCloud", PlaysFrom.label("sp:abc", ServiceID.Sc, ru))
        assertEquals("играет с YouTube Music", PlaysFrom.label("sp:abc", ServiceID.Yt, ru))
        assertEquals("играет с Яндекс Музыка", PlaysFrom.label("sc:1", ServiceID.Ym, ru), "резерв у любого сервиса (2026-12-07)")
    }

    @Test
    fun playsFromIsSilentWithoutSourceOrForOwnService() {
        val ru = i18n.translator(Lang.Ru)
        assertNull(PlaysFrom.label("sp:abc", null, ru), "источник ещё не найден")
        assertNull(PlaysFrom.label("sc:1", ServiceID.Sc, ru), "играет свой сервис")
        assertNull(PlaysFrom.label("sp:abc", ServiceID.Sp, ru), "играет сам Spotify")
    }
}
