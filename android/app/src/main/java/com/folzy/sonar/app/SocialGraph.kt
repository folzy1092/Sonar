package com.folzy.sonar.app

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.community.CommunityStore
import com.folzy.sonar.core.community.GroupsCache
import com.folzy.sonar.core.community.GroupsStore
import com.folzy.sonar.core.dm.LiveConnector
import com.folzy.sonar.core.dm.OkHttpLiveConnector
import com.folzy.sonar.core.dm.DMLive
import com.folzy.sonar.core.dm.LiveWiring
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.rooms.RoomFollower
import com.folzy.sonar.core.rooms.RoomLive
import com.folzy.sonar.core.rooms.RoomLiveDepsLive
import com.folzy.sonar.core.rooms.RoomToast
import com.folzy.sonar.core.rooms.RoomTracks
import com.folzy.sonar.core.social.ApiFriends
import com.folzy.sonar.core.social.ApiInbox
import com.folzy.sonar.core.social.CollabClient
import com.folzy.sonar.core.social.FriendsStore
import com.folzy.sonar.core.social.InboxStore
import com.folzy.sonar.core.storage.LibraryStore
import com.folzy.sonar.playback.PlaybackService
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Всё, что про людей: друзья, входящие, совместные плейлисты, личные сообщения (с сокетом `/api/live`), «Сообщество» и
 * групповые чаты. Вынесено из `SonarApp`, чтобы тот не рос; хранилища создаются лениво, как и раньше — по первому обращению.
 * Данные приложения берёт лямбдами: аккаунт и клиент сервера создаются в `SonarApp` тоже лениво.
 */
class SocialGraph(
    private val api: () -> ApiClient,
    private val scope: CoroutineScope,
    private val filesDir: File,
    private val hasSession: () -> Boolean,
    private val sessionToken: () -> String?,
    private val username: () -> String?,
    private val baseUrl: () -> String?,
    private val syncNow: suspend () -> Unit,
    /** Процесс уже на переднем плане в момент создания сокета ЛС (вход после запуска окна). */
    private val startsInForeground: () -> Boolean,
    private val log: (String) -> Unit,
    /** Ядро сервисов: карточки треков комнат, которых нет на телефоне. */
    private val music: () -> MusicCore,
    /** Медиатека: Любимые — первый источник карточек для комнат. */
    private val library: () -> LibraryStore,
    /** Очередь плеера — второй источник карточек для комнат. */
    private val playerQueue: () -> List<Track> = { PlaybackService.state.value.queue },
    /** Главный поток: `RoomLive` однопоточный, а хуки сокета приходят с потока OkHttp. */
    private val mainScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    /** Плеер-«ведомый» комнаты (`RoomPlayback` поверх сервиса) — ставит `SonarApp`; в тестах нет. */
    private val roomFollower: (RoomLive) -> RoomFollower? = { null },
    private val ownerGeneration: () -> Long = { 0L },
    private val connector: LiveConnector = OkHttpLiveConnector,
    private val offline: StateFlow<Boolean> = OfflineFlag.state,
    private val notifyReactions: () -> Boolean = { true },
) {
    @Volatile
    private var appInForeground = false

    /** Друзья и заявки (A9): запросы — общий клиент; без входа и в офлайне тихо пусто. */
    val friends: FriendsStore by lazy {
        FriendsStore(
            ApiFriends(api()), isOffline = { offline.value }, hasSession = hasSession, ownerGeneration = ownerGeneration,
            onContactChanged = { contactChanged(it, fromSocket = false) },
        )
    }

    /**
     * Входящие от друзей (A9): реакции и предложения. Опрос раз в минуту сюда не включён — его запускает экран или жизненный
     * цикл ([syncInboxPolling]), иначе сервер решит, что приложение слушает, и перестанет слать реакции в Telegram.
     * `notify.reactions` на Android пока без настройки (A7) — по умолчанию включено, как на ПК и iPhone.
     */
    val inbox: InboxStore by lazy {
        InboxStore(
            ApiInbox(api()),
            notifyReactions = notifyReactions,
            isOffline = { offline.value },
            hasSession = hasSession,
            myUsername = {
                val server = baseUrl().orEmpty()
                val name = username().orEmpty()
                "${ownerGeneration()}:${server.length}:$server:${name.length}:$name"
            },
            resolveTrack = { ref -> music().sharedTrack(ref) },
        )
    }

    /** Совместные плейлисты: позвать друга, выйти (состав и треки приезжают синком). */
    val collab: CollabClient by lazy { CollabClient(api(), hasSession = hasSession, syncNow = syncNow) }

    /**
     * «Сообщество» (A9): таблица «Слушатели» и популярные плейлисты; без входа и в офлайне загрузка тихо ничего не делает.
     * Сброс при выходе — [resetCommunity].
     */
    val community: CommunityStore by lazy {
        CommunityStore(api(), isOffline = { offline.value }, hasSession = hasSession, myUsername = { username().orEmpty() })
    }

    /** Групповые чаты «Общий», «Deep» (A9): список с кэшем на диске, ленты, отправка. Живые `group.*` — через [dm]. */
    val groups: GroupsStore by lazy {
        GroupsStore(
            api(),
            GroupsCache(File(filesDir, GroupsCache.FILE_NAME)),
            isOffline = { offline.value },
            hasSession = hasSession,
            myUsername = { username().orEmpty() },
        )
    }

    /**
     * Личные сообщения (A9): треды, ленты, живые события `/api/live` и опрос. Цикл идёт, пока вошли и приложение на переднем
     * плане (`dm.start` / `stopAndForget` — через `SessionHooks`, передний план — [dmForeground]). Сокет создаётся не раньше
     * первого входа, а процесс к тому времени уже мог выйти на передний план — берём его состояние сейчас.
     * Групповые чаты и входящие друзей подключены к сокету через `LiveWiring` (`group.*` → `groups.receive`,
     * `inbox.item` → `inbox.receive`, опрос без сокета → `groups.pollOpenChat`), как `DMStore.handle` на iPhone.
     */
    private val dmDelegate = lazy {
        DMLive(
            api = api(),
            scope = scope,
            me = username,
            token = sessionToken,
            baseUrl = baseUrl,
            startsInForeground = startsInForeground(),
            connector = connector,
            offline = offline,
            log = log,
            ownerGeneration = ownerGeneration,
            onContactChanged = { contactChanged(it, fromSocket = true) },
        ).also {
            it.hooks = LiveWiring(
                onGroup = groups::receive,
                onInbox = inbox::receive,
                pollOpenChat = groups::pollOpenChat,
                onRoom = { frame ->
                    val owner = ownerGeneration()
                    mainScope.launch { if (owner == ownerGeneration()) rooms.receive(frame) }
                },
                onOpened = {
                    val owner = ownerGeneration()
                    mainScope.launch { if (owner == ownerGeneration()) rooms.onConnected() }
                },
                roomsCreated = { roomsDelegate.isInitialized() },
            )
        }
    }
    val dm: DMLive by dmDelegate

    private val roomDeps: RoomLiveDepsLive by lazy {
        RoomLiveDepsLive(
            api = api,
            sessionToken = sessionToken,
            sessionGeneration = ownerGeneration,
            offline = { offline.value },
            dm = { dm },
            scope = mainScope,
            username = username,
            hasSession = hasSession,
            knownTracks = { library().liked.value + playerQueue() },
            serviceTracks = { refs -> RoomTracks.fromServices(music(), refs) },
        )
    }

    /**
     * Комнаты совместного прослушивания (К2): REST и сокет `/api/live` через [dm] (`room.*` и `pong` приходят из `LiveWiring`
     * на главном потоке, открытие сокета — `onConnected`). Создаются по первому обращению (экран комнат, приглашение): сокет
     * и кадры `LiveWiring` им шлёт, только когда они уже есть. Плеер-«ведомый» — [roomFollower] от `SonarApp`. Офлайн или выход
     * из аккаунта забывают комнату сразу (`syncUsable`), как `DMStore.disconnect` на iPhone.
     */
    private val roomsDelegate = lazy {
        RoomLive(roomDeps, mainScope).also { live ->
            live.follower = roomFollower(live)
            live.openHook = { roomOpenHook?.invoke() }
            mainScope.launch { offline.collect { live.syncUsable() } }
            // созданы, когда сокет уже открыт (первый экран комнат, приглашение), — `onLiveOpen` мы пропустили: часы и список сейчас
            mainScope.launch { if (dm.connected.value) live.onConnected() }
        }
    }
    val rooms: RoomLive by roomsDelegate

    /** Комнаты уже созданы (хук и сокет ничего не создают заранее). */
    internal val roomsCreated: Boolean get() = roomsDelegate.isInitialized()

    /**
     * «Войти» в тосте приглашения открывает экран комнат: хук ставит корень при запуске, а лежит он здесь, чтобы не
     * создавать [rooms] (они ходят на сервер) ради одной лямбды; `RoomLive.openHook` зовёт его при создании.
     */
    @Volatile
    var roomOpenHook: (() -> Unit)? = null

    /** Снять [hook], только если он всё ещё текущий (по ссылке): новый корень мог уже поставить свой. Зовётся с главного потока. */
    fun clearRoomOpenHook(hook: () -> Unit) {
        if (roomOpenHook === hook) roomOpenHook = null
    }

    /** Последний тост комнат («зовёт тебя в комнату», ошибки); показывает его корень (`RoomToastHost`) и закрывает через [dismissRoomToast]. */
    val roomToasts: StateFlow<RoomToast?> get() = roomDeps.toasts

    fun dismissRoomToast(id: Long) = roomDeps.dismissToast(id)

    /** Сокет и локальное подтверждение могут прийти в любом порядке. Изменившееся хранилище
     * уже очистило свой кеш. Не ждём завершения одного запроса, чтобы снять остальные действия. */
    private fun contactChanged(peer: String, fromSocket: Boolean) {
        val owner = ownerGeneration()
        if (fromSocket) friends.contactChanged(peer)
        else if (dmDelegate.isInitialized()) dm.contactChanged(peer)
        inbox.contactChanged(peer)
        fun current() = owner == ownerGeneration() && hasSession() && !offline.value
        mainScope.launch {
            if (current() && roomsCreated) {
                roomDeps.toasts.value?.takeIf { it.actions.isNotEmpty() }?.let { roomDeps.dismissToast(it.id) }
                rooms.contactChanged(peer)
            }
        }
        scope.launch { if (current()) friends.refresh() }
        scope.launch { if (current()) friends.loadNow() }
        scope.launch { if (current()) inbox.load() }
    }

    /** Вышли из аккаунта: друзья и входящие прошлого пользователя уходят. */
    fun resetSocial() {
        friends.reset()
        inbox.reset()
        if (roomsDelegate.isInitialized()) mainScope.launch { rooms.syncUsable() }
        // `reset` остановил опрос входящих; приложение на переднем плане — он нужен и без входа (запросы сами молчат)
        syncInboxPolling()
    }

    fun resetCommunity() {
        community.reset()
        groups.reset()
    }

    /** Процесс вышел на передний план или ушёл с него (не окно): от этого зависит опрос входящих. */
    fun appForeground(on: Boolean) {
        appInForeground = on
        syncInboxPolling()
    }

    /** Сокет ЛС: на переднем плане — идёт, в фоне закрыт. Уход в фон не создаёт `DMLive`, если его ещё не было. */
    fun dmForeground(on: Boolean) {
        if (on) dm.setForeground(true) else if (dmDelegate.isInitialized()) dm.setForeground(false)
    }

    /**
     * Опрос входящих `GET /inbox` раз в минуту — на всё приложение, как `InboxStore.startPolling` в `SonarApp.swift` iPhone:
     * идёт, пока Sonar на переднем плане и не офлайн; в фоне и в офлайне стоит. Иначе сервер решит, что приложение не
     * слушает, и пошлёт реакции в Telegram. Без входа запрос сам ничего не делает (`InboxStore.available`).
     */
    @Synchronized
    fun syncInboxPolling() {
        if (appInForeground && !offline.value) inbox.startPolling(scope) else inbox.stopPolling()
    }
}
