package com.folzy.sonar.core.dm

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.net.OfflineFlag
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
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
// Отличие от iPhone: там цикл идёт, пока открыт экран сообщений; здесь — пока вошли в аккаунт и приложение на переднем плане
// (`start` / `stopAndForget` по событиям аккаунта, `setForeground` по процессу), чтобы счётчик непрочитанных и значок жили
// и вне экрана — как подписка `listenGlobal` на ПК. Хранилища друзей и групповых чатов сюда не вшиты: что в сокете не про ЛС,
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
}

/** События одного соединения. */
interface LiveSink {
    fun onOpen()

    fun onText(text: String)

    /** Соединение кончилось: `code` — код закрытия сервером, `null` — обрыв или отказ без кода. */
    fun onEnded(code: Int?)
}

interface LiveSocket {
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

    private var started = false
    private var foreground = startsInForeground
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
        }
        reconcile()
        disconnect()
        _state.value = DMState()
        _lastError.value = null
    }

    /** Приложение на переднем плане или нет — по процессу: в фоне сокет закрыт и цикл стоит. */
    fun setForeground(on: Boolean) {
        synchronized(lock) { foreground = on }
        reconcile()
        if (!on) disconnect()
    }

    private fun reconcile() {
        synchronized(lock) {
            val active = started && foreground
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
        _state.value = DMState(me = myName)
    }

    /** Список тредов (с последним сообщением) и лента открытого — 2 запроса, а не 1 + N. */
    suspend fun load() {
        if (!available) return
        resetIfOtherAccount()
        val body = fetch { api.send("GET", "dm/threads", DMThreadsBody.serializer()) } ?: return
        _state.update { DMReducer.threadsLoaded(it, body.threads) }
        openThread?.let { loadThread(it) }
        _state.update { it.copy(loaded = true) }
    }

    /** Лента одного треда (последняя страница). */
    suspend fun loadThread(id: String) {
        if (!available) return
        val page = fetch { api.send("GET", "dm/threads/${DMWire.pathId(id)}/messages", DMMessagesBody.serializer()) } ?: return
        _state.update { DMReducer.pageLoaded(it, page.messages) }
    }

    /** Личный тред с другом: есть — тот же, нет — новый. Не друг или закрыл — [ApiError] `403 not_allowed`. → id треда. */
    suspend fun open(username: String): String {
        if (!available) throw ApiError(0, "signed_out", "Войди в аккаунт Sonar")
        val reply = api.send(
            "POST",
            "dm/threads",
            DMOpenReply.serializer(),
            body = ApiClient.encode(DMOpenBody.serializer(), DMOpenBody(DMCore.cleanNick(username))),
        )
        setOpenThread(reply.id)
        load()
        return reply.id
    }

    /** Отправить: черновик сразу в ленте, при отказе — убирается, причина — в [lastError]. → ушло ли. */
    suspend fun send(thread: String, text: String, attachments: List<DMAttachment>, replyTo: String? = null): Boolean {
        if (!available) return false
        val draft = DMMessage(
            id = newId(), threadId = thread, from = myName, text = text, attachments = attachments,
            replyTo = replyTo, sentAt = now(),
        )
        _state.update { DMReducer.upsert(it, draft) }
        val body = DMSendBody(draft.id, text, attachments.map(DMWire::wire), replyTo)
        return try {
            val saved = api.send(
                "POST",
                "dm/threads/${DMWire.pathId(thread)}/messages",
                DMWireMessage.serializer(),
                body = ApiClient.encode(DMSendBody.serializer(), body),
            )
            _state.update { DMReducer.upsert(it, saved.toModel()) }
            true
        } catch (error: ApiError) {
            _state.update { DMReducer.remove(it, draft.id) }
            _lastError.value = error.text()
            false
        }
    }

    suspend fun edit(msg: DMMessage, text: String) {
        if (!available) return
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
        if (!available) return
        change { api.send("DELETE", "dm/messages/${DMWire.pathId(msg.id)}", DMWireMessage.serializer()) }
    }

    /** Прочитал тред: курсор — «сейчас» (но не раньше последнего сообщения), число с сервера — в ноль, сервер узнаёт запросом. */
    suspend fun read(thread: String) {
        if (!available) return
        val at = maxOf(now(), _state.value.timeline(thread).lastOrNull()?.sentAt ?: 0L)
        _state.update { DMReducer.markRead(it, thread, at) }
        fetch {
            api.send(
                "POST",
                "dm/threads/${DMWire.pathId(thread)}/read",
                DMReadReply.serializer(),
                body = ApiClient.encode(DMReadBody.serializer(), DMReadBody(at)),
            )
        }
    }

    private suspend fun change(request: suspend () -> DMWireMessage) {
        try {
            val saved = request()
            _state.update { DMReducer.upsert(it, saved.toModel()) }
        } catch (error: ApiError) {
            _lastError.value = error.text()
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
            LiveStep.KEEP -> Unit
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
            if (current != null || !started || !foreground) return
            current = link
        }
        link.socket = connector.open(url, tok, link)
        // соединение уже кончилось, пока шло открытие, — не оставлять сокет висеть
        if (link.dead) link.socket?.close()
    }

    /** Закрыть сокет сразу: зовёт офлайн, выход и уход в фон. Это наше закрытие — паузу переподключения не растит. */
    fun disconnect() {
        val link = synchronized(lock) { current.also { current = null } } ?: return
        link.dead = true
        link.socket?.close()
        _connected.value = false
    }

    private fun handle(text: String) {
        resetIfOtherAccount()
        when (val event = LiveEvent.parse(text)) {
            is LiveEvent.Group -> hooks.onGroupEvent(event.raw)
            is LiveEvent.Inbox -> hooks.onInboxItem(event.item)
            is LiveEvent.Other -> hooks.onOtherEvent(event.type, event.raw)
            LiveEvent.Ignored -> Unit
            is LiveEvent.Message, is LiveEvent.Read -> {
                var reload = false
                _state.update { before ->
                    val reduced = DMReducer.applyLive(before, event, openThread)
                    reload = reduced.reloadThreads
                    reduced.state
                }
                if (reload) requestReload()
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
        @Volatile
        var socket: LiveSocket? = null

        @Volatile
        var dead = false

        override fun onOpen() {
            if (!dead) _connected.value = true
        }

        override fun onText(text: String) {
            if (dead) return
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
            }
            _connected.value = false
        }
    }

}
