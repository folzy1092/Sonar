package com.folzy.sonar.core.social

import com.folzy.sonar.core.account.AccountValidation
import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonPrimitive

// Друзья на Android (A9, API.md «Друзья») — порт `ios/Sonar/Core/Account/Friends.swift`, зеркало ПК
// `windows/src/lib/friends-core.ts` + `friends.svelte.ts`. **Правила [FriendsCore] — кнопка отношения, позиция трека
// друга, разбор ника — менять в обоих местах (ПК, iPhone, Android)**, тесты — `FriendsTest.kt` /
// `friends-core.test.ts` / `FriendsTests.swift`. Запросы — только через `ApiClient` (см. [ApiFriends]); без входа или в
// офлайне состояние тихо пусто, действия честно бросают [ApiError] (`SocialErrors`).

/** Действие кнопки отношения в профиле. */
enum class RelationAction { Send, Cancel, Accept, Remove, Unblock }

/** [label] — ключ перевода (тот же, что на ПК и iPhone), на экран — `t(label)`. */
data class RelationButton(val label: String, val action: RelationAction?, val primary: Boolean)

object FriendsCore {
    /** Как ПК `relationButton`: что показать вместо «добавить в друзья»; себе кнопки нет. */
    fun button(relation: FriendRelation?): RelationButton? {
        relation ?: return null
        return when (relation.relation) {
            FriendRelation.Kind.Me -> null
            FriendRelation.Kind.None ->
                if (relation.canRequest == false) {
                    RelationButton("Не принимает заявки", null, false)
                } else {
                    RelationButton("Добавить в друзья", RelationAction.Send, true)
                }
            FriendRelation.Kind.PendingOut -> RelationButton("Запрос отправлен", RelationAction.Cancel, false)
            FriendRelation.Kind.PendingIn -> RelationButton("Принять заявку", RelationAction.Accept, true)
            FriendRelation.Kind.Friend -> RelationButton("В друзьях", RelationAction.Remove, false)
            FriendRelation.Kind.Blocked -> RelationButton("Разблокировать", RelationAction.Unblock, false)
        }
    }

    /** Как ПК `livePosition`: снимок на `updatedAt` по часам сервера + прошедшее; не дальше длины трека. */
    fun livePosition(track: FriendNowTrack, serverNow: Long, elapsedMs: Long = 0): Long {
        val at = track.positionMs + maxOf(0L, serverNow - track.updatedAt) + maxOf(0L, elapsedMs)
        val duration = track.durationMs
        return if (duration != null && duration > 0) minOf(at, duration.toLong()) else at
    }

    /** Ник из ввода: без пробелов и «@», в нижнем регистре. */
    fun cleanNick(raw: String): String = raw.trim().removePrefix("@").lowercase(Locale.ROOT)

    private val nickPattern = Regex("[a-z0-9_.]{3,32}")

    /** Ник по правилам логина сервера (`[a-z0-9_.]{3,32}`); чужое из ссылки `sonar://user/…` в запросы не пускаем. */
    fun validNick(raw: String): Boolean = nickPattern.matches(cleanNick(raw))
}

/**
 * Состояние друзей и запросы (iPhone `FriendsStore`). Без входа или в офлайне — тихо пусто; действия бросают [ApiError]
 * с ключом перевода в `message` (на экран — `text()`). Очистка при выходе — [reset].
 */
class FriendsStore(
    private val api: FriendsApi,
    private val isOffline: () -> Boolean,
    private val hasSession: () -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ownerGeneration: () -> Long = { 0L },
) {
    /** Часы сервера из ответа `/friends/now` и наши часы в тот момент — для досчёта позиции трека друга. */
    data class NowClock(val serverNow: Long = 0, val receivedAt: Long = 0)

    private val listFlow = MutableStateFlow<List<FriendMember>?>(null)
    private val incomingFlow = MutableStateFlow<List<FriendRequest>>(emptyList())
    private val outgoingFlow = MutableStateFlow<List<FriendRequest>>(emptyList())
    private val nowFlow = MutableStateFlow<List<FriendNow>>(emptyList())
    private val clockFlow = MutableStateFlow(NowClock())
    private val listFailedFlow = MutableStateFlow(false)
    private val seq = AtomicInteger()

    /** Друзья; `null` — ещё не грузили (или вышли). */
    val list: StateFlow<List<FriendMember>?> = listFlow.asStateFlow()

    /** Последнее чтение списка друзей не удалось (сервер или сеть); прежний [list] при этом не тронут. */
    val listFailed: StateFlow<Boolean> = listFailedFlow.asStateFlow()
    val incoming: StateFlow<List<FriendRequest>> = incomingFlow.asStateFlow()
    val outgoing: StateFlow<List<FriendRequest>> = outgoingFlow.asStateFlow()

    /** «Сейчас слушают друзья»: играющие первыми (порядок сервера). */
    val now: StateFlow<List<FriendNow>> = nowFlow.asStateFlow()
    val nowClock: StateFlow<NowClock> = clockFlow.asStateFlow()

    /** Есть вход и не офлайн: запросы вообще возможны. */
    val available: Boolean get() = !isOffline() && hasSession()

    /** Позиция трека друга сейчас (ПК `livePosition`): часы сервера из ответа + сколько прошло у нас с него. */
    fun position(track: FriendNowTrack, nowMs: Long = clock()): Long {
        val c = clockFlow.value
        return FriendsCore.livePosition(track, c.serverNow, maxOf(0L, nowMs - c.receivedAt))
    }

    /** Офлайн или выход: старые друзья и их треки не висят на экране. */
    fun reset() {
        // ответ, который был в пути при выходе, прежних друзей не вернёт
        seq.incrementAndGet()
        listFlow.value = null
        listFailedFlow.value = false
        incomingFlow.value = emptyList()
        outgoingFlow.value = emptyList()
        nowFlow.value = emptyList()
        clockFlow.value = NowClock()
    }

    /** Друзья и заявки; сбой одного из запросов оставляет прежнее значение. */
    suspend fun refresh() {
        if (!available) return
        val n = seq.get()
        readList(n)
        quiet { api.requests() }?.let {
            if (n != seq.get()) return
            incomingFlow.value = it.incoming
            outgoingFlow.value = it.outgoing
        }
    }

    /** Комнате нужен только список: итог загрузки не зависит от отдельного запроса заявок. */
    suspend fun refreshList() {
        if (available) readList(seq.get())
    }

    private suspend fun readList(n: Int) {
        val friends = quiet { api.friends() }
        if (n != seq.get()) return
        if (friends != null) listFlow.value = friends
        listFailedFlow.value = friends == null
    }

    suspend fun loadNow() {
        if (!available) {
            reset()
            return
        }
        val n = seq.get()
        val body = quiet { api.now() } ?: return
        if (n != seq.get()) return
        nowFlow.value = body.friends
        clockFlow.value = NowClock(serverNow = body.now, receivedAt = clock())
    }

    /** Найденные по нику; `null` — сервер или сеть не ответили (экран скажет об этом, а не «никого нет»). */
    suspend fun search(query: String): List<FriendMember>? = if (available) quiet { api.search(query) } else emptyList()

    /** Отношение к человеку; без входа — ошибка, а не тихое «нет». */
    suspend fun relation(username: String): FriendRelation {
        if (!hasSession()) throw SocialErrors.signedOut()
        return api.relation(username)
    }

    /** Проекция строится на сервере, без подстановки данных владельца или другого режима. */
    suspend fun preview(viewer: ProfileViewer, username: String): FriendProfile? = current {
        val profile = api.preview(viewer)
        if (viewer == ProfileViewer.Blocked) {
            if (profile != null) throw ApiError.badResponse
        } else if (profile == null || !profile.username.equals(username, ignoreCase = true)) throw ApiError.badResponse
        profile
    }

    suspend fun previewLikes(viewer: ProfileViewer, after: Int): FriendLikesPage = current {
        api.previewLikes(viewer, after)
    }

    private suspend fun <T> current(request: suspend () -> T): T {
        requireClient()
        val generation = ownerGeneration()
        val revision = seq.get()
        val result = request()
        if (generation != ownerGeneration() || revision != seq.get() || !available) throw CancellationException()
        return result
    }

    /** Шапка публичного профиля глазами меня; `null` — нет входа, офлайн или сервер не ответил. */
    suspend fun profile(username: String): FriendProfile? = if (available) quiet { api.profile(username) } else null

    /** Любимые профиля страницами: [after] — сколько уже показано. */
    suspend fun likes(username: String, after: Int): FriendLikesPage {
        if (!hasSession()) throw SocialErrors.signedOut()
        return api.likes(username, after)
    }

    /** «Схожесть» (только друзьям); `null` — сравнивать не с чем, не друг или нет сети. */
    suspend fun taste(username: String): ServerTaste? = if (available) quiet { api.taste(username) } else null

    suspend fun send(username: String) = act { api.send(username) }

    suspend fun accept(requestId: String) = act { api.accept(requestId) }

    suspend fun decline(requestId: String) = act { api.decline(requestId) }

    suspend fun remove(username: String) = act { api.remove(username) }

    suspend fun block(username: String) = act { api.block(username) }

    /** Разблокировать: списки не перечитываем (заблокированных в них нет). */
    suspend fun unblock(username: String) {
        requireClient()
        api.unblock(username)
    }

    /** Действие и перечитать списки. */
    private suspend fun act(action: suspend () -> Unit) {
        requireClient()
        action()
        refresh()
    }

    /** Без входа или в офлайне — честная ошибка, а не тихий «успех». */
    private fun requireClient() {
        if (isOffline()) throw SocialErrors.offline()
        if (!hasSession()) throw SocialErrors.signedOut()
    }

    /** Запрос без шума: ошибка сервера и сети — `null` (экран остаётся с прежним), отмена корутины пробрасывается. */
    private suspend fun <T> quiet(block: suspend () -> T): T? = try {
        block()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: ApiError) {
        null
    }
}

/**
 * Совместные плейлисты (API.md «Совместные плейлисты», iPhone `CollabClient`, ПК `lib/collab.ts`): позвать друга, выйти —
 * запросом; состав и треки приезжают синком, поэтому до и после — [syncNow] (только что созданный плейлист должен быть на
 * сервере, иначе «Такого плейлиста нет»). Без входа — тихо ничего, как на iPhone.
 */
class CollabClient(
    private val client: ApiClient,
    private val hasSession: () -> Boolean,
    private val syncNow: suspend () -> Unit,
) {
    suspend fun invite(playlistId: String, username: String) {
        if (!hasSession()) return
        val id = SocialErrors.pathId(playlistId)
        syncNow()
        client.call("POST", "playlists/$id/collaborators", ApiClient.obj("username" to JsonPrimitive(username)))
        syncNow()
    }

    suspend fun leave(playlistId: String, username: String) {
        if (!hasSession()) return
        if (!FriendsCore.validNick(username)) throw ApiError(400, "invalid", AccountValidation.LOGIN_CHARS_PROBLEM)
        val id = SocialErrors.pathId(playlistId)
        client.call("DELETE", "playlists/$id/collaborators/${FriendsCore.cleanNick(username)}")
        syncNow()
    }
}
