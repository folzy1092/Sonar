package com.folzy.sonar.core.community

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.community.CommunityJson.long
import com.folzy.sonar.core.community.CommunityJson.objects
import com.folzy.sonar.core.community.CommunityJson.str
import com.folzy.sonar.core.dm.DMAttachment
import com.folzy.sonar.core.dm.DMMessage
import com.folzy.sonar.core.dm.DMWire
import com.folzy.sonar.core.i18n.t
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Групповые чаты с сервера (COMMUNITY Э6) — порт iPhone `GroupsStore` и ПК `lib/groups/groups-live.svelte.ts`: список,
 * лента открытого чата, отправка с клиентским id, удаление своего, прочтение. Сообщения — в виде ЛС ([GroupsCore]), лента та же.
 *
 * **Живые события.** Сокет `WS /api/live` держит `core/dm/DMLive`; групповые кадры он отдаёт в `DMLiveHooks`:
 * - `onGroupEvent(event)` (`group.message` · `group.edit` · `group.delete`, весь кадр `{type, message}`) → [receive];
 * - `onPollWithoutSocket()` (сокета нет — опрос раз в шаг) → [pollOpenChat] (перечитать ленту открытого чата).
 * Открытый групповой чат экран отмечает через [setOpenChat] (ноль — закрыт).
 *
 * Без входа и в офлайне сеть не трогается ([available] = `false`), но список поднимается из кэша ([GroupsCache]) с пометкой
 * [stale]. Состояние привязано к аккаунту: другой пользователь — чистый лист, [reset] при выходе стирает и кэш на диске.
 *
 * Эндпоинты (docs/API.md «Групповые чаты»): `GET groups`, `GET groups/{chat}/messages`, `POST groups/{chat}/messages`,
 * `DELETE groups/{chat}/messages/{id}`, `POST groups/{chat}/read`.
 */
class GroupsStore(
    private val api: ApiClient,
    private val cache: GroupsCache,
    private val isOffline: () -> Boolean,
    private val hasSession: () -> Boolean,
    /** Ник вошедшего (`""` — никого). */
    private val myUsername: () -> String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { DMWire.clientId() },
) {
    private val lock = Any()
    private val stateFlow = MutableStateFlow<GroupsState?>(null)
    private val messagesFlow = MutableStateFlow<List<DMMessage>>(emptyList())
    private val authorsFlow = MutableStateFlow<Map<String, ListenerUser>>(emptyMap())
    private val errorFlow = MutableStateFlow<String?>(null)
    private val staleFlow = MutableStateFlow(false)
    private val openChatFlow = MutableStateFlow<GroupId?>(null)
    private val seq = AtomicInteger()

    /** Файл кэша: проверка «ещё тот аккаунт» и запись — одним куском, чтобы [reset] не влез между ними. */
    private val cacheLock = Any()
    private var owner = ""
    private var accountEpoch = 0L

    /** Чаты, мут; `null` — список ещё не приходил. */
    val state: StateFlow<GroupsState?> = stateFlow.asStateFlow()

    /** Все сообщения всех открытых чатов в виде ЛС (тред `g:<чат>`) — ленту строит `GroupsCore`/`DMCore.timeline`. */
    val messages: StateFlow<List<DMMessage>> = messagesFlow.asStateFlow()

    /** Ник → автор (подпись и аватар в ленте и в списке). */
    val authors: StateFlow<Map<String, ListenerUser>> = authorsFlow.asStateFlow()

    /** Последняя ошибка отправки или удаления (текст уже на языке интерфейса) — экран показывает и зовёт [clearError]. */
    val lastError: StateFlow<String?> = errorFlow.asStateFlow()

    /** Последний запрос списка упал без ответа: чаты показаны из кэша или как были («нет связи»). Удачный ответ снимает пометку. */
    val stale: StateFlow<Boolean> = staleFlow.asStateFlow()

    /** Открытый групповой чат: без сокета его ленту перечитывает [pollOpenChat]. */
    val openChat: StateFlow<GroupId?> = openChatFlow.asStateFlow()

    val me: String get() = myUsername()

    val chats: List<GroupChat> get() = stateFlow.value?.chats.orEmpty()

    /** Можно ли ходить на сервер: вошли и не офлайн. */
    val available: Boolean get() = !isOffline() && hasSession()

    fun setOpenChat(chat: GroupId?) {
        openChatFlow.value = chat
    }

    /** Экран чата ушёл: сбросить «открытый чат», только если открыт именно [chat] (переход чат → чат не затирает новый). */
    fun clearOpenChat(chat: GroupId) {
        openChatFlow.compareAndSet(chat, null)
    }

    fun clearError() {
        errorFlow.value = null
    }

    /** Выход из аккаунта: чаты, ленты, авторы и файл кэша прошлого пользователя уходят. */
    fun reset() {
        // ответ и запись кэша, начатые до выхода, не должны вернуть чаты прошлого аккаунта
        seq.incrementAndGet()
        synchronized(lock) { clearLocked("") }
        openChatFlow.value = null
        synchronized(cacheLock) { cache.clear() }
    }

    private fun resetIfOtherAccount() {
        val name = me
        synchronized(lock) {
            if (owner != name) clearLocked(name)
        }
    }

    private fun clearLocked(newOwner: String) {
        accountEpoch++
        errorFlow.value = null
        owner = newOwner
        stateFlow.value = null
        messagesFlow.value = emptyList()
        authorsFlow.value = emptyMap()
        staleFlow.value = false
    }

    private fun remember(author: ListenerUser?) {
        if (author == null) return
        authorsFlow.update { if (it[author.username]?.displayName == author.displayName) it else it + (author.username to author) }
    }

    private fun upsert(message: DMMessage) {
        messagesFlow.update { DMWire.upsert(it, message) }
    }

    /** Подпись автора; удалённый аккаунт (сервер прислал `username: null`, у нас `""`) — без пустой строки над пузырём. */
    fun name(username: String): String =
        if (username.isEmpty()) t("Удалённый аккаунт") else authorsFlow.value[username]?.displayName ?: username

    /** Чат есть в списке с сервера (Deep кончился — «Deep» пропадает). Список ещё не пришёл — считаем, что есть. */
    fun hasChat(chat: GroupId): Boolean = stateFlow.value == null || chats.any { it.id == chat }

    /**
     * Список чатов с сервера. Не ответил — остаётся то, что показано, а при пустом экране поднимается последний удачный ответ с
     * диска (по этому аккаунту); в обоих случаях [stale] = `true`. Удачный ответ снимает пометку и обновляет файл.
     */
    suspend fun load() {
        resetIfOtherAccount()
        val who = synchronized(lock) { owner }
        val n = seq.incrementAndGet()
        // офлайн-режим: сеть не трогаем, но кэш этого аккаунта поднимаем — как при сбое сервера
        val raw = if (available) fetch("groups")?.decodeToString() else null
        if (outdated(n, who)) return
        val cached = if (stateFlow.value == null) withContext(Dispatchers.IO) { cache.read(who) } else null
        if (outdated(n, who)) return
        val pick = GroupsCache.resolve(raw, cached)
        if (pick == null) {
            // «Показаны последние известные чаты» — только если есть что показать: ни кэша, ни списка — подписи над пустотой нет
            staleFlow.value = stateFlow.value != null
            return
        }
        if (!pick.stale) {
            withContext(Dispatchers.IO) {
                // запись под проверкой: выход во время чтения кэша или сети не оставляет файл прошлого аккаунта
                synchronized(cacheLock) { if (!outdated(n, who)) cache.write(who, pick.payload, clock()) }
            }
            if (outdated(n, who)) return
        }
        staleFlow.value = pick.stale
        GroupsCore.lastAuthors(pick.payload).forEach(::remember)
        // чат пропал (кончилась подписка на «Deep») — и его история тоже
        val open = GroupsCore.visible(messagesFlow.value, pick.state.chats)
        messagesFlow.value = pick.state.chats.mapNotNull { it.last }.fold(open) { all, last -> DMWire.upsert(all, last) }
        stateFlow.value = pick.state
    }

    /** Вышли или сменился аккаунт, пока шёл запрос: его ответ уже ничей. */
    private fun outdated(n: Int, who: String): Boolean = n != seq.get() || who != me

    /** Лента чата (последние 50). Не отдали (кончилась подписка — `403`) — обновить список: чат пропадёт вместе с историей. */
    suspend fun loadChat(chat: GroupId) {
        if (!available) return
        val obj = fetch("groups/${chat.raw}/messages")?.decodeToString()?.let(CommunityJson::parse) as? JsonObject
        if (obj == null) {
            load()
            return
        }
        for (m in objects(obj["messages"])) {
            val parsed = GroupsCore.message(m) ?: continue
            remember(parsed.author)
            upsert(parsed.message)
        }
    }

    /** Шаг опроса без сокета (`DMLiveHooks.onPollWithoutSocket`): перечитать ленту открытого чата. */
    suspend fun pollOpenChat() {
        openChatFlow.value?.let { loadChat(it) }
    }

    /** Живое событие `group.*` из сокета ЛС (`DMLiveHooks.onGroupEvent`): весь кадр `{type, message}`. */
    fun receive(event: JsonObject) {
        resetIfOtherAccount()
        val type = str(event["type"])
        if (!type.startsWith("group.")) return
        val parsed = GroupsCore.message(event["message"]) ?: return
        // правка или удаление того, чего в ленте нет, — не добавляем «сообщение удалено» из ниоткуда
        if (type != "group.message" && messagesFlow.value.none { it.id == parsed.message.id }) return
        remember(parsed.author)
        upsert(parsed.message)
    }

    /** Отправить сообщение с клиентским id (черновик сразу в ленте). → ушло ли: нет — экран возвращает текст в поле ввода. */
    suspend fun send(chat: GroupId, text: String, attachments: List<DMAttachment>, id: String = newId()): Boolean {
        if (!available) return false
        resetIfOtherAccount()
        val epoch = synchronized(lock) { accountEpoch }
        val draft = DMMessage(
            id = id,
            threadId = GroupsCore.thread(chat),
            from = me,
            text = text,
            attachments = attachments,
            sentAt = clock(),
        )
        upsert(draft)
        try {
            val raw = api.data("POST", "groups/${chat.raw}/messages", body = sendBody(draft)).decodeToString()
            synchronized(lock) {
                if (epoch != accountEpoch || draft.from != me) return false
                GroupsCore.message(CommunityJson.parse(raw))?.let { upsert(it.message) }
            }
            return true
        } catch (error: ApiError) {
            if (epoch != synchronized(lock) { accountEpoch } || draft.from != me) return false
            removeDraft(draft)
            // сервер отвечает по-русски (слишком часто, ссылки, мут) — тексты есть в словарях (groups.ts ПК)
            errorFlow.value = error.text()
            load() // мут или «только чтение» могли смениться
            return false
        } catch (cancel: CancellationException) {
            removeDraft(draft)
            throw cancel
        }
    }

    private fun removeDraft(draft: DMMessage) {
        messagesFlow.update { list -> list.filter { it !== draft } }
    }

    /** Удалить своё сообщение (на сервере — `deleted: true`, текст и вложения стираются). */
    suspend fun delete(message: DMMessage) {
        if (!available) return
        val chat = GroupsCore.chat(message.threadId) ?: return
        val id = DMWire.pathId(message.id)
        if (id.isEmpty()) return
        try {
            val raw = api.data("DELETE", "groups/${chat.raw}/messages/$id").decodeToString()
            GroupsCore.message(CommunityJson.parse(raw))?.let { upsert(it.message) }
        } catch (error: ApiError) {
            errorFlow.value = error.text()
        }
    }

    /** Отметить чат прочитанным: локально сразу, потом ответ сервера (его «прочитано до» может быть позже). */
    suspend fun read(chat: GroupId) {
        if (!available) return
        val at = GroupsCore.readAt(messagesFlow.value, GroupsCore.thread(chat), clock())
        mark(chat, at)
        val body = ApiClient.obj("at" to JsonPrimitive(at))
        val raw = try {
            api.data("POST", "groups/${chat.raw}/read", body = body).decodeToString()
        } catch (_: ApiError) {
            return
        }
        val served = (CommunityJson.parse(raw) as? JsonObject)?.get("at")
        if (served is JsonPrimitive && served !is JsonNull && !served.isString) mark(chat, long(served))
    }

    private fun mark(chat: GroupId, at: Long) {
        stateFlow.update { st ->
            st?.copy(chats = st.chats.map { if (it.id == chat) it.copy(myReadAt = maxOf(it.myReadAt, at), unread = 0) else it })
        }
    }

    /** Непрочитанные: с сервера плюс живые после его ответа. */
    fun unread(chat: GroupId): Int {
        val c = chats.firstOrNull { it.id == chat } ?: return 0
        return GroupsCore.unread(c, messagesFlow.value, me)
    }

    fun lock(chat: GroupId): GroupLock? {
        val st = stateFlow.value ?: return null
        return GroupsCore.lock(st.chats.firstOrNull { it.id == chat }, st, clock())
    }

    /** Тело ответа; ошибка сервера или сети — `null` (отмена корутины пролетает мимо). */
    private suspend fun fetch(path: String): ByteArray? = try {
        api.data("GET", path)
    } catch (_: ApiError) {
        null
    }

    /** `{id, text, attachments}`: вложения группы — только треки (`kind: track`, до четырёх решает сервер), `cover_url` — если есть. */
    private fun sendBody(draft: DMMessage): JsonElement {
        val tracks = draft.attachments.filterIsInstance<DMAttachment.Track>().map { track ->
            val fields = mutableMapOf<String, JsonElement>(
                "kind" to JsonPrimitive("track"),
                "ref" to JsonPrimitive(track.ref),
                "title" to JsonPrimitive(track.title),
                "artist" to JsonPrimitive(track.artist),
            )
            track.coverUrl?.let { fields["cover_url"] = JsonPrimitive(it) }
            JsonObject(fields)
        }
        return ApiClient.obj("id" to JsonPrimitive(draft.id), "text" to JsonPrimitive(draft.text), "attachments" to JsonArray(tracks))
    }
}
