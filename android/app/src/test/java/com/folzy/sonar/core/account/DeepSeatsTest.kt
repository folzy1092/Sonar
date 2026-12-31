package com.folzy.sonar.core.account

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.storage.InMemorySecretStore
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Места в Sonar Deep: разбор ответа сервера, правила (`DeepSeatsTests.swift` на iPhone) и состояние `DeepSeatsStore`. */
class DeepSeatsTest {
    private fun parse(json: String) = SonarJson.decodeFromString(DeepSubscriptionState.serializer(), json)

    private val own = """
        {"deep":true,"plan":"pod","ends_at":1800000000000,"via":"own",
         "seats":{"total":3,"members":[{"username":"a","display_name":"A","active":true},{"username":"b","active":false}],
                  "candidates":[{"username":"c","display_name":"Си","avatar_url":"https://x/y.png"}]}}
    """.trimIndent()

    @Test
    fun planScheduleSeparatesCurrentEchoAndRemainingPingWithoutGuessingLegacyEnd() {
        val state = parse("""{"deep":true,"plan":"echo","via":"own","ends_at":1803628800000,"plan_ends_at":1802592000000,"subscription_ends_at":1803628800000,"next_plan":"ping","next_plan_starts_at":1802592000000}""")
        val timeline = DeepSeatsCore.timeline(state)
        assertEquals(1_802_592_000_000L, timeline.planEndsAt)
        assertEquals(1_803_628_800_000L, timeline.totalEndsAt)
        assertEquals("ping", timeline.nextPlan)
        assertEquals(timeline.planEndsAt, timeline.nextStartsAt)
        val legacy = parse("""{"deep":true,"plan":"echo","ends_at":1803628800000}""")
        assertNull(DeepSeatsCore.timeline(legacy).planEndsAt)
        assertEquals(timeline.totalEndsAt, DeepSeatsCore.timeline(legacy).totalEndsAt)
        assertNull(DeepSeatsCore.timeline(legacy).nextPlan)
        val seat = state.copy(via = "seat", subscriptionEndsAt = timeline.planEndsAt)
        assertNull(DeepSeatsCore.timeline(seat).nextPlan)
        assertEquals(DeepSeatsCore.timeline(seat).planEndsAt, DeepSeatsCore.timeline(seat).totalEndsAt)
        val hostile = state.copy(via = "seat")
        assertNull(DeepSeatsCore.timeline(hostile).nextPlan)
        assertEquals(DeepSeatsCore.timeline(hostile).planEndsAt, DeepSeatsCore.timeline(hostile).totalEndsAt)
        assertNull(DeepSeatsCore.timeline(legacy.copy(via = "seat")).totalEndsAt)
        assertNull(DeepSeatsCore.timeline(state.copy(via = null)).nextPlan)
        val malformed = state.copy(planEndsAt = 1_804_000_000_000L)
        assertNull(DeepSeatsCore.timeline(malformed).planEndsAt)
        assertNull(DeepSeatsCore.timeline(malformed).nextPlan)
    }

    @Test
    fun parsesOwnSubscriptionWithMembersAndCandidates() {
        val state = parse(own)
        assertTrue(state.deep && !state.isSeat)
        assertEquals("pod", state.plan)
        assertEquals(1_800_000_000_000L, state.endsAt)
        val seats = assertNotNull(state.seats)
        assertEquals(3, seats.total)
        assertEquals(1, seats.free)
        assertEquals(listOf("a", "b"), seats.members.map { it.username })
        assertEquals(listOf(true, false), seats.members.map { it.active })
        assertEquals("", seats.members[1].displayName)
        assertEquals(listOf("c"), DeepSeatsCore.candidates(seats).map { it.username })
    }

    @Test
    fun parsesSeatInSomeoneElsesSubscription() {
        val state = parse("""{"deep":true,"plan":"echo","ends_at":5,"via":"seat","owner":{"username":"boss","display_name":"B"}}""")
        assertTrue(state.isSeat)
        assertEquals("boss", state.owner?.username)
        assertNull(state.seats)
    }

    @Test
    fun missingCandidatesFieldMeansNoCandidates() {
        val state = parse("""{"deep":true,"via":"own","seats":{"total":2,"members":[]}}""")
        assertTrue(DeepSeatsCore.candidates(state.seats).isEmpty())
        assertTrue(DeepSeatsCore.candidates(null).isEmpty())
    }

    @Test
    fun noDeepIsParsedToo() {
        val state = parse("""{"deep":false}""")
        assertFalse(state.deep)
        assertFalse(state.isSeat)
    }

    @Test
    fun emptyNoteDependsOnFriendsCount() {
        assertEquals(DeepSeatsCore.Empty.Unknown, DeepSeatsCore.emptyNote(null))
        assertEquals(DeepSeatsCore.Empty.NoFriends, DeepSeatsCore.emptyNote(0))
        assertEquals(DeepSeatsCore.Empty.AllDeep, DeepSeatsCore.emptyNote(3))
    }

    @Test
    fun nickIsCleanedAndValidated() {
        assertEquals("folzy", DeepSeatsCore.cleanNick("  @Folzy "))
        assertTrue(DeepSeatsCore.validNick("@a_b.c9"))
        assertFalse(DeepSeatsCore.validNick("a/../b"))
        assertFalse(DeepSeatsCore.validNick(""))
        assertFalse(DeepSeatsCore.validNick("ник"))
    }

    // --- Store

    private class FakeApi(var state: DeepSubscriptionState, var failure: ApiError? = null) : DeepSeatsApi {
        val calls = mutableListOf<String>()

        /** Пока задан и не завершён — действие стоит на запросе (для проверки «занято»). */
        var gate: CompletableDeferred<Unit>? = null

        private suspend fun next(call: String): DeepSubscriptionState {
            calls += call
            gate?.await()
            failure?.let { throw it }
            return state
        }

        override suspend fun state() = next("state")

        override suspend fun give(username: String) = next("give:$username")

        override suspend fun take(username: String) = next("take:$username")
    }

    private class Env(val api: FakeApi, var offline: Boolean = false, var session: Boolean = true, var me: String? = "me") {
        var refreshed = 0
        var refreshFails = false
        var currentOwner = true
        val store = DeepSeatsStore(
            api,
            isOffline = { offline },
            hasSession = { session },
            myUsername = { me },
            isCurrentOwner = { currentOwner },
            refreshMe = {
                refreshed++
                if (refreshFails) throw ApiError(0, "network", "x")
            },
        )
    }

    private fun env(state: String = own) = Env(FakeApi(parse(state)))

    @Test
    fun loadFillsInfo() = runBlocking<Unit> {
        val env = env()
        env.store.load()
        assertEquals("pod", env.store.info.value?.plan)
    }

    @Test
    fun loadIsSilentOfflineOrSignedOut() = runBlocking<Unit> {
        val env = env()
        env.store.load()
        env.offline = true
        env.store.load()
        assertNull(env.store.info.value)
        env.offline = false
        env.session = false
        env.store.load()
        assertNull(env.store.info.value)
        assertEquals(listOf("state"), env.api.calls)
    }

    @Test
    fun staleOwnerReplyCannotPublishScheduleOrRefreshNewAccount() = runBlocking<Unit> {
        val env = env()
        val loadGate = CompletableDeferred<Unit>()
        env.api.gate = loadGate
        val oldLoad = async(start = CoroutineStart.UNDISPATCHED) { env.store.load() }
        env.currentOwner = false
        loadGate.complete(Unit)
        oldLoad.await()
        assertNull(env.store.info.value)
        env.currentOwner = true
        val actionGate = CompletableDeferred<Unit>()
        env.api.gate = actionGate
        val oldAction = async(start = CoroutineStart.UNDISPATCHED) { env.store.give("c") }
        env.currentOwner = false
        actionGate.complete(Unit)
        assertFalse(oldAction.await())
        assertNull(env.store.info.value)
        assertEquals(0, env.refreshed)
    }

    @Test
    fun loadFailureHidesTheCard() = runBlocking<Unit> {
        val env = env()
        env.store.load()
        env.api.failure = ApiError(500, "server", "Ошибка сервера")
        env.store.load()
        assertNull(env.store.info.value)
    }

    @Test
    fun giveAndTakeUpdateStateAndRefreshAccount() = runBlocking<Unit> {
        val env = env()
        assertTrue(env.store.give("c"))
        assertTrue(env.store.take("a"))
        assertEquals(listOf("give:c", "take:a"), env.api.calls)
        assertEquals(2, env.refreshed)
        assertNotNull(env.store.info.value)
        assertFalse(env.store.busy.value)
    }

    @Test
    fun leaveTakesMyOwnSeat() = runBlocking<Unit> {
        val env = env()
        assertTrue(env.store.leave())
        assertEquals(listOf("take:me"), env.api.calls)
    }

    @Test
    fun actionReportsDoneAndSkippedWhileAnotherIsRunning() = runBlocking<Unit> {
        val env = env()
        val gate = CompletableDeferred<Unit>()
        env.api.gate = gate
        val first = async(start = CoroutineStart.UNDISPATCHED) { env.store.give("c") }
        assertTrue(env.store.busy.value)
        assertFalse(env.store.take("a"), "второе действие при занятом хранилище пропускается")
        assertFalse(env.store.leave())
        assertEquals(listOf("give:c"), env.api.calls)
        gate.complete(Unit)
        assertTrue(first.await())
        assertFalse(env.store.busy.value)
        assertEquals(1, env.refreshed)
    }

    @Test
    fun leaveWithoutNameSaysSignIn() {
        val env = env()
        env.me = null
        val error = assertFailsWith<ApiError> { runBlocking { env.store.leave() } }
        assertEquals(DeepSeatsStore.SIGNED_OUT, error.message)
        assertTrue(env.api.calls.isEmpty())
    }

    @Test
    fun actionsOfflineAndSignedOutFailWithText() {
        val env = env()
        env.offline = true
        assertEquals(DeepSeatsStore.OFFLINE, assertFailsWith<ApiError> { runBlocking { env.store.give("c") } }.message)
        env.offline = false
        env.session = false
        assertEquals(DeepSeatsStore.SIGNED_OUT, assertFailsWith<ApiError> { runBlocking { env.store.give("c") } }.message)
        assertTrue(env.api.calls.isEmpty())
        assertFalse(env.store.busy.value)
    }

    @Test
    fun serverErrorPassesThroughAndBusyIsReleased() {
        val env = env()
        env.api.failure = ApiError(403, "not_friends", "Место можно отдать только другу")
        val error = assertFailsWith<ApiError> { runBlocking { env.store.give("stranger") } }
        assertEquals("Место можно отдать только другу", error.message)
        assertFalse(env.store.busy.value)
        assertEquals(0, env.refreshed)
    }

    @Test
    fun refreshFailureDoesNotFailTheAction() = runBlocking<Unit> {
        val env = env()
        env.refreshFails = true
        env.store.give("c")
        assertEquals(1, env.refreshed)
        assertNotNull(env.store.info.value)
    }
}

/** Настоящие запросы мест: путь, метод и тело (docs/API.md «Оплата и Sonar Deep»). */
class ApiDeepSeatsTest {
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

    private fun api(expectedSession: (() -> String?)? = null): ApiDeepSeats {
        val vault = SessionVault(InMemorySecretStore())
        vault.save("tok", """{"login":"ann","number":1}""")
        return ApiDeepSeats(ApiClient(vault, baseUrl = { server.url("/api").toString() }, onSessionEnded = {}), expectedSession)
    }

    private fun ok() = MockResponse.Builder().code(200).body("""{"deep":true,"via":"own","seats":{"total":2,"members":[]}}""").build()

    @Test
    fun wrongOrMissingOwnerSessionDoesNotSendRequest() {
        assertFailsWith<CancellationException> { runBlocking { api { "old-session" }.state() } }
        assertFailsWith<ApiError> { runBlocking { api { null }.give("friend") } }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun stateIsGetMeSubscription() = runBlocking<Unit> {
        server.enqueue(ok())
        assertTrue(api().state().deep)
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/me/subscription", request.url.encodedPath)
        assertEquals("Bearer tok", request.headers["Authorization"])
    }

    @Test
    fun giveIsPostWithCleanedNickInBody() = runBlocking<Unit> {
        server.enqueue(ok())
        api().give(" @Friend ")
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/me/subscription/seats", request.url.encodedPath)
        assertTrue(request.body!!.utf8().contains("\"username\":\"friend\""))
    }

    @Test
    fun takeIsDeleteWithNickInPath() = runBlocking<Unit> {
        server.enqueue(ok())
        api().take("@Friend")
        val request = server.takeRequest()
        assertEquals("DELETE", request.method)
        assertEquals("/api/me/subscription/seats/friend", request.url.encodedPath)
    }

    @Test
    fun takeWithBadNickIsRejectedBeforeAnyRequest() {
        assertFailsWith<ApiError> { runBlocking { api().take("../x") } }
        assertEquals(0, server.requestCount)
    }
}
