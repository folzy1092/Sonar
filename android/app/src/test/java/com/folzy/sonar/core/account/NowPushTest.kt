package com.folzy.sonar.core.account

import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.FallbackReason
import com.folzy.sonar.core.providers.FallbackVia
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.RepeatMode
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Test

/** «Сейчас играет» на сервер — те же случаи, что в `ios/SonarTests/NowPushTests.swift` и `now_push.rs` ПК. */
@OptIn(ExperimentalCoroutinesApi::class)
class NowPushTest {
    private val now = 1_800_000_000_000L

    private fun track(ref: String, durationMs: Int = 200_000, cover: String? = "https://c/$ref.jpg", album: AlbumRef? = null) =
        Track(ref = ref, title = "Song $ref", artist = "A", durationMs = durationMs, coverUrl = cover, album = album)

    private fun snap(count: Int, pos: Int, playing: Boolean = true): PlaybackState {
        val queue = (0 until count).map { track("sc:$it") }
        return PlaybackState(
            current = queue[pos], isPlaying = playing, positionMs = 12_500, durationMs = 200_000, queue = queue, pos = pos,
            repeat = RepeatMode.All, context = "Любимые",
        )
    }

    private fun encode(state: NowPush.State): JsonObject =
        SonarJson.parseToJsonElement(SonarJson.encodeToString(NowPush.State.serializer(), state)).jsonObject

    @Test
    fun currentTrackGoesWithMeta() {
        val state = NowPush.state(snap(3, pos = 1), "d1", now)
        assertEquals("sc:1", state.ref)
        assertEquals(12_500L, state.positionMs)
        assertEquals(listOf("sc:0", "sc:1", "sc:2"), state.queue)
        assertEquals(1, state.queueIndex)
        assertEquals(NowPush.Meta("Song sc:1", "A", "https://c/sc:1.jpg", 200_000), state.track)
        val json = encode(state)
        assertEquals("all", json.getValue("repeat").jsonPrimitive.content)
        assertEquals(now, json.getValue("client_ts").jsonPrimitive.long)
        assertEquals("d1", json.getValue("device_id").jsonPrimitive.content)
        assertEquals(true, json.getValue("is_playing").jsonPrimitive.content.toBoolean())
        assertEquals("Любимые", json.getValue("context").jsonPrimitive.content)
        assertNotNull(json["track"])
    }

    @Test
    fun unknownLengthComesFromPlayerOrIsOmitted() {
        val bare = track("sc:1", durationMs = 0, cover = "")
        assertEquals(93_000, NowPush.meta(bare, playerDurationMs = 93_000).durationMs, "длину знает плеер")
        val none = NowPush.meta(bare, playerDurationMs = 0)
        assertNull(none.durationMs)
        assertNull(none.coverUrl)
        val json = SonarJson.parseToJsonElement(SonarJson.encodeToString(NowPush.Meta.serializer(), none)).jsonObject
        assertNull(json["duration_ms"], "не знаем — не шлём ноль")
        assertNull(json["cover_url"])
        assertEquals(200_000, NowPush.meta(track("sc:2"), playerDurationMs = 1).durationMs, "своя длина важнее плеера")
    }

    @Test
    fun albumGoesWithMetaWhenKnown() {
        assertNull(NowPush.meta(track("sc:2"), 0).album)
        val meta = NowPush.meta(track("sc:2", album = AlbumRef("scalb:7", "дом")), 0)
        val json = SonarJson.parseToJsonElement(SonarJson.encodeToString(NowPush.Meta.serializer(), meta)).jsonObject
        val album = json.getValue("album").jsonObject
        assertEquals("scalb:7", album.getValue("ref").jsonPrimitive.content)
        assertEquals("дом", album.getValue("title").jsonPrimitive.content)
        assertNull(NowPush.meta(track("sc:2", album = AlbumRef("scalb:7", " ")), 0).album, "без названия не шлём")
        assertNull(NowPush.meta(track("sc:2", album = AlbumRef("", "дом")), 0).album, "без ref не шлём")
    }

    @Test
    fun trackUrlGoesOnlyWhenHttps() {
        fun metaUrl(url: String?) = NowPush.meta(track("sc:2").copy(url = url), 0)
        assertEquals("https://soundcloud.com/a/b", metaUrl("https://soundcloud.com/a/b").url)
        assertNull(metaUrl("http://soundcloud.com/a/b").url, "http не шлём")
        assertNull(metaUrl(null).url)
        assertNull(metaUrl("").url)
        val json = SonarJson.parseToJsonElement(SonarJson.encodeToString(NowPush.Meta.serializer(), metaUrl("https://soundcloud.com/a/b"))).jsonObject
        assertEquals("https://soundcloud.com/a/b", json.getValue("url").jsonPrimitive.content)
        val bare = SonarJson.parseToJsonElement(SonarJson.encodeToString(NowPush.Meta.serializer(), metaUrl(null))).jsonObject
        assertFalse("url" in bare, "неизвестной ссылки в теле нет вовсе")
    }

    @Test
    fun playedNamesServiceOnlyWhenSoundComesFromAnotherOne() {
        val via = FallbackVia(ref = "ym:9", service = ServiceID.Ym, from = ServiceID.Sc, reason = FallbackReason.Unavailable)
        assertEquals(NowPush.Played(source = "ym"), NowPush.played("sc:1", via))
        assertNull(NowPush.played("sc:1", null))
        assertNull(NowPush.played(null, via))
        assertNull(NowPush.played("ym:1", via), "тот же сервис — не фолбэк")
        val body = encode(NowPush.state(snap(1, pos = 0), "d1", now, NowPush.played("sc:0", via)))
        assertEquals("ym", body.getValue("played").jsonObject.getValue("source").jsonPrimitive.content)
        assertFalse("url" in body.getValue("played").jsonObject)
        assertFalse("played" in encode(NowPush.state(snap(1, pos = 0), "d1", now)))
    }

    @Test
    fun playedCarriesReplacementUrlOnlyOverHttps() {
        fun via(url: String?) = FallbackVia("ym:2", ServiceID.Ym, ServiceID.Sc, FallbackReason.Unavailable, url = url)
        val https = "https://music.yandex.ru/track/2"
        assertEquals(NowPush.Played(source = "ym", url = https), NowPush.played("sc:1", via(https)))
        assertEquals(NowPush.Played(source = "ym"), NowPush.played("sc:1", via("http://music.yandex.ru/track/2")))
        assertEquals(NowPush.Played(source = "ym"), NowPush.played("sc:1", via(null)))
        val body = encode(NowPush.state(snap(1, pos = 0), "d1", now, NowPush.played("sc:0", via(https))))
        assertEquals(https, body.getValue("played").jsonObject.getValue("url").jsonPrimitive.content)
    }

    @Test
    fun longQueueIsCutAroundCurrent() {
        val state = NowPush.state(snap(500, pos = 300, playing = false), "d1", now)
        assertEquals(NowPush.QUEUE_MAX, state.queue.size)
        assertEquals("sc:250", state.queue.first())
        assertEquals(NowPush.QUEUE_BEFORE, state.queueIndex)
        assertEquals("sc:300", state.queue[state.queueIndex!!])
        assertEquals(500, state.queueTotal)
    }

    @Test
    fun queueNearTheStartIsNotShifted() {
        val state = NowPush.state(snap(500, pos = 10), "d1", now)
        assertEquals("sc:0", state.queue.first())
        assertEquals(10, state.queueIndex)
        assertEquals(NowPush.QUEUE_MAX, state.queue.size)
    }

    @Test
    fun nothingPlayingIsStopped() {
        for (empty in listOf(null, PlaybackState(isPlaying = true))) {
            val state = NowPush.state(empty, "d1", now)
            assertNull(state.ref)
            assertFalse(state.isPlaying)
            assertNull(state.track)
            val json = encode(state)
            assertNull(json["ref"], "пустого ref в теле нет — сервер покажет «остановлено»")
            assertNull(json["track"])
        }
    }

    @Test
    fun platformIsAndroid() {
        assertEquals("android", NowPushGate.PLATFORM)
    }

    // Когда слать

    @Test
    fun triggerPushesOnTrackPauseQueueChangeAndSeek() {
        val trigger = NowPushTrigger()
        val base = snap(3, pos = 0)
        assertTrue(trigger.shouldPush(base, now), "первое состояние уходит")
        assertFalse(trigger.shouldPush(base.copy(positionMs = base.positionMs + 500), now + 500), "тик позиции — нет")
        assertTrue(trigger.shouldPush(snap(3, pos = 1), now + 600), "смена трека")
        val second = snap(3, pos = 1)
        assertTrue(trigger.shouldPush(second.copy(isPlaying = false), now + 700), "пауза")
        assertFalse(trigger.shouldPush(second.copy(isPlaying = false), now + 800))
        assertTrue(trigger.shouldPush(second.copy(isPlaying = false, shuffle = true), now + 900), "перемешивание")
        assertTrue(trigger.shouldPush(second.copy(isPlaying = false, shuffle = true, queue = second.queue.drop(1)), now + 1_000), "очередь другая")
        assertTrue(trigger.shouldPush(second.copy(isPlaying = false, shuffle = true, queue = second.queue.drop(1), positionMs = 90_000), now + 1_100), "перемотка")
    }

    @Test
    fun triggerBeatsEveryTenSecondsWhilePlayingOnly() {
        val trigger = NowPushTrigger()
        val playing = snap(2, pos = 0).copy(positionMs = 0)
        assertTrue(trigger.shouldPush(playing, now))
        assertFalse(trigger.shouldPush(playing.copy(positionMs = 9_000), now + 9_000))
        assertTrue(trigger.shouldPush(playing.copy(positionMs = 10_000), now + 10_000), "раз в 10 с")
        val paused = playing.copy(isPlaying = false, positionMs = 10_000)
        assertTrue(trigger.shouldPush(paused, now + 10_100))
        assertFalse(trigger.shouldPush(paused, now + 60_000), "на паузе без пульса")
    }

    @Test
    fun triggerIgnoresEmptyPlayerAtStartButReportsStop() {
        val trigger = NowPushTrigger()
        assertFalse(trigger.shouldPush(PlaybackState(), now), "пустой плеер на старте не затирает чужое «играет»")
        assertTrue(trigger.shouldPush(snap(2, pos = 0), now + 1))
        assertTrue(trigger.shouldPush(PlaybackState(), now + 2), "сервис закрылся — остановлено")
    }

    @Test
    fun triggerStaysSilentUntilHumanTouchesRestoredQueue() {
        val trigger = NowPushTrigger()
        val restored = snap(2, pos = 0, playing = false).copy(fromSnapshot = true)
        assertFalse(trigger.shouldPush(restored, now), "поднятое из снимка серверу не шлём")
        assertFalse(trigger.shouldPush(restored.copy(positionMs = 90_000), now + 60_000))
        assertTrue(trigger.shouldPush(restored.copy(fromSnapshot = false, isPlaying = true), now + 61_000), "первое действие — шлём")
    }

    // Повторы

    private class Recorder(var failLeft: Int = 0, val failWith: () -> Exception = { NowPushHttpError(0, "network", "нет связи", "таймаут") }) {
        val sent = mutableListOf<String?>()
        val delays = mutableListOf<Double>()

        suspend fun send(state: NowPush.State) {
            sent += state.ref
            if (failLeft > 0) {
                failLeft -= 1
                throw failWith()
            }
        }

        suspend fun slept(seconds: Double) {
            delays += seconds
        }
    }

    private fun state(pos: Int) = NowPush.state(snap(3, pos = pos, playing = false), "d1", now)

    private fun TestScope.pusher(
        rec: Recorder,
        sleep: suspend (Double) -> Unit = rec::slept,
        offline: Boolean = false,
        clockMs: Long = now,
    ) = NowPusher(this, sleep = sleep, clock = { clockMs }, publish = {}, offline = { offline })

    @Test
    fun failedPushRetriesWithBackoffUntilSent() = runTest {
        val rec = Recorder(failLeft = 3)
        val pusher = pusher(rec)
        pusher.submit(state(1), rec::send)
        advanceUntilIdle()
        assertEquals(listOf(5.0, 15.0, 30.0), rec.delays)
        assertEquals(listOf<String?>("sc:1", "sc:1", "sc:1", "sc:1"), rec.sent, "повтор — то же состояние")
        assertEquals(0, pusher.status.failures)
        assertNotNull(pusher.status.lastOk)
        assertEquals("таймаут", pusher.status.lastError, "последняя ошибка остаётся видна")
        assertFalse(pusher.isRetrying)
    }

    @Test
    fun newStateDuringRetryReplacesOldAndGoesAtOnce() = runTest {
        val rec = Recorder(failLeft = 1)
        // повтор «ждёт» минуту — новое состояние должно уйти, не дожидаясь его
        val pusher = pusher(rec, sleep = { delay(60_000) })
        pusher.submit(state(0), rec::send)
        assertTrue(pusher.isRetrying)
        pusher.submit(state(2), rec::send)
        assertEquals(listOf<String?>("sc:0", "sc:2"), rec.sent, "старое не повторяется, новое ушло сразу")
        assertFalse(pusher.isRetrying)
        advanceUntilIdle()
        assertEquals(listOf<String?>("sc:0", "sc:2"), rec.sent, "отменённый повтор не шлёт")
    }

    @Test
    fun unauthorizedIsNotRetried() = runTest {
        val rec = Recorder()
        val pusher = pusher(rec)
        pusher.submit(state(0)) { throw NowPushHttpError(401, "unauthorized", "нет") }
        assertFalse(pusher.isRetrying)
        assertEquals("HTTP 401", pusher.status.lastError)
        assertEquals(1, pusher.status.failures)
        assertTrue(NowPusher.retryable(NowPushHttpError(429, "http_429")))
        assertTrue(NowPusher.retryable(NowPushHttpError(502, "http_502")))
        assertTrue(NowPusher.retryable(IOException("обрыв")))
        assertFalse(NowPusher.retryable(NowPushHttpError(400, "bad")))
    }

    @Test
    fun backoffStopsGrowingAtSixtySeconds() = runTest {
        val rec = Recorder(failLeft = 6)
        val pusher = pusher(rec)
        pusher.submit(state(1), rec::send)
        advanceUntilIdle()
        assertEquals(7, rec.sent.size)
        assertEquals(listOf(5.0, 15.0, 30.0, 60.0, 60.0, 60.0), rec.delays)
    }

    @Test
    fun offlineAndStaleStatesAreNotRetried() = runTest {
        val rec = Recorder(failLeft = 5)
        val off = pusher(rec, offline = true)
        off.submit(state(0), rec::send)
        assertFalse(off.isRetrying, "в офлайне — без повторов")
        // снимок сделан 10 минут назад (часы ушли вперёд) — старое не повторяем
        val late = pusher(rec, clockMs = now + 600_000)
        late.submit(state(1), rec::send)
        assertFalse(late.isRetrying, "старое состояние перетёрло бы живое с другого устройства")
        advanceUntilIdle()
        assertEquals(2, rec.sent.size)
    }

    @Test
    fun onlyLatestStateGoesWhileRequestIsInFlight() = runTest {
        val rec = Recorder()
        val gate = CompletableDeferred<Unit>()
        val pusher = pusher(rec)
        val first = async {
            pusher.submit(state(0)) { rec.send(it); gate.await() }
        }
        advanceUntilIdle()
        pusher.submit(state(1), rec::send)
        pusher.submit(state(2), rec::send)
        gate.complete(Unit)
        first.await()
        assertEquals(listOf<String?>("sc:0", "sc:2"), rec.sent, "промежуточное не уходит, старое не перетирает новое")
    }

    @Test
    fun describeHidesAddressesAndBodies() {
        assertEquals("таймаут", NowPusher.describe(NowPushHttpError(0, "network", "x", "таймаут")))
        assertEquals("нет связи", NowPusher.describe(NowPushHttpError(0, "network")))
        assertEquals("HTTP 429", NowPusher.describe(NowPushHttpError(429, "http_429", "https://secret/token")))
        assertEquals("нет связи", NowPusher.describe(java.net.UnknownHostException("try-sonar.ru")))
    }

    // Подпись статуса

    @Test
    fun statusLine() {
        val time = { ms: Long -> "T$ms" }
        assertNull(NowPushStatus().line(time), "ничего не отправляли — строки нет")
        assertEquals("Отправлено в T5", NowPushStatus(lastOk = 5).line(time))
        assertEquals("Не уходит: HTTP 429", NowPushStatus(lastError = "HTTP 429", failures = 2).line(time))
        assertEquals(
            "Не уходит: HTTP 429 · последний раз в T5",
            NowPushStatus(lastOk = 5, lastError = "HTTP 429", failures = 1).line(time),
        )
        assertEquals("Отправлено в T9", NowPushStatus(lastOk = 9, lastError = "HTTP 429", failures = 0).line(time), "ушло — старая ошибка не показывается")
    }
}
