package com.folzy.sonar.app

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.community.CommunityStore
import com.folzy.sonar.core.community.GroupsCache
import com.folzy.sonar.core.community.GroupsStore
import com.folzy.sonar.core.dm.DMLive
import com.folzy.sonar.core.dm.LiveWiring
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.social.ApiFriends
import com.folzy.sonar.core.social.ApiInbox
import com.folzy.sonar.core.social.CollabClient
import com.folzy.sonar.core.social.FriendsStore
import com.folzy.sonar.core.social.InboxStore
import java.io.File
import kotlinx.coroutines.CoroutineScope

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
) {
    @Volatile
    private var appInForeground = false

    /** Друзья и заявки (A9): запросы — общий клиент; без входа и в офлайне тихо пусто. */
    val friends: FriendsStore by lazy {
        FriendsStore(ApiFriends(api()), isOffline = { OfflineFlag.isOn }, hasSession = hasSession)
    }

    /**
     * Входящие от друзей (A9): реакции и предложения. Опрос раз в минуту сюда не включён — его запускает экран или жизненный
     * цикл ([syncInboxPolling]), иначе сервер решит, что приложение слушает, и перестанет слать реакции в Telegram.
     * `notify.reactions` на Android пока без настройки (A7) — по умолчанию включено, как на ПК и iPhone.
     */
    val inbox: InboxStore by lazy {
        InboxStore(
            ApiInbox(api()),
            isOffline = { OfflineFlag.isOn },
            hasSession = hasSession,
            myUsername = { username().orEmpty() },
        )
    }

    /** Совместные плейлисты: позвать друга, выйти (состав и треки приезжают синком). */
    val collab: CollabClient by lazy { CollabClient(api(), hasSession = hasSession, syncNow = syncNow) }

    /**
     * «Сообщество» (A9): таблица «Слушатели» и популярные плейлисты; без входа и в офлайне загрузка тихо ничего не делает.
     * Сброс при выходе — [resetCommunity].
     */
    val community: CommunityStore by lazy {
        CommunityStore(api(), isOffline = { OfflineFlag.isOn }, hasSession = hasSession, myUsername = { username().orEmpty() })
    }

    /** Групповые чаты «Общий», «Deep», «Новости» (A9): список с кэшем на диске, ленты, отправка. Живые `group.*` — через [dm]. */
    val groups: GroupsStore by lazy {
        GroupsStore(
            api(),
            GroupsCache(File(filesDir, GroupsCache.FILE_NAME)),
            isOffline = { OfflineFlag.isOn },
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
            log = log,
        ).also {
            it.hooks = LiveWiring(
                onGroup = groups::receive,
                onInbox = inbox::receive,
                pollOpenChat = groups::pollOpenChat,
            )
        }
    }
    val dm: DMLive by dmDelegate

    /** Вышли из аккаунта: друзья и входящие прошлого пользователя уходят. */
    fun resetSocial() {
        friends.reset()
        inbox.reset()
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
        if (appInForeground && !OfflineFlag.isOn) inbox.startPolling(scope) else inbox.stopPolling()
    }
}
