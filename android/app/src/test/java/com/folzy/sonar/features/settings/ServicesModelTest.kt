package com.folzy.sonar.features.settings

import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.ServiceAccount
import com.folzy.sonar.core.providers.SoundCloudRepair
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServicesModelTest {
    @Test
    fun cookieTokenIsTakenFromHeader() {
        assertEquals("2-123-abc", SoundCloudCookie.token("sc_anonymous_id=1; oauth_token=2-123-abc; other=x"))
        assertEquals("2-123-abc", SoundCloudCookie.token("oauth_token=2-123-abc"))
        assertEquals("a=b", SoundCloudCookie.token("oauth_token=a=b"), "знак равенства внутри значения остаётся")
    }

    @Test
    fun cookieTokenIgnoresEmptyForeignAndRejected() {
        assertNull(SoundCloudCookie.token(null))
        assertNull(SoundCloudCookie.token(""))
        assertNull(SoundCloudCookie.token("oauth_token="))
        assertNull(SoundCloudCookie.token("my_oauth_token=zzz; oauth_tokens=yyy"))
        assertNull(SoundCloudCookie.token("oauth_token=old", ignore = "old"), "отвергнутый токен не берём")
        assertEquals("new", SoundCloudCookie.token("oauth_token=old; oauth_token=new", ignore = "old"))
    }

    @Test
    fun cookieTokenFromSeveralAddressesTakesFirstFound() {
        assertEquals("t2", SoundCloudCookie.token(listOf(null, "a=b", "oauth_token=t2", "oauth_token=t3")))
        assertNull(SoundCloudCookie.token(listOf(null, "")))
    }

    @Test
    fun cookieUrlsIncludeMobileHosts() {
        assertTrue("https://m.soundcloud.com/" in SoundCloudCookie.URLS)
        assertTrue("https://mobi.soundcloud.com/" in SoundCloudCookie.URLS)
        assertTrue("https://soundcloud.com/" in SoundCloudCookie.URLS)
    }

    @Test
    fun cardIsSignedOutWithoutAccount() {
        assertEquals(ServiceCard.SignedOut, serviceCard(null))
        assertEquals(ServiceCard.SignedOut, serviceCard(null, stale = true), "устаревший вход без аккаунта — просто не подключён")
    }

    @Test
    fun cardTrimsNameAndDropsBlankFields() {
        val card = serviceCard(ServiceAccount(name = "  Folzy ", avatarUrl = " "))
        assertEquals(ServiceCard.Connected("Folzy", null, stale = false), card)
        val unnamed = assertIs<ServiceCard.Connected>(serviceCard(ServiceAccount(name = "  ", avatarUrl = "https://a/b.png")))
        assertNull(unnamed.name)
        assertEquals("https://a/b.png", unnamed.avatarUrl)
    }

    @Test
    fun cardKeepsStaleFlag() {
        val card = assertIs<ServiceCard.Connected>(serviceCard(ServiceAccount(name = "x"), stale = true))
        assertTrue(card.stale)
    }

    @Test
    fun summaryListsConnectedServicesInOrder() {
        val both = MusicCore.Status(soundCloud = ServiceAccount(name = "a"), yandex = ServiceAccount(name = "b"))
        assertEquals(listOf(Service.Soundcloud, Service.Yandex), connectedServices(both))
        assertEquals("Не подключены", servicesSummary(MusicCore.Status()))
        assertEquals(listOf(Service.Yandex), connectedServices(MusicCore.Status(yandex = ServiceAccount(name = "b"))))
        assertTrue(servicesSummary(both).contains(" · "))
        val all = both.copy(youtube = ServiceAccount(name = "c"))
        assertEquals(listOf(Service.Soundcloud, Service.Yandex, Service.Youtube), connectedServices(all))
        assertEquals(listOf(Service.Youtube), connectedServices(MusicCore.Status(youtube = ServiceAccount(name = "c"))))
    }

    @Test
    fun spotifyIsInTheSummaryLastButNotInStreamServices() {
        val spotifyOnly = MusicCore.Status(spotify = ServiceAccount(name = "s"))
        assertEquals(emptyList(), connectedServices(spotifyOnly), "Spotify не в `Service`: потока нет")
        assertEquals("Spotify", servicesSummary(spotifyOnly))
        val mixed = MusicCore.Status(yandex = ServiceAccount(name = "b"), spotify = ServiceAccount(name = "s"))
        assertEquals(listOf("Яндекс Музыка", "Spotify"), connectedNames(mixed))
        assertEquals(listOf("Яндекс Музыка", "Spotify"), servicesSummary(mixed).split(" · "))
    }

    @Test
    fun premiumLabelIsOnlyForCardsThatAskForIt() {
        val account = ServiceAccount(name = "x", premium = true)
        assertTrue(assertIs<ServiceCard.Connected>(serviceCard(account, withPremium = true)).premium)
        assertFalse(assertIs<ServiceCard.Connected>(serviceCard(account)).premium, "у Яндекса подписку не показываем")
        assertFalse(assertIs<ServiceCard.Connected>(serviceCard(ServiceAccount(name = "x", premium = false), withPremium = true)).premium)
        assertFalse(assertIs<ServiceCard.Connected>(serviceCard(ServiceAccount(name = "x"), withPremium = true)).premium)
    }

    @Test
    fun yandexLinkOpensOnlyHttps() {
        assertEquals("https://ya.ru/device", YandexCodeLink.openUrl("https://ya.ru/device"))
        assertEquals(YandexCodeLink.DEFAULT_URL, YandexCodeLink.openUrl("http://evil.example"))
        assertEquals(YandexCodeLink.DEFAULT_URL, YandexCodeLink.openUrl("intent://x#Intent;end"))
        assertEquals(YandexCodeLink.DEFAULT_URL, YandexCodeLink.openUrl(""))
    }

    @Test
    fun deviceIdIsCreatedOnceAndReused() {
        var stored: String? = null
        var created = 0
        val create = { created++; "id-$created" }
        assertEquals("id-1", DeviceId.loadOrCreate({ stored }, { stored = it }, create))
        assertEquals("id-1", DeviceId.loadOrCreate({ stored }, { stored = it }, create))
        assertEquals(1, created)
        stored = ""
        assertEquals("id-2", DeviceId.loadOrCreate({ stored }, { stored = it }, create), "пустой id заменяется")
    }

    // Тихий вход: время — виртуальное, пауза двигает его вперёд

    private class Clock {
        var ms = 0L
        val now: () -> Long = { ms }
        val pause: suspend (Long) -> Unit = { ms += it }
    }

    @Test
    fun silentReturnsFreshCookieAtOnce() = runTest {
        val clock = Clock()
        val result = SoundCloudSilent.poll(
            ignore = "old",
            readToken = { ignore -> if (ignore == "old") "new" else "old" },
            deviceCheck = { false },
            now = clock.now,
            pause = clock.pause,
        )
        assertEquals(SoundCloudRepair.Silent.Fresh("new"), result)
        assertEquals(0L, clock.ms, "нашли сразу — не ждём")
    }

    @Test
    fun silentWaitsForCookieToAppear() = runTest {
        val clock = Clock()
        val result = SoundCloudSilent.poll(
            ignore = null,
            readToken = { if (clock.ms >= 3_000) "fresh" else null },
            deviceCheck = { false },
            now = clock.now,
            pause = clock.pause,
        )
        assertEquals(SoundCloudRepair.Silent.Fresh("fresh"), result)
        assertEquals(3_000L, clock.ms)
    }

    @Test
    fun silentReportsSameCookieAfterTimeout() = runTest {
        val clock = Clock()
        val result = SoundCloudSilent.poll(
            ignore = "old",
            readToken = { ignore -> if (ignore == null) "old" else null },
            deviceCheck = { false },
            now = clock.now,
            pause = clock.pause,
        )
        assertEquals(SoundCloudRepair.Silent.Same, result)
        assertEquals(SoundCloudSilent.WAIT_MS, clock.ms)
    }

    @Test
    fun silentReportsNoCookieWhenNothingAppears() = runTest {
        val clock = Clock()
        val result = SoundCloudSilent.poll(
            ignore = "old",
            readToken = { null },
            deviceCheck = { false },
            now = clock.now,
            pause = clock.pause,
        )
        assertEquals(SoundCloudRepair.Silent.NoCookie, result)
    }

    @Test
    fun silentReportsDeviceCheckButKeepsWaiting() = runTest {
        val clock = Clock()
        var checks = 0
        val stuck = SoundCloudSilent.poll(
            ignore = null,
            readToken = { null },
            deviceCheck = { checks++; true },
            now = clock.now,
            pause = clock.pause,
        )
        assertEquals(SoundCloudRepair.Silent.DeviceCheck, stuck)
        assertEquals(1, checks, "после первой находки страницу больше не спрашиваем")
        assertEquals(SoundCloudSilent.WAIT_MS, clock.ms, "проверка могла уйти сама — ждём до конца")

        val clock2 = Clock()
        val recovered = SoundCloudSilent.poll(
            ignore = null,
            readToken = { if (clock2.ms >= 5_000) "fresh" else null },
            deviceCheck = { true },
            now = clock2.now,
            pause = clock2.pause,
        )
        assertEquals(SoundCloudRepair.Silent.Fresh("fresh"), recovered, "новая cookie важнее проверки устройства")
    }
}
