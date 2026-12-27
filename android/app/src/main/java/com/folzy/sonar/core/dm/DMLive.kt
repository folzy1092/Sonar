package com.folzy.sonar.core.dm

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.net.OfflineFlag
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import com.folzy.sonar.core.social.FriendsCore
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

// Настоящие личные сообщения (API.md «Личные сообщения») — порт `DMStore` с iPhone (`ios/Sonar/Core/DM/DMLive.swift`) и ПК
// `windows/src/lib/dm/dm-live.svelte.ts`: треды и ленты с сервера, отправка с клиентским id (`m_…`, повтор после обрыва
// не задваивает), правка, удаление, прочтение; живые события — WebSocket `/api/live`, без него — опрос раз в 15 с.
//
// Сторож офлайна (`OfflineGuard`) сокет видит только при рукопожатии, поэтому офлайн и выход закрывают сокет сами —
// сразу, а не через круг цикла. Мёртвый TCP (сменили сеть) ловит пинг OkHttp раз в 15 с. Сквозного шифрования нет — сервер видит текст.
//
// Отличие от iPhone: там цикл идёт, пока открыт экран сообщений или комнаты держат сокет (`RoomSocketKeeper`); здесь — пока
// вошли в аккаунт и приложение на переднем плане (`start` / `stopAndForget` по событиям аккаунта, `setForeground` по процессу)
// или комнаты держат сокет и в фоне (`keep`), чтобы счётчик непрочитанных и значок жили и вне экрана — как подписка
// `listenGlobal` на ПК. Хранилища друзей и групповых чатов сюда не вшиты: что в сокете не про ЛС,
// уходит в [DMLiveHooks].

/** Включатель ЛС для `SessionHooks`: в приложении — [DMLive], в тестах — подставной. */
interface DMSwitch {
    /** Вошли (или поднята сессия с диска): начать, когда приложение на переднем плане. Повтор ничего не ломает. */
    fun start()

    /** Вышли: закрыть сокет, остановить цикл, забыть ленты прошлого аккаунта. */
    fun stopAndForget()

    companion object {
        val None: DMSwitch = object : DMSwitch {
            override fun start() = Unit

            override fun stopAndForget() = Unit
        }
    }
}

/** Что сокет и опрос отдают тем, кто не про ЛС: групповые чаты, входящие. Все вызовы — не с главного потока. */
interface DMLiveHooks {
    /** `group.message` / `group.edit` / `group.delete` — событие целиком. */
    fun onGroupEvent(event: JsonObject) = Unit

    /** `inbox.item` — реакция или предложение; `item` — элемент `InboxItem` как есть. */
    fun onInboxItem(item: JsonObject) = Unit

    /** Любое другое событие (`friend.request`, `room.*` …). */
    fun onOtherEvent(type: String, event: JsonObject) = Unit

    /** Шаг опроса без сокета: тем же шагом перечитать открытый групповой чат (на iPhone — `GroupsStore.loadChat`). */
    suspend fun onPollWithoutSocket() = Unit

    /** Сокет открылся (и после каждого переподключения): комнатам пора мерить часы и входить заново. */
    fun onLiveOpen() = Unit
}

/** События одного соединения. */
interface LiveSink {
    fun onOpen()

    fun onText(text: String)

    /** Соединение кончилось: `code` — код закрытия сервером, `null` — обрыв или отказ без кода. */
    fun onEnded(code: Int?)
}

interface LiveSocket {
    /** Текст в сокет; `false` — не принят (соединение закрыто или очередь переполнена). */
    fun send(text: String): Boolean

    fun close()
}

/** Открывает сокет — подставляется в тестах. */
fun interface LiveConnector {
    fun open(url: String, token: String, sink: LiveSink): LiveSocket
}

/** Сокет через OkHttp: клиент — ответвление общего (`Http.client.newBuilder()`, сторож офлайна первым в цепочке). */
object OkHttpLiveConnector : LiveConnector {
    private const val PING_SECONDS = 15L

    /** Свой диспетчер: `cancelAll` запросов к серверу сокет не трогает — его закрывает [DMLive] сам. Таймауты чтения и вызова сняты: молчание ловит пинг. */
    private val client: OkHttpClient by lazy {
        Http.client.newBuilder()
            .dispatcher(Dispatcher())
            .pingInterval(PING_SECONDS, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .build()
    }

    override fun open(url: String, token: String, sink: LiveSink): LiveSocket {
        val request = Request.Builder().url(url).header("Authorization", "Bearer $token").build()
        val ws = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) = sink.onOpen()

                override fun onMessage(webSocket: WebSocket, text: String) = sink.onText(text)

                // сервер закрывает: ответить закрытием, дальше — onClosed
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = sink.onEnded(code)

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = sink.onEnded(null)
            },
        )
        return object : LiveSocket {
            override fun send(text: String): Boolean = ws.send(text)

            override fun close() {
                ws.close(CLOSE_GOING_AWAY, null)
            }
        }
    }

    private const val CLOSE_GOING_AWAY = 1001
}

class DMLive(
    private val api: ApiClient,
    private val scope: CoroutineScope,
    /** Ник вошедшего; `null` — не вошли. */
    private val me: () -> String?,
    /** Токен сессии (`AccountStore.sessionToken`): `null` — не вошли или сервер выключен. */
    private val token: () -> String?,
    /** Адрес API (как у `ApiClient`). */
    private val baseUrl: () -> String?,
    private val offline: StateFlow<Boolean> = OfflineFlag.state,
    private val connector: LiveConnector = OkHttpLiveConnector,
    private val now: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { DMWire.clientId() },
    /** Приложение уже на переднем плане, когда создаётся сокет (вход после запуска окна). */
    startsInForeground: Boolean = false,
    private val pollMs: Long = LivePolicy.POLL_MS,
    private val log: (String) -> Unit = {},
    private val ownerGeneration: () -> Long = { 0L },
    private val onContactChanged: (String) -> Unit = {},
) : DMSwitch {
    /** Ленты, треды, имена, непрочитанные. */
    val state: StateFlow<DMState> get() = _state.asStateFlow()

    /** Сокет сейчас открыт (иначе — опрос). */
    val connected: StateFlow<Boolean> get() = _connected.asStateFlow()

    /** Последняя ошибка отправки, правки или удаления — экран показывает и зовёт [clearError]. */
    val lastError: StateFlow<String?> get() = _lastError.asStateFlow()

    /** Куда направлять события не про ЛС (друзья, группы, входящие). */
    @Volatile
    var hooks: DMLiveHooks = object : DMLiveHooks {}

    private val _state = MutableStateFlow(DMState())
    private val _connected = MutableStateFlow(false)
    private val _lastError = MutableStateFlow<String?>(null)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val reloading = AtomicBoolean(false)
    private val reloadAgain = AtomicBoolean(false)
    private val lock = Any()
    private val sessionEpoch = AtomicLong()

    private var started = false
    private var foreground = startsInForeground

    /** Сокет нужен и в фоне (комнаты: хост заблокировал экран — через `HOST_GRACE_S` сервер закроет комнату у всех). */
    private var keepAlive = false
    private var loop: Job? = null

    // Состояние соединения — только под `lock`.
    private var current: Link? = null
    private var failures = 0
    private var retryAtMs = 0L
    private var rejectedToken: String? = null

    @Volatile
    private var openThread: String? = null
    private val openThreadLock = Any()

    /** Открытый тред: его лента обновляется вместе со списком, а чужие сообщения в нём не считаются непрочитанными. */
    fun setOpenThread(id: String?) {
        synchronized(openThreadLock) { openThread = id }
    }

    /**
     * Экран треда ушёл: сбросить «открытый тред», только если открыт именно [id]. При переходе тред → тред новый экран
     * успевает назвать свой id раньше, чем старый уходит, — безусловный `setOpenThread(null)` затёр бы его.
     */
    fun clearOpenThread(id: String) {
        synchronized(openThreadLock) { if (openThread == id) openThread = null }
    }

    fun clearError() {
        _lastError.value = null
    }

    /** Можно ли сейчас ходить на сервер (вошли, адрес есть, не офлайн). */
    val available: Boolean get() = !offline.value && token() != null && baseUrl() != null

    private val myName: String get() = me().orEmpty()

    // --- жизненный цикл

    override fun start() {
        synchronized(lock) { started = true }
        reconcile()
    }

    override fun stopAndForget() {
        synchronized(lock) {
            started = false
            failures = 0
            retryAtMs = 0
            rejectedToken = null
            keepAlive = false
        }
        reconcile()
        disconnect()
        setOpenThread(null)
        sessionEpoch.incrementAndGet()
        _state.value = DMState()
        _lastError.value = null
    }

    /** Приложение на переднем плане или нет — по процессу: в фоне сокет закрыт и цикл стоит, если комнаты его не держат ([keep]). */
    fun setForeground(on: Boolean) {
        val hold = synchronized(lock) {
            foreground = on
            keepAlive
        }
        reconcile()
        if (!on && !hold) disconnect()
    }

    /**
     * Держать сокет и цикл и в фоне — пока нужен комнатам (как `RoomSocketKeeper` на iPhone). `false` в фоне закрывает сокет.
     * Выход из аккаунта ([stopAndForget]) снимает удержание.
     */
    fun keep(on: Boolean) {
        val background = synchronized(lock) {
            keepAlive = on
            !foreground
        }
        reconcile()
        if (!on && background) disconnect()
    }

    /** Цикл и сокет идут: вошли, и приложение на переднем плане или его держат комнаты. Только под `lock`. */
    private fun isActive(): Boolean = started && (foreground || keepAlive)

    private fun reconcile() {
        synchronized(lock) {
            val active = isActive()
            if (active && loop == null) {
                loop = scope.launch { run() }
            } else if (!active) {
                loop?.cancel()
                loop = null
            }
        }
    }

    // --- запросы

    private fun resetIfOtherAccount() {
        if (_state.value.me == myName) return
        sessionEpoch.incrementAndGet()
        _state.update { if (it.me == myName) it else DMState(me = myName) }
    }

    private inner class Visit {
        private val epoch = sessionEpoch.get()
        private val session = token()
        private val owner = ownerGeneration()
        private val name = myName
        private val revision = _state.value.contactRevision
        fun current(state: DMState = _state.value) = epoch == sessionEpoch.get() && session == token() && owner == ownerGeneration() && name == myName &&
            revision == state.contactRevision && available
    }

    fun contactChanged(peer: String) {
        _state.update { DMReducer.forgetPeer(it, peer) }
        _lastError.value = null
        requestReload()
    }

    private fun denied(thread: String, source: Visit) {
        val peer = _state.value.threads.firstOrNull { it.id == thread && it.roomId == null }?.peer
        _state.update { if (source.current(it)) DMReducer.forgetThreads(it, setOf(thread)) else it }
        if (peer != null) onContactChanged(peer)
    }

    /** Список тредов (с последним сообщением) и лента открытого — 2 запроса, а не 1 + N. */
    suspend fun load() {
        if (!available) return
        resetIfOtherAccount()
        val source = Visit()
        val body = fetch { api.send("GET", "dm/threads", DMThreadsBody.serializer()) }
        if (!source.current()) return
        if (body == null) {
            // сервер не ответил: экран пишет «нет связи», а не вечное «Загружаю…»; чужому аккаунту флаг не ставим
            _state.update { if (source.current(it)) it.copy(loadFailed = true) else it }
            return
        }
        val before = _state.value
        _state.update {
            if (source.current(it)) DMReducer.threadsLoaded(it, body.threads).copy(loaded = true, loadFailed = false) else it
        }
        val after = _state.value
        if (before.me == after.me) {
            before.threads.filter { it.id in after.hiddenThreads && it.roomId == null }.mapNotNull { it.peer }.forEach(onContactChanged)
        }
        openThread?.takeIf { it !in after.hiddenThreads }?.let { loadThread(it) }
    }

    private val pageLock = Mutex()

    suspend fun loadThread(id: String, older: Boolean = false): Unit = pageLock.withLock {
        if (!available) return@withLock
        resetIfOtherAccount()
        if (id in _state.value.hiddenThreads) return@withLock
        val source = Visit()
        val previous = _state.value.history[id]
        if (older && previous?.more != true) return@withLock
        val query = if (older && previous != null) {
            listOf("before" to previous.first.sentAt.toString(), "before_id" to previous.first.id)
        } else emptyList()
        val page = try {
            api.send("GET", "dm/threads/${DMWire.pathId(id)}/messages", DMMessagesBody.serializer(), query = query)
        } catch (error: ApiError) {
            if (source.current() && error.status in listOf(403, 404)) denied(id, source)
            return@withLock
        }
        if (!source.current()) return@withLock
        val first = page.messages.firstOrNull()?.toModel()
        val last = page.messages.lastOrNull()?.toModel()
        val history = if (first != null && last != null) {
            val more = page.hasOlder ?: (page.messages.size == 50)
            val unreadBefore = page.unreadBefore ?: more
            if (!older && previous != null && page.messages.any { it.id == previous.last.id }) {
                previous.copy(last = last, unreadBefore = previous.unreadBefore && unreadBefore)
            } else {
                DMHistory(first, if (older && previous != null) previous.last else last, more, unreadBefore)
            }
        } else if (older) previous?.copy(more = false, unreadBefore = false) else null
        if (history != null) _state.update {
            if (source.current(it)) DMReducer.pageLoaded(it, page.messages).copy(history = it.history + (id to history)) else it
        }
        if (openThread == id) read(id)
    }

    /** Личный тред с другом: есть — тот же, нет — новый. Не друг или закрыл — [ApiError] `403 not_allowed`. → id треда. */
    suspend fun open(username: String): String {
        if (!available) throw ApiError(0, "signed_out", "Войди в аккаунт Sonar")
        resetIfOtherAccount()
        val source = Visit()
        val reply = api.send(
            "POST",
            "dm/threads",
            DMOpenReply.serializer(),
            body = ApiClient.encode(DMOpenBody.serializer(), DMOpenBody(DMCore.cleanNick(username))),
        )
        if (!source.current()) throw CancellationException()
        setOpenThread(reply.id)
        load()
        if (!source.current() || reply.id in _state.value.hiddenThreads) {
            clearOpenThread(reply.id)
            throw CancellationException()
        }
        return reply.id
    }

    /** Отправить: черновик сразу в ленте, при отказе — убирается, причина — в [lastError]. → ушло ли. */
    suspend fun send(thread: String, text: String, attachments: List<DMAttachment>, replyTo: String? = null, id: String = newId()): Boolean {
        if (!available) return false
        if (token() == null || thread in _state.value.hiddenThreads) return false
        resetIfOtherAccount()
        val source = Visit()
        val draft = DMMessage(
            id = id, threadId = thread, from = myName, text = text, attachments = attachments,
            replyTo = replyTo, sentAt = now(),
        )
        fun discardDraft() {
            _state.update { if (it.messages.any { row -> row === draft }) DMReducer.remove(it, draft.id) else it }
        }
        _state.update { if (source.current(it) && thread !in it.hiddenThreads) DMReducer.upsert(it, draft) else it }
        if (!source.current() || thread in _state.value.hiddenThreads) {
            discardDraft()
            return false
        }
        val body = DMSendBody(draft.id, text, attachments.map(DMWire::wire), replyTo)
        var accepted = false
        return try {
            val saved = api.send(
                "POST",
                "dm/threads/${DMWire.pathId(thread)}/messages",
                DMWireMessage.serializer(),
                body = ApiClient.encode(DMSendBody.serializer(), body),
            )
            _state.update { if (source.current(it)) DMReducer.upsert(it, saved.toModel()) else it }
            accepted = source.current()
            accepted
        } catch (error: ApiError) {
            if (source.current()) _lastError.value = error.text()
            false
        } finally {
            // Сохраняем ответ сокета с тем же id. Неподтверждённый черновик убираем даже при смене контакта.
            if (!accepted) discardDraft()
        }
    }

    suspend fun edit(msg: DMMessage, text: String) {
        if (!available || msg.threadId in _state.value.hiddenThreads) return
        change {
            api.send(
                "PATCH",
                "dm/messages/${DMWire.pathId(msg.id)}",
                DMWireMessage.serializer(),
                body = ApiClient.encode(DMEditBody.serializer(), DMEditBody(text)),
            )
        }
    }

    suspend fun delete(msg: DMMessage) {
        if (!available || msg.threadId in _state.value.hiddenThreads) return
        change { api.send("DELETE", "dm/messages/${DMWire.pathId(msg.id)}", DMWireMessage.serializer()) }
    }

    private suspend fun read(thread: String) {
        val state = _state.value
        val page = state.history[thread] ?: return
        val at = page.last.sentAt
        if (!available || page.unreadBefore || at <= (state.threads.firstOrNull { it.id == thread }?.myReadAt ?: 0L)) return
        val source = Visit()
        val result = fetch {
            api.send(
                "POST",
                "dm/threads/${DMWire.pathId(thread)}/read",
                DMReadReply.serializer(),
                body = ApiClient.encode(DMReadBody.serializer(), DMReadBody(at)),
            )
        } ?: return
        _state.update { if (source.current(it)) DMReducer.markRead(it, thread, result.at) else it }
    }

    private suspend fun change(request: suspend () -> DMWireMessage) {
        val source = Visit()
        try {
            val saved = request()
            _state.update { if (source.current(it)) DMReducer.upsert(it, saved.toModel()) else it }
        } catch (error: ApiError) {
            if (source.current()) _lastError.value = error.text()
        }
    }

    /** Запрос, чей сбой не показываем (опрос и перечитывание): ошибка сети — `null`, отмена идёт дальше. */
    private suspend fun <T : Any> fetch(request: suspend () -> T): T? = try {
        request()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: ApiError) {
        null
    }

    // --- живые события

    private suspend fun run() {
        val watch = scope.launch {
            offline.collect { on ->
                if (on) disconnect()
                wake.trySend(Unit)
            }
        }
        try {
            guarded { load() }
            while (true) {
                guarded { tick() }
                withTimeoutOrNull(pollMs) { wake.receive() }
            }
        } finally {
            watch.cancel()
        }
    }

    /** Сбой шага цикла (например, в чужом хуке) не должен убить цикл: строка в журнал и следующий круг. */
    private suspend fun guarded(step: suspend () -> Unit) {
        try {
            step()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            log("ЛС: шаг цикла не прошёл: ${error.javaClass.simpleName}")
        }
    }

    private suspend fun tick() {
        val tok = token()
        val step = synchronized(lock) {
            LivePolicy.step(
                shouldConnect = !offline.value && tok != null,
                socketOpen = current != null,
                nowMs = now(),
                retryAtMs = retryAtMs,
                sessionRejected = rejectedToken != null && rejectedToken == tok,
            )
        }
        when (step) {
            LiveStep.DISCONNECT -> disconnect()
            // сокет открыт, а списка ещё нет (первый запрос упал) — повторяем загрузку каждый круг
            LiveStep.KEEP -> if (!_state.value.loaded) load()
            LiveStep.POLL -> poll()
            LiveStep.POLL_AND_CONNECT -> {
                poll()
                connect()
            }
        }
    }

    /** Без сокета живых событий нет: список и лента открытого — запросом, групповой чат — тем же шагом. */
    private suspend fun poll() {
        load()
        hooks.onPollWithoutSocket()
    }

    private fun connect() {
        val tok = token() ?: return
        val url = baseUrl()?.let(LivePolicy::endpoint) ?: return
        val link = Link(tok)
        synchronized(lock) {
            // пока шёл опрос, ушли в фон или вышли из аккаунта — сокет не открывать
            if (current != null || !isActive()) return
            current = link
        }
        link.socket = connector.open(url, tok, link)
        // соединение уже кончилось, пока шло открытие, — не оставлять сокет висеть
        if (link.dead) link.socket?.close()
    }

    /** Закрыть сокет сразу: зовёт офлайн, выход и уход в фон. Это наше закрытие — паузу переподключения не растит. */
    fun disconnect() {
        val link = synchronized(lock) {
            current.also {
                current = null
                _connected.value = false
            }
        } ?: return
        link.dead = true
        link.socket?.close()
    }

    /**
     * Сырое сообщение в открытый сокет (комнаты, `RoomLive`): сокета нет или он не открыт — [ApiError] `no_live`, а не молчание
     * (как `DMStore.sendRaw` на iPhone). Второго соединения не открываем.
     */
    fun sendRaw(text: String) {
        val link = synchronized(lock) { current }
        val sent = link != null && link.open && link.socket?.send(text) == true
        if (!sent) throw ApiError(0, NO_LIVE_CODE, "")
    }

    private fun handle(text: String) {
        resetIfOtherAccount()
        when (val event = LiveEvent.parse(text)) {
            is LiveEvent.Group -> hooks.onGroupEvent(event.raw)
            is LiveEvent.Inbox -> hooks.onInboxItem(event.item)
            is LiveEvent.Other -> if (event.type == "social.changed") {
                val raw = event.raw["peer"] as? JsonPrimitive ?: return
                if (!raw.isString || !FriendsCore.validNick(raw.content)) return
                val peer = FriendsCore.cleanNick(raw.content)
                if (peer == myName) return
                contactChanged(peer)
                onContactChanged(peer)
            } else hooks.onOtherEvent(event.type, event.raw)
            LiveEvent.Ignored -> Unit
            is LiveEvent.Message, is LiveEvent.Read -> {
                var reload = false
                _state.update { before ->
                    val reduced = DMReducer.applyLive(before, event, openThread)
                    reload = reduced.reloadThreads
                    reduced.state
                }
                if (reload || (event is LiveEvent.Message && event.type == "dm.message" &&
                    event.message.threadId == openThread && event.message.from != myName)
                ) requestReload()
            }
        }
    }

    /**
     * Просьба перечитать список тредов от живого события. Перезагрузка одна за раз: пачка событий во время идущей
     * даёт ровно одну дозагрузку после неё, а не по запросу на каждое.
     */
    private fun requestReload() {
        reloadAgain.set(true)
        if (!reloading.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (reloadAgain.getAndSet(false)) guarded { load() }
            } finally {
                reloading.set(false)
                // просьба пришла между последней проверкой и снятием флага — не теряем
                if (reloadAgain.get()) requestReload()
            }
        }
    }

    /** Одно соединение; чужие (уже закрытые нами) события отбрасывает по `dead`. */
    private inner class Link(val token: String) : LiveSink {
        private val generation = ownerGeneration()
        @Volatile
        var socket: LiveSocket? = null

        @Volatile
        var dead = false

        /** Рукопожатие прошло: в сокет уже можно писать. */
        @Volatile
        var open = false

        override fun onOpen() {
            // `open` и `connected` — под тем же замком, что и `disconnect`: закрытая ссылка «открытой» уже не станет
            synchronized(lock) {
                if (dead || current !== this) return
                open = true
                _connected.value = true
            }
            hooks.onLiveOpen()
        }

        override fun onText(text: String) {
            if (dead || generation != ownerGeneration() || token != this@DMLive.token()) return
            // сервер отвечает: пауза и счётчик неудач — сначала
            synchronized(lock) {
                if (current !== this) return
                failures = 0
                retryAtMs = 0
            }
            handle(text)
        }

        override fun onEnded(code: Int?) {
            synchronized(lock) {
                if (dead) return
                dead = true
                if (current === this) current = null
                failures += 1
                retryAtMs = now() + LivePolicy.backoffMs(failures)
                if (code == LivePolicy.CLOSE_UNAUTHORIZED) rejectedToken = token
                _connected.value = false
            }
        }
    }

    companion object {
        /** Код ошибки [sendRaw]: сокет не открыт. */
        const val NO_LIVE_CODE = "no_live"
    }
}
