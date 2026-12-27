package com.folzy.sonar.core.social

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.account.SessionVault
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.storage.InMemorySecretStore
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test

class InboxStoreTest {
    private val now = 1_800_000_000_000L
    private val track = Track("sc:1", "Трек", "Артист", durationMs = 1000, coverUrl = "https://c/1.jpg")

    private fun item(id: String, kind: String = "suggestion", created: Long = now - 1000, updated: Long = created, answer: String? = null) =
        InboxItem(id, kind, InboxItem.From("kostya", "Костя"), InboxCard.of(track), if (kind == "reaction") "🔥" else null, answer, created, updated)

    private class FakeApi : InboxApi {
        val calls = mutableListOf<String>()
        var inbox: List<InboxItem> = emptyList()
        var failing: ApiError? = null
        var gate: CompletableDeferred<Unit>? = null
        var answered: InboxAnswered? = null

        override suspend fun list(since: Long, sinceId: String?): List<InboxItem> {
            calls += "list:$since"
            failing?.let { throw it }
            return inbox
        }

        override suspend fun react(to: String, track: Track, emoji: String) {
            calls += "react:$to:$emoji"
            failing?.let { throw it }
        }

        override suspend fun suggest(to: String, track: Track) {
            calls += "suggest:$to"
        }

        override suspend fun markRead(id: String): InboxItem {
            val item = inbox.first { it.id == id }
            return item.copy(readAt = item.createdAt + 100, updatedAt = item.updatedAt + 100)
        }

        override suspend fun answer(id: String, action: InboxAnswer): InboxAnswered {
            calls += "answer:$id:${action.raw}"
            gate?.await()
            failing?.let { throw it }
            return answered!!
        }
    }

    private val api = FakeApi()
    private var offline = false
    private var session = true
    private var me = "ann"
    private var notify = true
    private var time = now
    private var lookup: suspend (String) -> Track? = { track }
    private val store = InboxStore(api, resolveTrack = { lookup(it) }, isOffline = { offline }, hasSession = { session }, myUsername = { me }, notifyReactions = { notify }, clock = { time })

    @Test
    fun changeDropsOnlyThisPeerAndCancelsLateQueueAnswer() = runBlocking<Unit> {
        val question = item("q")
        val other = item("keep").copy(from = InboxItem.From("mira"))
        store.receive(question)
        store.receive(other)
        store.receive(item("r", "reaction"))
        assertEquals("r", store.toast.value?.id)
        val gate = CompletableDeferred<Unit>()
        api.gate = gate
        api.answered = InboxAnswered(question.copy(answer = "next", updatedAt = now), repeated = false)
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            store.answer(question, InboxAnswer.Next) { _, _ -> error("Поздний ответ попал в очередь") }
        }
        assertTrue("q" in store.answering.value)
        store.contactChanged("kostya")
        gate.complete(Unit)
        pending.await()
        store.receive(item("late", "reaction"))
        assertNull(store.toast.value)
        assertTrue(store.answering.value.isEmpty())
        assertEquals(listOf(other), store.items.value)
    }

    @Test
    fun openingChecksExactCardAndSuppressesAnotherOwnersDelayedResult() = runBlocking {
        val question = item("q")
        store.receive(question)
        assertEquals(track, store.resolveCurrent(question))
        for (wrong in listOf(null, track.copy(available = false), track.copy(ref = "sc:2"))) {
            lookup = { wrong }
            assertEquals("missing_track", assertFailsWith<ApiError> { store.resolveCurrent(question) }.code)
        }
        val gate = CompletableDeferred<Unit>()
        lookup = { gate.await(); track }
        val opening = async(start = CoroutineStart.UNDISPATCHED) { store.resolveCurrent(question) }
        store.contactChanged("kostya")
        gate.complete(Unit)
        assertNull(opening.await())
        assertTrue(api.calls.isEmpty())
    }

    @Test
    fun missingSuggestionOnlyHidesItsOwnOverlayAcrossReadAndUntilRetryOrLogout() = runBlocking<Unit> {
        val one = item("one")
        val two = item("two")
        api.inbox = listOf(one, two)
        store.load()
        lookup = { null }
        assertFailsWith<ApiError> { store.resolveCurrent(one) }
        store.markRead(one)
        assertEquals(2, store.waiting().size)
        assertEquals(listOf(two), store.waiting().filterNot { it.target in store.missing.value })
        lookup = { track }
        assertEquals(track, store.resolveCurrent(one))
        assertTrue(store.missing.value.isEmpty())
        lookup = { null }
        assertFailsWith<ApiError> { store.resolveCurrent(two) }
        store.reset()
        assertTrue(store.missing.value.isEmpty())
    }

    @Test
    fun readingKeepsPendingAndDoesNotToastMissingTrack() = runBlocking<Unit> {
        val s = item("s")
        val r = item("r", "reaction").copy(track = null)
        api.inbox = listOf(s, r)
        store.load()
        store.markRead(s)
        assertEquals(listOf(r), store.events("reaction"))
        assertEquals(s.createdAt + 100, store.waiting().single().readAt)
        assertEquals(null, store.waiting().single().answer)
        assertEquals(emptyList(), InboxCore.newReactions(emptyList(), listOf(r.copy(readAt = now))))
    }

    @Test
    fun firstLoadFillsWithoutToastThenNewReactionToasts() = runBlocking<Unit> {
        api.inbox = listOf(item("old", "reaction"))
        store.load()
        assertEquals(listOf("old"), store.items.value.map { it.id })
        assertNull(store.toast.value, "старьё за неделю тостом не показываем")
        api.inbox = listOf(item("new", "reaction", created = now))
        store.load()
        assertEquals("new", store.toast.value?.id)
        store.consumeToast()
        assertNull(store.toast.value)
        assertEquals(listOf("list:0", "list:${now - 1000}"), api.calls)
    }

    @Test
    fun liveEventDoesNotAdvanceThePageCursorPastAMissedEvent() = runBlocking {
        var requests = 0
        val paged = object : InboxApi by api {
            override suspend fun list(since: Long, sinceId: String?): List<InboxItem> {
                requests++
                return when (requests) {
                    1 -> listOf(item("101", updated = 101))
                    else -> {
                        assertEquals(101L, since)
                        assertEquals("101", sinceId)
                        listOf(item("102", updated = 102), item("103", updated = 103))
                    }
                }
            }
        }
        val caughtUp = InboxStore(paged, { false }, { true }, { me }, { track }, { true }, { now })
        caughtUp.load()
        caughtUp.receive(item("103", updated = 103))
        caughtUp.load()
        assertEquals(setOf("101", "102", "103"), caughtUp.items.value.map { it.id }.toSet())
        assertEquals(3, caughtUp.items.value.size)
    }

    @Test
    fun toastRespectsNotifySetting() = runBlocking<Unit> {
        store.load()
        notify = false
        api.inbox = listOf(item("a", "reaction"))
        store.load()
        assertNull(store.toast.value)
        store.receive(item("b", "reaction"))
        assertNull(store.toast.value)
        notify = true
        store.receive(item("c", "reaction"))
        assertEquals("c", store.toast.value?.id)
    }

    @Test
    fun receiveMergesAndToastsOnlyNewReactions() {
        store.receive(item("s"))
        assertNull(store.toast.value)
        store.receive(item("r", "reaction", created = now))
        assertEquals("r", store.toast.value?.id)
        store.consumeToast()
        store.receive(item("r", "reaction", created = now, updated = now + 5))
        assertNull(store.toast.value, "та же реакция второй раз тоста не даёт")
        assertEquals(listOf("r", "s"), store.items.value.map { it.id })
    }

    @Test
    fun loadFailureKeepsItemsAndOfflineOrSignedOutSkipsRequest() = runBlocking<Unit> {
        api.inbox = listOf(item("a"))
        store.load()
        api.failing = ApiError(500, "boom", "x")
        store.load()
        assertEquals(1, store.items.value.size)
        offline = true
        store.load()
        offline = false
        session = false
        store.load()
        assertEquals(2, api.calls.size)
    }

    @Test
    fun otherAccountStartsFromScratch() = runBlocking<Unit> {
        api.inbox = listOf(item("a"))
        store.load()
        store.react("kostya", track, "🔥")
        me = "bob"
        api.inbox = emptyList()
        store.load()
        assertTrue(store.items.value.isEmpty())
        assertTrue(store.sent.value.isEmpty())
        assertEquals("list:0", api.calls.last())
    }

    @Test
    fun resetClearsStateOnSignOut() = runBlocking<Unit> {
        api.inbox = listOf(item("a"))
        store.load()
        store.reset()
        assertTrue(store.items.value.isEmpty())
        assertNull(store.toast.value)
    }

    @Test
    fun waitingAndSuggestedUseClock() {
        store.receive(item("s1", created = now - 10))
        store.receive(item("s0", created = now - 100))
        store.receive(item("done", answer = "queue"))
        store.receive(item("r", "reaction"))
        assertEquals(listOf("s0", "s1"), store.waiting().map { it.id })
        assertEquals(3, store.suggested().size)
        time = now + InboxCore.KEEP_MS
        assertTrue(store.waiting().isEmpty())
    }

    @Test
    fun reactIsRateLimitedPerFriend() = runBlocking<Unit> {
        assertTrue(store.canReact("kostya"))
        store.react("kostya", track, "🔥")
        assertFalse(store.canReact("kostya"))
        assertTrue(store.canReact("mira"))
        store.react("kostya", track, "👀")
        assertEquals(listOf("react:kostya:🔥"), api.calls)
        time += InboxCore.REACT_GAP_MS
        assertTrue(store.canReact("kostya"))
    }

    @Test
    fun actionsOfflineAndSignedOutFailWithTexts() {
        offline = true
        assertEquals(SocialErrors.OFFLINE, assertFailsWith<ApiError> { runBlocking { store.react("kostya", track, "🔥") } }.message)
        assertEquals(SocialErrors.OFFLINE, assertFailsWith<ApiError> { runBlocking { store.suggest("kostya", track) } }.message)
        offline = false
        session = false
        assertEquals(SocialErrors.SIGNED_OUT, assertFailsWith<ApiError> { runBlocking { store.suggest("kostya", track) } }.message)
        assertTrue(api.calls.isEmpty())
        assertTrue(store.canReact("kostya"), "без запроса пауза не начинается")
    }

    @Test
    fun answerSavesToServerThenEnqueues() = runBlocking<Unit> {
        val question = item("i_1")
        store.receive(question)
        api.answered = InboxAnswered(question.copy(answer = "next", updatedAt = now), repeated = false)
        val queued = mutableListOf<Pair<String, Boolean>>()
        store.answer(question, InboxAnswer.Next) { t, next -> queued += t.ref to next }
        assertEquals(listOf("sc:1" to true), queued)
        assertEquals("next", store.items.value.single().answer)
        assertTrue(store.answering.value.isEmpty())
        assertTrue(store.waiting().isEmpty())
    }

    @Test
    fun answerQueueAppendsAndNoDoesNotEnqueue() = runBlocking<Unit> {
        val question = item("i_1")
        store.receive(question)
        api.answered = InboxAnswered(question.copy(answer = "queue", updatedAt = now), repeated = false)
        val queued = mutableListOf<Boolean>()
        store.answer(question, InboxAnswer.Queue) { _, next -> queued += next }
        val declined = item("i_2")
        store.receive(declined)
        lookup = { error("No не обращается к сервису") }
        api.answered = InboxAnswered(declined.copy(answer = "no", updatedAt = now), repeated = false)
        store.answer(declined, InboxAnswer.No) { _, next -> queued += next }
        assertEquals("no", store.items.value.single { it.id == declined.id }.answer)
        assertEquals(listOf(false), queued)
    }

    @Test
    fun unavailableOrChangedTrackDoesNotSendAnAnswerEvenAfterRetry() = runBlocking<Unit> {
        val question = item("i_1")
        store.receive(question)
        val queued = mutableListOf<Track>()
        for (result in listOf(null, track.copy(available = false), track.copy(ref = "sc:2"))) {
            lookup = { result }
            for (action in listOf(InboxAnswer.Next, InboxAnswer.Queue)) {
                val failure = assertFailsWith<ApiError> { store.answer(question, action) { t, _ -> queued += t } }
                assertEquals("missing_track", failure.code)
                assertTrue(store.answering.value.isEmpty())
            }
        }
        assertTrue(api.calls.isEmpty())
        assertTrue(queued.isEmpty())
        assertEquals(listOf(question), store.waiting())
        val fresh = track.copy(title = "Актуальное название")
        lookup = { fresh }
        api.answered = InboxAnswered(question.copy(answer = "queue", updatedAt = now), repeated = false)
        store.answer(question, InboxAnswer.Queue) { t, _ -> queued += t }
        assertEquals(listOf(fresh), queued)
    }

    @Test
    fun lateLookupAfterAccountChangeOrAnswerOnAnotherDeviceNeverPosts() = runBlocking<Unit> {
        val question = item("i_1")
        store.receive(question)
        val pause = CompletableDeferred<Unit>()
        lookup = { pause.await(); track }
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            store.answer(question, InboxAnswer.Next) { _, _ -> error("старый запрос") }
        }
        store.answer(question, InboxAnswer.Next) { _, _ -> error("дубль") }
        me = "другой вход"
        store.receive(question)
        pause.complete(Unit)
        first.await()
        lookup = {
            store.receive(question.copy(answer = "no", updatedAt = now))
            track
        }
        store.answer(question, InboxAnswer.Queue) { _, _ -> error("уже отклонено") }
        assertTrue(api.calls.isEmpty())
        assertTrue(store.answering.value.isEmpty())
    }

    @Test
    fun newOfflineStatePreventsPostingOrEnqueueing() = runBlocking<Unit> {
        val question = item("i_1")
        store.receive(question)
        lookup = { offline = true; track }
        assertFailsWith<ApiError> { store.answer(question, InboxAnswer.Next) { _, _ -> error("офлайн") } }
        assertTrue(api.calls.isEmpty())
        offline = false
        lookup = { track }
        val pause = CompletableDeferred<Unit>()
        api.gate = pause
        api.answered = InboxAnswered(question.copy(answer = "next", updatedAt = now), repeated = false)
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            store.answer(question, InboxAnswer.Next) { _, _ -> error("уже офлайн") }
        }
        offline = true
        pause.complete(Unit)
        first.await()
        assertTrue(store.answering.value.isEmpty())
        assertEquals("next", store.items.value.single().answer)
    }

    @Test
    fun repeatedAnswerDoesNotEnqueueAgain() = runBlocking<Unit> {
        val question = item("i_1")
        store.receive(question)
        api.answered = InboxAnswered(question.copy(answer = "next", updatedAt = now), repeated = true)
        var count = 0
        store.answer(question, InboxAnswer.Next) { _, _ -> count++ }
        assertEquals(0, count)
        assertEquals("next", store.items.value.single().answer)
    }

    @Test
    fun alreadyAnsweredElsewhereReloadsWithoutEnqueue() = runBlocking<Unit> {
        val question = item("i_1")
        store.receive(question)
        api.failing = ApiError(409, "answered", "Уже отвечено")
        api.inbox = listOf(question.copy(answer = "queue", updatedAt = now))
        // `load()` после 409 не должен упасть на том же сбое: подмена ответа списком
        val loading = object : InboxApi by api {
            override suspend fun list(since: Long, sinceId: String?): List<InboxItem> = api.inbox
        }
        val withReload = InboxStore(loading, { offline }, { session }, { me }, { track }, clock = { time })
        withReload.receive(question)
        var count = 0
        withReload.answer(question, InboxAnswer.Queue) { _, _ -> count++ }
        assertEquals(0, count)
        assertEquals("queue", withReload.items.value.single().answer)
        assertTrue(withReload.answering.value.isEmpty())
    }

    @Test
    fun otherServerErrorIsThrownAndReleasesLock() {
        val question = item("i_1")
        store.receive(question)
        api.failing = ApiError(404, "not_found", "Нет такого")
        assertEquals("not_found", assertFailsWith<ApiError> { runBlocking { store.answer(question, InboxAnswer.Next) { _, _ -> } } }.code)
        assertTrue(store.answering.value.isEmpty())
    }

    @Test
    fun secondTapWhileAnsweringIsIgnored() = runBlocking<Unit> {
        val question = item("i_1")
        store.receive(question)
        api.answered = InboxAnswered(question.copy(answer = "next", updatedAt = now), repeated = false)
        val gate = CompletableDeferred<Unit>()
        api.gate = gate
        var count = 0
        val first = async(start = CoroutineStart.UNDISPATCHED) { store.answer(question, InboxAnswer.Next) { _, _ -> count++ } }
        assertEquals(setOf("i_1"), store.answering.value)
        store.answer(question, InboxAnswer.Next) { _, _ -> count++ }
        assertEquals(1, api.calls.count { it.startsWith("answer") })
        gate.complete(Unit)
        first.await()
        assertEquals(1, count)
    }

    @Test
    fun answeredOrTracklessItemIsIgnored() = runBlocking<Unit> {
        store.answer(item("a", answer = "next"), InboxAnswer.Next) { _, _ -> }
        store.answer(item("b").copy(track = null), InboxAnswer.Next) { _, _ -> }
        assertTrue(api.calls.isEmpty())
    }
}

/** Настоящие запросы входящих: путь, метод, тело (docs/API.md «Реакции и предложения»). */
class ApiInboxTest {
    private lateinit var server: MockWebServer

    @Before
    fun start() {
        OfflineFlag.set(false)
        server = MockWebServer().apply { start() }
    }

    @After
    fun stop() {
        server.close()
    }

    private fun api(): ApiInbox {
        val vault = SessionVault(InMemorySecretStore())
        vault.save("tok", """{"login":"ann","number":1}""")
        return ApiInbox(ApiClient(vault, baseUrl = { server.url("/api").toString() }, onSessionEnded = {}))
    }

    private fun json(code: Int, body: String) = MockResponse.Builder().code(code).body(body).build()

    private val track = Track("sc:1", "Трек", "Артист", durationMs = 0, coverUrl = null)
    private val itemJson = """{"id":"i_1","kind":"suggestion","from":{"username":"k","display_name":"К"},""" +
        """"track":{"ref":"sc:1","title":"Трек","artist":"Артист","cover_url":null,"duration_ms":null},""" +
        """"emoji":null,"answer":"next","created_at":1,"updated_at":2"""

    @Test
    fun listSendsCursor() = runBlocking<Unit> {
        server.enqueue(json(200, """{"items":[$itemJson}],"now":5}"""))
        val items = api().list(42)
        assertEquals("i_1", items.single().id)
        val request = server.takeRequest()
        assertEquals("/api/inbox", request.url.encodedPath)
        assertEquals("42", request.url.queryParameter("since"))
        assertEquals("Bearer tok", request.headers["Authorization"])
    }

    @Test
    fun reactBodyCarriesRefEmojiAndCardWithoutNulls() = runBlocking<Unit> {
        server.enqueue(json(201, "{}"))
        api().react("kostya", track, "🔥")
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/reactions", request.url.encodedPath)
        val body = request.body!!.utf8()
        assertTrue(body.contains("\"to\":\"kostya\"") && body.contains("\"ref\":\"sc:1\"") && body.contains("\"emoji\":\"🔥\""), body)
        assertTrue(body.contains("\"track\":{\"ref\":\"sc:1\",\"title\":\"Трек\",\"artist\":\"Артист\"}") || !body.contains("null"), body)
    }

    @Test
    fun suggestBodyCardHasKindTrack() = runBlocking<Unit> {
        server.enqueue(json(201, "{}"))
        api().suggest("kostya", track)
        val request = server.takeRequest()
        assertEquals("/api/suggestions", request.url.encodedPath)
        val body = request.body!!.utf8()
        assertTrue(body.contains("\"kind\":\"track\"") && body.contains("\"to\":\"kostya\""), body)
    }

    @Test
    fun answerReadsRepeatFlagAndPostsAction() = runBlocking<Unit> {
        server.enqueue(json(200, """$itemJson,"repeat":true}"""))
        val result = api().answer("i_1", InboxAnswer.Queue)
        assertTrue(result.repeated)
        assertEquals("next", result.item.answer)
        val request = server.takeRequest()
        assertEquals("/api/suggestions/i_1/answer", request.url.encodedPath)
        assertTrue(request.body!!.utf8().contains("\"action\":\"queue\""))
        server.enqueue(json(200, "$itemJson}"))
        assertFalse(api().answer("i_1", InboxAnswer.No).repeated)
    }

    @Test
    fun answerConflictSurfacesAsApiErrorWithServerCode() {
        server.enqueue(json(409, """{"error":{"code":"answered","message":"Уже"}}"""))
        assertEquals("answered", assertFailsWith<ApiError> { runBlocking { api().answer("i_1", InboxAnswer.No) } }.code)
    }
}
