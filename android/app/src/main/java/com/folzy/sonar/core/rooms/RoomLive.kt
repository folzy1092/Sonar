package com.folzy.sonar.core.rooms

import kotlinx.serialization.json.JsonObject

import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// Живая комната совместного прослушивания (docs/ROOMS.md, API.md «Комнаты») — порт iPhone `ios/Sonar/Core/Rooms/RoomLive.swift`
// и ПК `windows/src/lib/rooms/room-live.svelte.ts`; **менять во всех трёх местах**. REST (`ApiClient`) — создать, позвать,
// найти мою открытую комнату; игра — тот же сокет `WS /api/live`, что у личных сообщений (`DMLive`): `room.*` приходят в
// [RoomLive.receive], отправка — [RoomLiveDeps.send]. Сервер — источник истины. Своё действие показываем сразу как предсказание
// (`RoomCore.apply`) и держим в очереди неподтверждённых (`pending`). Снимок обычно должен быть новее предыдущего.
// После тайм-аута паузы запрашиваем снимок с уникальным pause_check. При отказе stale дожидаемся состояния за ним.
// Оборвалась связь — при каждом открытии
// сокета шлём `room.join` заново (участник из комнаты не выходил, сервер отдаёт свежий снимок) и `room.leave`, если выход
// ещё не подтверждён. Часы сервера — по `pong` на пинги (`RoomSync`).
//
// Правила порта: выход не теряем (`leaving`, повтор после переподключения, пока сервер не пришлёт снимок без меня /
// `closed` / `not_member`); `not_member` у принятой комнаты — комнату забываем; вход по приглашению ждёт ответа
// [RoomLive.JOIN_TTL_MS]; пропал вход или включён офлайн — комнату забываем, плеер отпускаем; автопереход делает только лидер
// (один раз на `rev` и трек); трек доиграл, а следующего нет — плеер стоит на конце; повтор в комнате не работает.
//
// Потоки: все методы зовутся с одного потока (в приложении — Main), внутри блокировок нет; `suspend`-методы — как `async`
// на iPhone, фоновые шаги идут в [scope] (на Main). Состояние наружу — `StateFlow`, как у `DMLive`.
//
// Сокет: `keepSocket` держит его, пока открыт экран «Комнаты» или есть комната, — и на iPhone (`RoomSocketKeeper`), и на Android
// (`DMLive.keep`: сверх переднего плана, чтобы сокет не закрылся с погасшим экраном).

/** Куда играет комната: плеер, который подстраивается под якорь (`RoomPlayback`). */
interface RoomFollower {
    fun pauseLocally() {}

    fun follow(room: Room)

    fun stop()

    /** «Синхронизировать»: встать на якорь комнаты прямо сейчас. Подделкам в тестах не нужно — по умолчанию ничего. */
    fun resyncNow() {}
}

/** Всё, что [RoomLive] берёт снаружи: аккаунт, сеть, часы и таймеры. Тесты подставляют своё. */
interface RoomLiveDeps {
    fun me(): String

    fun ownerGeneration(): Long

    fun usable(): Boolean

    /** Наши часы, мс. */
    fun localNow(): Long

    /** Текст в сокет; нет соединения — исключение (`ApiError` с кодом `no_live`). */
    suspend fun send(text: String)

    suspend fun list(): RoomList

    suspend fun removeMember(id: String, username: String, rev: Int): Room
    suspend fun roomAccess(id: String, body: JsonObject?): RoomAccess

    suspend fun enter(id: String, password: String, blend: Boolean = false): Room

    suspend fun limits(): RoomLimit?

    suspend fun create(invite: List<String>): Room

    suspend fun createFromQueue(seed: RoomSeed, current: () -> Boolean): Room?

    /** (комната, ник) → позвали (`true`) или он уже в комнате. */
    suspend fun invite(room: String, username: String): Boolean

    /** Через [ms] мс выполнить [work]; вернуть отмену. */
    fun after(ms: Long, work: () -> Unit): () -> Unit

    suspend fun pause(ms: Long)

    /** Карточки по ref (кэш, потом сервис); нет карточки — нет ключа. */
    suspend fun fetchTracks(refs: List<String>): Map<String, Track>

    /** Нужен ли сокет — включает и выключает его. */
    fun keepSocket(on: Boolean)

    /** Сокет сейчас открыт: тогда запасной опрос REST не нужен. */
    fun connected(): Boolean

    fun say(text: String, actions: List<RoomToastAction>)
}

class RoomLive(
    private val deps: RoomLiveDeps,
    /** Фоновые шаги (`fillTracks`, `sendJoin`, отправка операций): на том же потоке, что и все вызовы. */
    private val scope: CoroutineScope,
    var follower: RoomFollower? = null,
) {
    /** Что показываем: снимок сервера или наше предсказание поверх него. */
    val room: StateFlow<Room?> get() = _room.asStateFlow()
    private val _localPaused = MutableStateFlow(false)
    val localPaused = _localPaused.asStateFlow()
    val session: Long get() = roomGeneration
    var lastCommand: RoomCommandTrace? = null
        private set
    val invites: StateFlow<List<RoomInvite>> get() = _invites.asStateFlow()
    val suggestions: StateFlow<List<RoomSuggestion>> get() = _suggestions.asStateFlow()
    val limit: StateFlow<RoomLimit> get() = _limit.asStateFlow()

    /** Карточки треков очереди (ref → трек), дозаполняются по мере прихода состояния. */
    val tracks: StateFlow<Map<String, Track>> get() = _tracks.asStateFlow()
    val loaded: StateFlow<Boolean> get() = _loaded.asStateFlow()

    /** Последнее чтение списка комнат не ответило: экран пишет «Нет связи…» вместо вечного «Загружаю…». */
    val loadFailed: StateFlow<Boolean> get() = _loadFailed.asStateFlow()
    val busy: StateFlow<Boolean> get() = _busy.asStateFlow()
    val clock: StateFlow<ClockEstimate?> get() = _clock.asStateFlow()

    /** Открыть экран комнат (после «Войти» в тосте): ставит приложение при запуске. */
    var openHook: (() -> Unit)? = null
    private val _entryId = MutableStateFlow<String?>(null)
    val entryId = _entryId.asStateFlow()
    var finishHook: (() -> Unit)? = null
    internal var selection: RoomSelection? = null
    private val _canRemove = MutableStateFlow(false)
    val canRemove = _canRemove.asStateFlow()
    private val _removing = MutableStateFlow(false)
    val removing = _removing.asStateFlow()
    private val _closing = MutableStateFlow(false)
    val closing = _closing.asStateFlow()
    private var cancelCloseTimer: (() -> Unit)? = null

    private val _room = MutableStateFlow<Room?>(null)
    private val _invites = MutableStateFlow<List<RoomInvite>>(emptyList())
    private val _suggestions = MutableStateFlow<List<RoomSuggestion>>(emptyList())
    private val _limit = MutableStateFlow(RoomLimit.standard)
    private val _tracks = MutableStateFlow<Map<String, Track>>(emptyMap())
    private val _loaded = MutableStateFlow(false)
    private val _loadFailed = MutableStateFlow(false)
    private val _busy = MutableStateFlow(false)
    private val _clock = MutableStateFlow<ClockEstimate?>(null)

    private data class Owner(val name: String, val generation: Long)
    private data class Visit(val account: Owner, val generation: Long)
    private var roomGeneration = 0L
    private var lastLoad = 0L
    private var contactRevision = 0L
    private var roomId: String? = null
        set(value) {
            // Даже выход до получения первого ответа и повторный вход в ту же комнату отменяют старое чтение.
            if (value != null) selection?.enter(value)
            roomGeneration++
            _canRemove.value = false
            _removing.value = false
            field = value
        }
    private var confirmed: Room? = null
    private var retrySeed: RoomSeed? = null
    private class PendingPause(val clientRev: Int) {
        var rejected = false
        var check: String? = null
    }
    private var pendingPause: PendingPause? = null
    private val opOrder = Mutex()

    /** Наши операции, которых сервер ещё не подтвердил (уже показаны поверх `confirmed`). */
    private val _awaitingConfirmation = MutableStateFlow(false)
    val awaitingConfirmation: StateFlow<Boolean> = _awaitingConfirmation.asStateFlow()
    private var pending: List<RoomOp> = emptyList()
        set(value) {
            field = value
            // Снимок после подтверждения может полностью совпасть с предсказанием и не обновить StateFlow комнаты.
            _awaitingConfirmation.value = value.isNotEmpty()
        }

    /** Комната, из которой вышли, но сервер ещё не подтвердил выход: `room.leave` повторяем после переподключения. */
    private var leaving: String? = null
    private var cancelJoin: (() -> Unit)? = null
    private var joiningInvite: RoomInvite? = null
    private var cancelAdvanceTimer: (() -> Unit)? = null
    private var cancelRollbackTimer: (() -> Unit)? = null

    /** Для какого `комната:rev:трек` автопереход уже отправлен — второй раз на тот же снимок не шлём. */
    private var advancedKey = ""
    private var dismissed = emptySet<String>()
    private var samples: List<ClockSample> = emptyList()
    private var owner: Owner? = null
    private val asking = mutableSetOf<String>()
    private var limitLoaded = false
    private var screens = 0

    /** Экран комнат уже на экране. */
    val screenIsOpen: Boolean get() = screens > 0

    val usable: Boolean get() = deps.usable()
    val me: String get() = deps.me()

    /** Часы сервера сейчас (по лучшему из пингов). */
    fun now(): Long = RoomSync.serverTime(deps.localNow(), _clock.value)

    private fun say(text: String, actions: List<RoomToastAction> = emptyList()) {
        deps.say(text, actions)
    }

    private fun account() = Owner(me, deps.ownerGeneration())
    private fun visit() = Visit(account(), roomGeneration)
    private fun current(visit: Visit) = usable && visit.generation == roomGeneration && visit.account == account()

    private fun launchCurrent(action: suspend () -> Unit) {
        val visit = visit()
        scope.launch { if (current(visit)) action() }
    }

    private fun resetIfOtherAccount() {
        val active = account()
        if (owner == active) return
        owner = active
        retrySeed = null
        _busy.value = false
        limitLoaded = false
        _limit.value = RoomLimit.standard
        clear()
        leaving = null
        _invites.value = emptyList()
        dismissed = emptySet()
        _loaded.value = false
        _loadFailed.value = false
    }

    private fun cancelClose() {
        cancelCloseTimer?.invoke()
        cancelCloseTimer = null
        _closing.value = false
    }

    private fun finishRoom(code: String, final: Room? = null) {
        if (final != null) selection?.finish(confirmed, final, _tracks.value, _closing.value)
        clear(keepSelection = final != null)
        say(roomErrorText(code))
        finishHook?.invoke()
    }

    /** Забыть текущую комнату (вышли, закрыли, сменили аккаунт); плеер останавливаем. */
    private fun clear(keepSelection: Boolean = false) {
        cancelBlend()
        advancedKey = ""
        if (!keepSelection) selection?.clear()
        _entryId.value = null
        cancelClose()
        pendingPause = null
        _localPaused.value = false
        lastCommand = null
        joiningInvite = null
        roomId = null
        confirmed = null
        _room.value = null
        _suggestions.value = emptyList()
        pending = emptyList()
        cancelRollback()
        cancelJoinTimer()
        cancelAdvance()
        follower?.stop()
        keepSocket()
    }

    private fun cancelJoinTimer() {
        cancelJoin?.invoke()
        cancelJoin = null
    }

    private fun cancelAdvance() {
        cancelAdvanceTimer?.invoke()
        cancelAdvanceTimer = null
    }

    private fun cancelRollback() {
        cancelRollbackTimer?.invoke()
        cancelRollbackTimer = null
    }

    /** Сокет нужен, пока открыт экран, есть комната или выход ещё не подтверждён. */
    private fun keepSocket() {
        deps.keepSocket(usable && (screens > 0 || roomId != null || _room.value?.closed == false || leaving != null))
    }

    /** Шаг, чей сбой не показываем (повтор придёт позже); отмена идёт дальше. */
    private suspend inline fun <T> attempt(block: () -> T): T? = try {
        block()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    // --- экран и сокет

    /** Экран «Комнаты» открыт: сокет держим, а пока соединения нет — опрашиваем REST (`watch`). */
    fun screenOpened() {
        screens += 1
        keepSocket()
    }

    fun screenClosed() {
        screens = maxOf(0, screens - 1)
        keepSocket()
    }

    /** Пока экран открыт: комнаты и приглашения с сервера сразу и раз в [POLL_MS] (запасной путь без сокета). Кончается отменой. */
    suspend fun watch() {
        screenOpened()
        try {
            load()
            while (true) {
                deps.pause(POLL_MS)
                currentCoroutineContext().ensureActive()
                // сокет жив — всё приходит событиями; опрашиваем, пока соединения нет или список ещё не загружен
                if (!deps.connected() || !_loaded.value) load()
            }
        } finally {
            screenClosed()
        }
    }

    /** Нет входа в аккаунт или включён офлайн — комнаты у нас нет, плеер отпускаем. */
    fun syncUsable() {
        if (!usable) clear() else resetIfOtherAccount()
    }

    /** Изменение контакта может отозвать и приглашение третьего лица в общую комнату.
     * Участие и ведущего сверяем по списку с сервера, даже когда room.state потерялся. */
    fun contactChanged(peer: String) {
        if (!usable) return
        resetIfOtherAccount()
        contactRevision++
        lastLoad++
        _invites.value = emptyList()
        _suggestions.value = _suggestions.value.filterNot { it.by == peer }
        _entryId.value = null
        joiningInvite = null
        // Вход ещё не подтверждён. Снимок от старого join не должен обогнать актуальный список.
        if (roomId != null && confirmed == null) clear()
        if (retrySeed?.invite?.contains(peer) == true) retrySeed = null
        launchCurrent { load() }
    }

    /** Сокет открылся (в том числе после обрыва): часы, повторный вход и выход, свежее состояние. */
    fun onConnected() {
        if (!usable) return
        resetIfOtherAccount()
        launchCurrent { measureClock() }
        val pause = pendingPause
        pause?.check = null
        launchCurrent { sendJoin(pause?.takeIf { it === pendingPause }) }
        launchCurrent { sendLeave() }
        launchCurrent { load() }
    }

    private suspend fun measureClock() {
        for (i in 0 until RoomSync.CLOCK_SAMPLES) {
            if (i > 0) deps.pause(PING_GAP_MS)
            attempt { deps.send(RoomWire.ping(deps.localNow())) }
        }
    }

    private suspend fun sendJoin(pause: PendingPause? = null) {
        val id = roomId ?: return
        if (pause == null) {
            attempt { deps.send(RoomWire.join(id, blend = _limit.value.blend)) }
            return
        }
        opOrder.withLock {
            if (pause !== pendingPause || id != roomId || owner != account() || !usable) return
            val key = UUID.randomUUID().toString()
            pause.check = key
            schedulePauseCheck(pause, JOIN_TTL_MS)
            attempt { deps.send(RoomWire.join(id, key, _limit.value.blend)) }
        }
    }

    private fun schedulePauseCheck(pause: PendingPause, delay: Long) {
        cancelRollback()
        val source = visit()
        cancelRollbackTimer = deps.after(delay) {
            if (current(source) && pendingPause === pause) launchCurrent { sendJoin(pause) }
        }
    }

    /** Кадр сокета (`room.*` и `pong`); чужие типы молча отбрасываются. */
    fun receive(text: String) {
        if (!usable) return syncUsable()
        resetIfOtherAccount()
        when (val event = RoomWire.parse(text) ?: return) {
            is RoomEvent.Pong -> onPong(sent = event.t0, server = event.serverTs)
            is RoomEvent.State -> applyState(event.room, event.pauseCheck)
            is RoomEvent.Error -> onError(event.room, event.code)
            is RoomEvent.Suggested -> onSuggested(event.room, event.by, event.ref)
            is RoomEvent.Invite -> onInvite(event.roomId, event.from)
        }
    }

    // --- события

    private fun onPong(sent: Long, server: Long) {
        samples = (samples + ClockSample(sent = sent, server = server, received = deps.localNow()))
            .takeLast(RoomSync.CLOCK_SAMPLES * 2)
        _clock.value = RoomSync.clockOffset(samples)
    }

    fun onState(snapshot: Room) = applyState(snapshot, null)

    private fun applyState(snapshot: Room, pauseCheck: String?) {
        val held = pendingPause
        if (pauseCheck != null && pauseCheck != held?.check) return
        if (snapshot.id == leaving) return onLeaveState(snapshot)
        if (snapshot.id != roomId) return
        val base = confirmed
        if (base != null && snapshot.rev < base.rev) return
        // Неполный состав в открытой комнате не подтверждает исключение.
        if (!snapshot.closed && (!snapshot.isMember(snapshot.host) || snapshot.members.any { it.username.isBlank() })) return
        if (snapshot.closed) {
            if (base == null || snapshot.rev > base.rev) finishRoom("closed", snapshot)
            return
        }
        if (!snapshot.isMember(me)) {
            if (base == null || snapshot.rev > base.rev) finishRoom("not_member", snapshot)
            return
        }
        joiningInvite = null
        cancelJoinTimer()
        // После stale кадр с серверной ревизией мог уже прийти от другого участника.
        // Дубликат исходного снимка и запоздалый ответ обычного join не отменяют паузу.
        if (held != null && (pauseCheck != null || (held.rejected && snapshot.rev != held.clientRev))) {
            pendingPause = null
            pending = emptyList()
            cancelRollback()
            confirmed = snapshot
            if (snapshot.playing && !snapshot.closed) {
                recordRejection()
                if (!held.rejected) say(t("Сервер не подтвердил паузу. Комната продолжает играть."))
            } else {
                recordConfirmation()
            }
            return adopt(snapshot)
        }
        if (base != null && snapshot.rev == base.rev) return
        // `rev` растёт на 1 за принятую операцию: сервер принял столько наших, на сколько вырос `rev`; остальные — поверх
        val taken = if (base == null) 0 else maxOf(0, snapshot.rev - base.rev)
        confirmed = snapshot
        // Чужая операция тоже поднимает rev. Пока не пришли пауза или отказ, она не разрешает включить звук.
        val pause = pending.lastOrNull { it is RoomOp.Pause || it is RoomOp.Play } as? RoomOp.Pause
        pending = pending.drop(taken)
        if (snapshot.playing && !snapshot.closed && pause != null && pause !in pending) {
            pending = listOf(pause) + pending
        }
        val shown = predicted(snapshot)
        if (pending.none { it is RoomOp.Pause }) pendingPause = null
        if (pending.isEmpty()) {
            cancelRollback()
            recordConfirmation()
        }
        adopt(shown)
    }

    /** Снимок сервера с нашими неподтверждёнными операциями поверх; операция, которая больше не проходит, и всё после неё — отброшены. */
    private fun predicted(base: Room): Room {
        var current = base
        val kept = mutableListOf<RoomOp>()
        for (op in pending) {
            val next = RoomCore.apply(current, me, op, now(), Int.MAX_VALUE).roomOrNull ?: break
            current = next
            kept += op
        }
        pending = kept
        return current
    }

    /** Показать комнату (снимок сервера или предсказание), подтянуть карточки треков, плеер — под комнату. */
    private fun adopt(room: Room) {
        _room.value = room
        if (!RoomCore.canEditQueue(room, me)) _suggestions.value = emptyList()
        val refs = room.queue.map { it.ref }
        scope.launch { fillTracks(refs) }
        follow(room)
        scheduleAdvance()
        keepSocket()
    }

    private fun onError(errorRoom: String, code: String) {
        if (errorRoom == leaving) {
            leaving = null // `not_member` / `closed`: нас там уже нет — выход состоялся
            keepSocket()
            return
        }
        if (errorRoom != roomId) return
        if (code == "not_member" || code == "closed") return finishRoom(code)
        val blend = blendRequest
        blendRequest = null
        if (blend != null && blend.rev == confirmed?.rev && blend.id == errorRoom && code == "incompatible") {
            say(roomErrorText("not_ready"))
            return
        }
        if ((code == "early" && confirmed?.blend?.stage == "armed") ||
            (code == "stale" && blend != null && pending.isEmpty() && cancelBlendRetry != null)) {
            // Сервер присылает актуальный снимок следом за stale. Если он потерян, повтор через 3 с.
            return
        }
        if (_closing.value) {
            cancelClose()
            say(roomErrorText(code))
            return
        }
        recordRejection()
        if (confirmed == null && code == "password_required") _entryId.value = errorRoom
        else say(roomErrorText(code))
        val pause = pendingPause
        if (pause != null && code == "stale") {
            pause.rejected = true
            return
        }
        pendingPause = null
        cancelRollback()
        cancelJoinTimer()
        pending = emptyList()
        val known = confirmed
        if (known == null) {
            val invite = joiningInvite
            if (code in retryableJoinErrors && invite?.roomId == errorRoom && _invites.value.none { it.roomId == errorRoom }) {
                _invites.value = _invites.value + invite
            }
            joiningInvite = null
            // не пустили (нет мест, закрыта, не звали): комнаты у нас нет
            roomId = null
            _room.value = null
            keepSocket()
            return
        }
        adopt(known) // откат предсказания
    }

    /** Снимок комнаты, из которой выходим: без меня (или закрытая) — выход подтверждён, иначе опоздавший. */
    private fun onLeaveState(snapshot: Room) {
        if (!snapshot.closed && snapshot.isMember(me)) return
        leaving = null
        keepSocket()
    }

    private fun onSuggested(id: String, by: String, ref: String) {
        if (id != roomId || confirmed?.let { RoomCore.canEditQueue(it, me) } != true) return
        if (_suggestions.value.any { it.by == by && it.ref == ref }) return
        _suggestions.value = (_suggestions.value + RoomSuggestion(by, ref)).takeLast(SUGGESTIONS_MAX)
        scope.launch { fillTracks(listOf(ref)) }
        say(t("{name} предлагает трек в комнату", mapOf("name" to nameOf(by))))
    }

    private fun onInvite(id: String, from: String) {
        val invited = visit()
        val revision = contactRevision
        dismissed = dismissed - id
        if (_invites.value.none { it.roomId == id }) _invites.value = _invites.value + RoomInvite(id, from)
        say(
            t("{name} зовёт тебя в комнату", mapOf("name" to from)),
            listOf(
                RoomToastAction(t("Войти")) {
                    scope.launch {
                        if (!current(invited) || revision != contactRevision || _invites.value.none { it.roomId == id }) return@launch
                        accept(id)
                        if (!screenIsOpen && invited.account == account() && (roomId == id || _entryId.value == id)) openHook?.invoke()
                    }
                },
            ),
        )
    }

    // --- REST

    /** false — запрос устарел и не должен продолжать действие экрана. */
    suspend fun load(): Boolean {
        if (!usable) return false
        resetIfOtherAccount()
        val source = visit()
        val departing = leaving
        val initialRoom = confirmed
        val request = ++lastLoad
        fun valid() = current(source) && request == lastLoad && departing == leaving
        if (!limitLoaded) {
            val found = attempt { deps.limits() }
            currentCoroutineContext().ensureActive()
            if (!valid()) return false
            if (found != null) {
                limitLoaded = true
                _limit.value = found
                if (found.blend && roomId != null) {
                    launchCurrent { sendJoin() }
                    _room.value?.let { follow(it) }
                    scheduleAdvance()
                }
            }
        }
        val mine = attempt { deps.list() }
        currentCoroutineContext().ensureActive()
        if (!valid()) return false
        if (mine == null) {
            _loadFailed.value = true
            return true
        }
        _invites.value = mine.invites.filter { it.roomId !in dismissed }
        // в моих открытых комнатах той, из которой выходим, уже нет — выход состоялся
        val leavingId = leaving
        val open = mine.rooms.firstOrNull { !it.closed && it.id != leavingId && it.isMember(me) && it.isMember(it.host) }
        val id = roomId
        if (!valid()) return false
        if (mine.complete && leavingId != null && mine.rooms.none { it.id == leavingId }) leaving = null
        if (id == null && _room.value == null && open != null && !_busy.value) {
            openRoom(open)
        } else if (id != null) {
            // живого соединения нет — снимок из REST (тот же `rev`-фильтр)
            val current = mine.rooms.firstOrNull { it.id == id }
            if (current != null) onState(current)
            else if (mine.complete && initialRoom != null && confirmed === initialRoom) finishRoom("not_member")
        }
        _loaded.value = true
        _loadFailed.value = false
        keepSocket()
        return true
    }

    /** Принять комнату с сервера как свою и подписаться на неё по сокету. */
    private fun openRoom(room: Room) {
        retrySeed = null
        clear()
        roomId = room.id
        confirmed = room
        adopt(room)
        launchCurrent { sendJoin() }
    }

    /** Новая комната (я — хост). [invite] — ники друзей: все проверяются до создания. → удалось ли. */
    suspend fun create(invite: List<String> = emptyList()): Boolean {
        if (!usable) return false
        resetIfOtherAccount()
        if (_busy.value || roomId != null) return false
        val source = visit()
        val contacts = contactRevision
        _busy.value = true
        try {
            val room = deps.create(invite)
            currentCoroutineContext().ensureActive()
            if (!current(source) || contacts != contactRevision || room.host != me) return false
            if (room.closed) {
                say(roomErrorText("closed"))
                return false
            }
            openRoom(room)
            return true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (current(source) && contacts == contactRevision) say(failText(error))
            return false
        } finally {
            finishCreation(source, contacts)
        }
    }

    private fun finishCreation(source: Visit, contacts: Long) {
        if (owner != source.account) return
        _busy.value = false
        if (current(source) && contacts != contactRevision) launchCurrent { load() }
    }

    /** После поворота экрана показываем ту же позицию, что уйдёт при повторе. */
    fun retryFor(view: RoomSeedPreview, choice: RoomSeedChoice, invite: List<String>): RoomSeed? =
        retrySeed?.takeIf { it.origin == view.origin && it.choice == choice && it.invite == invite &&
            it.sameSelection(view.prepare(choice, it.positionMs, it.playing, invite)) }

    /** При обрыве повторяем и части, и финал с тем же ключом и якорем. В плеер попадает только ответ на финал. */
    suspend fun createFromQueue(
        proposed: RoomSeed,
        onClosed: () -> Unit = {},
        origin: () -> RoomSeedOrigin?,
    ): Boolean {
        if (!usable) return false
        resetIfOtherAccount()
        if (_busy.value || roomId != null || _room.value?.closed == false) return false
        val source = visit()
        val contacts = contactRevision
        fun valid() = current(source) && contacts == contactRevision && proposed.origin == origin()
        if (!valid()) return false
        val seed = retrySeed?.takeIf { it.sameSelection(proposed) } ?: proposed
        retrySeed = seed
        _busy.value = true
        try {
            val room = deps.createFromQueue(seed, ::valid) ?: return false
            currentCoroutineContext().ensureActive()
            if (!valid() || room.host != me) return false
            if (room.closed) {
                retrySeed = null
                onClosed()
                say(roomErrorText("closed"))
                return false
            }
            openRoom(room)
            return true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (valid()) say(failText(error))
            return false
        } finally {
            finishCreation(source, contacts)
        }
    }

    /** Позвать друга в текущую комнату. */
    suspend fun invite(username: String, name: String? = null) {
        val id = roomId ?: return
        if (!usable) return
        val shown = name ?: username
        val revision = contactRevision
        val source = visit()
        fun valid() = current(source) && revision == contactRevision
        try {
            val sent = deps.invite(id, username)
            if (!valid()) return
            say(if (sent) t("{name} позван в комнату", mapOf("name" to shown)) else t("{name} уже в комнате", mapOf("name" to shown)))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (valid()) say(failText(error))
        }
    }

    // --- вход, выход, операции

    /** Войти в комнату, куда позвали. Свою открытую (я хост) не бросаем — закрыть её надо явно. */
    suspend fun accept(id: String) {
        if (!usable) return
        resetIfOtherAccount()
        val cur = _room.value
        if (_busy.value || _closing.value || roomId == id) return
        _entryId.value = null
        if (cur != null && !cur.closed && cur.id != id) {
            if (cur.host == me) return say(t("Сначала закрой свою комнату"))
            leave()
        }
        joiningInvite = _invites.value.firstOrNull { it.roomId == id }
        _invites.update { list -> list.filter { it.roomId != id } }
        if (leaving == id) leaving = null // передумали выходить
        cancelRollback()
        cancelJoinTimer()
        pending = emptyList()
        roomId = id
        confirmed = null
        _room.value = null
        val source = visit()
        cancelJoin = deps.after(JOIN_TTL_MS) { if (current(source)) joinExpired(id) }
        keepSocket()
        try {
            deps.send(RoomWire.join(id, blend = _limit.value.blend))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (!current(source) || confirmed != null) return
            cancelJoinTimer()
            roomId = null
            say(failText(error))
            keepSocket()
        }
    }

    /** Ответа на `room.join` нет: комнату не показываем и не ждём (переподключение пришлёт `room.join` снова, если надо). */
    private fun joinExpired(id: String) {
        cancelJoin = null
        if (roomId != id || confirmed != null) return
        roomId = null
        _room.value = null
        say(roomErrorText("timeout"))
        keepSocket()
    }

    /** «Не сейчас»: убираем карточку (сервер отказа не знает — приглашение живёт, пока комната открыта). */
    fun decline(id: String) {
        if (_entryId.value == id) cancelEntry()
        dismissed = dismissed + id
        _invites.update { list -> list.filter { it.roomId != id } }
    }

    /** «Синхронизировать» у слушателя: плеер встаёт на якорь комнаты сразу (`RoomPlayback.resyncNow`). */
    fun resyncNow() {
        if (_room.value?.closed != false || !usable || owner != account()) return
        _localPaused.value = false
        follower?.resyncNow()
    }

    /** Команды со всех пультов. Отложенное нажатие из старого посещения комнаты не действует. */
    fun transport(id: String, command: RoomCommand, source: RoomControl, expectedSession: Long = session) {
        val cur = _room.value ?: return
        if (expectedSession != session || roomId != id || cur.id != id || cur.closed ||
            !usable || owner != account() || !cur.isMember(me)
        ) return
        val result = when (command) {
            RoomCommand.Toggle -> when {
                me == cur.host -> setPlaying(cur, !cur.playing)
                _localPaused.value -> setPlaying(cur, true)
                cur.playing -> setPlaying(cur, false)
                else -> CommandResult.Unchanged
            }
            is RoomCommand.SetPlaying -> setPlaying(cur, command.playing)
            RoomCommand.Next -> sendControl(RoomOp.Next)
            RoomCommand.Previous -> sendControl(RoomOp.Prev)
            is RoomCommand.Seek -> sendControl(RoomOp.Seek(command.positionMs))
        }
        lastCommand = RoomCommandTrace(
            source, command, RoomCore.mainRole(cur, me), cur.rev, cur.playing, _localPaused.value, result,
        )
    }

    private fun setPlaying(cur: Room, play: Boolean): CommandResult {
        if (me == cur.host) {
            if (play != cur.playing) {
                if (play) return sendControl(RoomOp.Play())
                // Старые серверы читают position_ms. На новом точку остановки фиксирует сам сервер.
                val duration = _tracks.value[RoomPlan.currentRef(cur)]?.durationMs?.takeIf { it > 0 }?.toLong()
                return sendControl(RoomOp.Pause(minOf(RoomCore.anchorPosition(cur, now()), duration ?: Long.MAX_VALUE)))
            }
        } else if (!play && !_localPaused.value) {
            _localPaused.value = true
            follower?.pauseLocally()
            return CommandResult.LocalPause
        }
        // Возврат при остановленном хосте только снимает личную паузу. Звук ждёт следующего общего play.
        if (play && (_localPaused.value || cur.playing)) {
            resyncNow()
            return CommandResult.Resync
        }
        return CommandResult.Unchanged
    }

    private fun sendControl(operation: RoomOp): CommandResult {
        val before = pending.size
        op(operation)
        return if (pending.size > before) CommandResult.Waiting else CommandResult.Rejected
    }

    private fun recordRejection() {
        lastCommand?.takeIf { it.result == CommandResult.Waiting }?.let {
            lastCommand = it.copy(result = CommandResult.Rejected)
        }
    }

    private fun recordConfirmation() {
        lastCommand?.takeIf { it.result == CommandResult.Waiting }?.let {
            lastCommand = it.copy(result = CommandResult.Confirmed)
        }
    }

    fun changeSpeed(id: String, expectedSession: Long, rev: Int, speed: Double) {
        val cur = _room.value ?: return
        if (session == expectedSession && roomId == id && rev == cur.rev && RoomCore.canChangeSpeed(cur, me)) {
            op(RoomOp.SpeedSet(speed))
        }
    }

    /** Последняя проверка перед запуском звука из отложенной загрузки или системного восстановления. */
    fun canPlay(context: String?, ref: String?): Boolean {
        val cur = _room.value ?: return false
        return ref != null && RoomContext.of(cur.id) == context && roomId == cur.id &&
            usable && owner == account() && cur.isMember(me) && !_localPaused.value && cur.playing &&
            RoomPlan.currentRef(cur) == ref && cur.anchor.serverTs <= now()
    }

    fun explainQueue() = say(t("Добавляй треки на экране комнаты"))

    private fun entryError(error: Exception): String = when (val code = (error as? ApiError)?.code.orEmpty()) {
        "too_many" -> t("Слишком много попыток. Попробуй через минуту.")
        "stale" -> t("Состояние комнаты изменилось. Попробуй ещё раз.")
        "wrong_password" -> t("Неверный пароль комнаты")
        "closed", "not_member", "entry_paused", "password_required", "full", "incompatible" -> roomErrorText(code)
        else -> roomErrorText("")
    }

    suspend fun access(id: String, expectedSession: Long, body: JsonObject? = null): RoomAccess? {
        fun valid() = usable && owner == account() && session == expectedSession && id == roomId &&
            confirmed?.host == me && !_closing.value
        if (!valid()) return null
        return try {
            deps.roomAccess(id, body).takeIf { valid() }?.also { _canRemove.value = it.canRemove }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (valid()) {
                _canRemove.value = false
                if (body != null) say(entryError(error))
            }
            null
        }
    }

    /** Подтверждение относится к конкретному составу и посещению. При конфликте обновляем состав без повтора. */
    fun removeMember(id: String, username: String, rev: Int, expectedSession: Long) {
        val source = visit()
        fun host() = current(source) && owner == source.account && session == expectedSession && roomId == id &&
            confirmed?.host == me && !_closing.value
        fun ready() = host() && _canRemove.value && username.isNotBlank() && username != me && pending.isEmpty() &&
            confirmed?.let { it.rev == rev && it.isMember(username) && !it.closed } == true
        if (_removing.value || !ready()) return
        _removing.value = true
        scope.launch {
            try {
                if (!ready()) return@launch
                val update = deps.removeMember(id, username, rev)
                if (!host()) return@launch
                if (update.id != id || update.host != me || update.rev <= rev || update.closed ||
                    !update.isMember(me) || update.isMember(username) || update.members.any { it.username.isBlank() }) {
                    say(roomErrorText(""))
                    load()
                } else onState(update)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (!host()) return@launch
                val api = error as? ApiError
                when {
                    api?.status == 409 && api.code == "not_member" -> {
                        say(t("Этого участника уже нет в комнате"))
                        load()
                    }
                    api?.status == 409 && api.code == "stale" -> {
                        say(entryError(api))
                        load()
                    }
                    api?.status == 404 -> {
                        _canRemove.value = false
                        say(entryError(api))
                        load()
                    }
                    else -> say(entryError(error))
                }
            } finally {
                if (session == expectedSession) _removing.value = false
            }
        }
    }

    fun cancelEntry() {
        if (!_busy.value) _entryId.value = null
    }

    fun enterWithPassword(id: String, password: String) {
        if (_entryId.value != id || roomId != null || _busy.value || !validRoomPassword(password) ||
            !usable || owner != account()) return
        val source = visit()
        fun valid() = current(source) && _entryId.value == id && roomId == null
        _busy.value = true
        scope.launch {
            try {
                if (!valid()) return@launch
                val joined = deps.enter(id, password, _limit.value.blend)
                if (!valid()) return@launch
                if (joined.id != id || joined.closed || !joined.isMember(me) || !joined.isMember(joined.host)) {
                    say(roomErrorText("not_member"))
                    return@launch
                }
                _invites.update { list -> list.filterNot { it.roomId == id } }
                openRoom(joined)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (!valid()) return@launch
                say(entryError(error))
                val code = (error as? ApiError)?.code
                if (code == "entry_paused") _entryId.value = null
                if (code == "closed" || code == "not_member") {
                    _entryId.value = null
                    _invites.update { list -> list.filterNot { it.roomId == id } }
                    finishHook?.invoke()
                }
            } finally {
                if (owner == source.account) _busy.value = false
            }
        }
    }

    /** Явный выход с пульта. Прогноз закрытия не должен гасить музыку или удалять экран. */
    private fun requestExit(room: Room, operation: RoomOp) {
        if (_closing.value || (room.host == me) != (operation == RoomOp.Close)) return
        val source = visit()
        val message = if (operation == RoomOp.Leave) RoomWire.leave(room.id)
            else RoomWire.opMessage(room.id, operation, room.rev)
        _closing.value = true
        val cancel = deps.after(PREDICT_TTL_MS) {
            if (current(source) && _closing.value) {
                cancelClose()
                say(roomErrorText("timeout"))
                launchCurrent { sendJoin() }
            }
        }
        cancelCloseTimer = cancel
        scope.launch {
            try {
                opOrder.withLock {
                    if (current(source) && cancelCloseTimer === cancel) deps.send(message)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (current(source) && cancelCloseTimer === cancel) {
                    cancelClose()
                    say(failText(error))
                }
            }
        }
    }

    /** Фоновый выход при переходе в другую комнату. */
    fun leave() {
        val id = roomId
        val departingAccount = account()
        clear()
        if (id == null) return
        leaving = id
        keepSocket()
        scope.launch { if (usable && departingAccount == account() && leaving == id) sendLeave() }
    }

    /** `room.leave`, пока выход не подтверждён: нет связи — сказать, дальше повторит [onConnected]. */
    private suspend fun sendLeave() {
        val id = leaving ?: return
        try {
            deps.send(RoomWire.leave(id))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            say(failText(error))
        }
    }

    fun createRoom() {
        launchCurrent { create() }
    }

    fun inviteFriend(username: String, name: String? = null) {
        val revision = contactRevision
        launchCurrent { if (revision == contactRevision) invite(username, name) }
    }

    /** «Войти» в комнату, куда позвали. */
    fun acceptInvite(id: String) {
        val revision = contactRevision
        launchCurrent { if (revision == contactRevision) accept(id) }
    }

    /** Кнопка из предыдущего кадра не должна удалять соседний дубль по старому индексу. */
    fun queueRowOp(shown: Room, operation: RoomOp) {
        if (_room.value !== shown || _closing.value) return
        if (operation is RoomOp.Suggest || operation is RoomOp.QueueAdd ||
            operation is RoomOp.QueueRemove || operation is RoomOp.QueueMove || operation is RoomOp.Jump ||
            operation is RoomOp.QueueVote || operation is RoomOp.QueueReady || operation is RoomOp.QueueEditorSet) op(operation)
    }

    /** Действие участника: предсказание сразу, отправка — сервер скажет `room.state` или `room.error`. */
    fun op(operation: RoomOp) {
        val cur = _room.value ?: return
        val id = roomId ?: return
        if (!usable || owner != account()) return
        // Очистку подтверждают для точного состава очереди, который уже принял сервер.
        if ((operation == RoomOp.QueueClear || operation is RoomOp.SpeedSet) && (pending.isNotEmpty() || confirmed != cur)) return
        // Индексы относятся к показанной очереди вместе с предыдущими неподтверждёнными правками.
        val clientRev = cur.rev
        if (operation is RoomOp.Suggest) {
            launchCurrent { if (_room.value?.id == id) suggest(operation.ref) }
            return
        }
        if (operation == RoomOp.Leave || operation == RoomOp.Close) return requestExit(cur, operation)
        when (val result = RoomCore.apply(cur, me, operation, now(), Int.MAX_VALUE)) {
            is RoomResult.Failure -> if (result.error != RoomError.Noop) say(roomErrorText(result.error.code))
            is RoomResult.Ok -> {
                val next = result.room
                pending = pending + operation
                if (operation is RoomOp.Play) pendingPause = null
                if (operation is RoomOp.Pause) pendingPause = PendingPause(clientRev)
                _room.value = next
                follow(next)
                scheduleAdvance()
                cancelRollback()
                val message = RoomWire.opMessage(id, operation, clientRev)
                val source = visit()
                // Медленный ответ на pause не является командой play. Откатить можно при явном отказе.
                val hold = pendingPause
                if (hold != null) {
                    schedulePauseCheck(hold, PREDICT_TTL_MS)
                } else {
                    val prediction = next.rev
                    cancelRollbackTimer = deps.after(PREDICT_TTL_MS) {
                        if (current(source) && _room.value?.rev == prediction && pending.isNotEmpty()) revert()
                    }
                }
                scope.launch {
                    if (!current(source)) return@launch
                    try {
                        opOrder.withLock {
                            if (current(source)) deps.send(message)
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        if (!current(source)) return@launch
                        say(failText(error))
                        revert()
                    }
                }
            }
        }
    }

    private fun revert() {
        if (pendingPause != null) return
        recordRejection()
        cancelRollback()
        pending = emptyList()
        confirmed?.let(::adopt)
    }

    internal var hostBlendAllowed: () -> Boolean = { false }
    private var blendRequest: Room? = null
    private var cancelBlendRetry: (() -> Unit)? = null
    private fun cancelBlend() {
        cancelBlendRetry?.invoke()
        cancelBlendRetry = null
        blendRequest = null
    }

    private fun armed(room: Room) = room.blend?.takeIf {
        _limit.value.blend && it.stage == "armed" && it.matches(room, it.aEnd, it.bEnd)
    }

    private fun follow(room: Room) {
        cancelBlend()
        if (room.blend != null) advancedKey = ""
        // Голоса и состав не меняют фазу дек. При общей паузе держим подготовленный B,
        // при перемотке, смене пары или скорости сразу освобождаем его.
        val p = room.blend
        val safe = when {
            p == null || !_limit.value.blend -> null
            pending.isEmpty() -> p
            pending.any { it is RoomOp.Seek || it == RoomOp.Prev || it == RoomOp.Next ||
                it is RoomOp.Jump || it is RoomOp.SpeedSet || it == RoomOp.QueueClear } -> null
            !p.matches(room, p.aEnd, p.bEnd) -> null
            !room.playing -> p.copy(start = null)
            room.anchor == confirmed?.anchor && confirmed?.playing == true -> p
            else -> null
        }
        follower?.follow(if (p === safe) room else room.copy(blend = safe))
    }

    internal fun blendReady(room: Room, ready: Boolean) {
        val plan = room.blend ?: return
        if (plan.stage != "preparing" || (ready && me in plan.ready)) return
        sendBlend(room, RoomBlendCommand.Ready(plan.id, ready), repeat = true)
    }

    internal fun hostBlend(room: Room, command: RoomBlendCommand) {
        if (room.host != me || _room.value !== room || !command.hostAction(room, now(), hostBlendAllowed())) return
        sendBlend(room, command)
    }

    private fun sendBlend(room: Room, command: RoomBlendCommand, repeat: Boolean = false) {
        val source = visit()
        fun valid() = current(source) && owner == source.account && !_closing.value && _limit.value.blend &&
            !room.closed && room.isMember(me) && roomId == room.id && confirmed == room && pending.isEmpty()
        if (!valid()) return
        if (repeat) {
            cancelBlendRetry?.invoke()
            cancelBlendRetry = deps.after(3_000) {
                if (valid()) sendBlend(room, command, repeat = true)
            }
        }
        if (!deps.connected()) {
            if (!repeat) say(roomErrorText("no_live"))
            return
        }
        scope.launch {
            opOrder.withLock {
                if (!valid()) return@withLock
                blendRequest = room
                if (attempt { deps.send(RoomWire.blend(room, command)) } == null && !repeat && valid()) {
                    say(roomErrorText("no_live"))
                }
            }
        }
    }

    /** Лидер: трек доиграл по часам сервера — `next`. Таймер ставим на каждое новое состояние и когда пришла длительность. */
    private fun scheduleAdvance() {
        cancelAdvance()
        val room = _room.value ?: return
        if (pending.isNotEmpty() || room != confirmed) return
        if (room.closed || !room.playing || room.leader != me || room.pos !in room.queue.indices ||
            room.pos + 1 >= room.queue.size
        ) {
            return
        }
        // Обычный Next потерял бы уже прозвучавшее начало B.
        if (room.blend?.stage == "armed" && armed(room) == null) return
        val duration = armed(room)?.aEnd ?: (_tracks.value[room.queue[room.pos].ref]?.durationMs ?: 0).toLong()
        val key = advanceKey(room)
        if (duration <= 0 || key == advancedKey) return
        val now = now()
        val wait = RoomCore.advanceWait(room, now, duration)
        val source = visit()
        cancelAdvanceTimer = deps.after(wait) { if (current(source)) advance(key) }
    }

    private fun advanceKey(room: Room): String = "${room.id}:${room.rev}:${room.pos}"

    private fun advance(key: String) {
        val room = _room.value ?: return
        if (pending.isNotEmpty() || room != confirmed) return
        if (advanceKey(room) != key || room.closed || !room.playing || room.leader != me) return
        cancelAdvanceTimer = null
        advancedKey = key
        val plan = armed(room)
        if (plan == null) op(RoomOp.Next)
        else sendBlend(room, RoomBlendCommand.Finish(plan.id), repeat = true)
    }

    /** Предложить трек лидеру и диджеям (состояние комнаты не меняет). */
    suspend fun suggest(ref: String) {
        val id = roomId ?: return
        val source = visit()
        try {
            deps.send(RoomWire.suggest(id, ref))
            if (current(source)) say(t("Предложение отправлено"))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (current(source)) say(failText(error))
        }
    }

    /** Предложение разобрано: в очередь (если могу) или просто убрать. */
    fun resolveSuggestion(suggestion: RoomSuggestion, toQueue: Boolean) {
        _suggestions.update { list -> list.filter { it != suggestion } }
        if (toQueue) op(RoomOp.QueueAdd(suggestion.ref))
    }

    fun nameOf(username: String): String {
        val name = _room.value?.members?.firstOrNull { it.username == username }?.displayName
        return if (!name.isNullOrEmpty()) name else username
    }

    // --- треды очереди

    /** Карточка трека: кэш, потом сервис. */
    suspend fun track(ref: String): Track? {
        _tracks.value[ref]?.let { return it }
        val found = deps.fetchTracks(listOf(ref)).withTitles()
        remember(found)
        return found[ref]
    }

    private fun Map<String, Track>.withTitles(): Map<String, Track> = filterValues { it.title.isNotEmpty() }

    private fun remember(found: Map<String, Track>) {
        if (found.isEmpty()) return
        _tracks.update { it + found }
        scheduleAdvance() // могла прийти длительность играющего трека
    }

    /** Недостающие карточки очереди — пачками: из кэша, остальное у сервиса (плеер ждёт их через [track]). */
    private suspend fun fillTracks(refs: List<String>) {
        val seen = mutableSetOf<String>()
        val need = refs.filter { _tracks.value[it] == null && it !in asking && seen.add(it) }
        if (need.isEmpty()) return
        asking.addAll(need)
        try {
            for (chunk in need.chunked(FILL_CHUNK)) remember(deps.fetchTracks(chunk).withTitles())
        } finally {
            asking.removeAll(need.toSet())
        }
    }

    companion object {
        /** Предсказание держится не дольше: сервер молчит (`noop` без ответа) — возвращаем снимок сервера. */
        const val PREDICT_TTL_MS = 3000L

        /** Запасной опрос REST, пока экран открыт. */
        const val POLL_MS = 15_000L

        /** Вошли по приглашению, а сервер молчит (`room.state` / `room.error` нет) — не ждём вечно. */
        const val JOIN_TTL_MS = 8000L
        const val TOAST_MS = 8000L
        private const val PING_GAP_MS = 250L
        private const val SUGGESTIONS_MAX = 20
        private const val FILL_CHUNK = 20

        /** Сколько мест в комнате: решает подписка хоста. Свою знаем, чужую — только по тому, что уже сидит больше `free`. */
        fun roomCapacity(limit: RoomLimit, memberCount: Int, hostIsMeAndDeep: Boolean): Int =
            if (hostIsMeAndDeep || memberCount > limit.free) limit.deep else limit.free

        private val retryableJoinErrors = setOf("incompatible", "password_required", "entry_paused")

        /** Коды ошибок комнат, у которых есть свой текст. */
        private val knownCodes = setOf(
            "forbidden", "full", "already_open", "not_allowed", "closed", "not_member", "bad_index", "no_user", "not_found",
            "self", "too_many", "no_live", "signed_out", "stale", "bad_speed",
        ) + retryableJoinErrors

        /** Код ошибки сервера или ядра → текст без технических кодов. */
        fun roomErrorText(code: String): String = when (code) {
            "forbidden" -> t("У этой роли нет на это прав")
            "full" -> t("В комнате нет мест")
            "already_open" -> t("У тебя уже есть открытая комната — закрой её или выйди")
            "not_allowed" -> t("Этого человека нельзя позвать: он не в друзьях или закрыл приглашения")
            "closed" -> t("Комната закрыта")
            "stale" -> t("Очередь изменилась. Проверь её перед отправкой.")
            "password_required" -> t("Нужен пароль комнаты")
            "entry_paused" -> t("Ведущий приостановил вход в комнату. Попробуй позже.")
            "incompatible" -> t("Для общей скорости всем участникам нужно обновить Sonar")
            "late" -> t("До конца трека слишком мало времени для сведения.")
            "bad_plan", "not_ready", "busy" -> t("Сведение доступно, когда все участники подключены и поддерживают переход.")
            "bad_speed" -> t("Допустимая скорость от 0,50× до 2,00× с шагом 0,01×")
            "not_member" -> t("Ты не в комнате")
            "bad_index" -> t("Так нельзя: этот трек играет или очередь кончилась")
            "no_user" -> t("Этого участника уже нет в комнате")
            "not_found" -> t("Не нашлось: комнаты или человека нет")
            "self" -> t("Себя звать не нужно")
            "too_many" -> t("Столько людей сразу позвать нельзя")
            "no_live" -> t("Нет связи с сервером — комната подключится, когда она появится")
            "signed_out" -> t("Нужно войти в аккаунт")
            else -> t("Не получилось: попробуй ещё раз")
        }

        /** Ошибка запроса → текст для тоста: код комнат — его текст, сеть и офлайн — готовое сообщение клиента. */
        fun failText(error: Throwable): String {
            val api = error as? ApiError ?: return roomErrorText("")
            if (api.code in knownCodes || api.message.isEmpty()) return roomErrorText(api.code)
            return if (api.code.startsWith("banned") || api.code == ApiError.BANNED_CODE) roomErrorText("") else api.text()
        }
    }
}
