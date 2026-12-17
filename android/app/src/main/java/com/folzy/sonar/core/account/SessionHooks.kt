package com.folzy.sonar.core.account

import com.folzy.sonar.core.dm.DMSwitch
import com.folzy.sonar.core.share.ShareLinks

// Что приложение включает и выключает, когда аккаунт Sonar входит и выходит (`AccountStore.events`): «сейчас играет» на
// сервер (`NowPushGate`), обмен входами в сервисы (`CredentialSyncer`), музыка при блокировке. На iPhone те же подписки
// на вход и выход живут в самих `NowPush` и `CredentialSync`; здесь — одним классом, чтобы проверять без Android.
// Синк медиатеки (`core/sync`, `SyncService`) поднимается при входе и выключается при выходе — через [SyncSwitch].

/** Включатель обмена входами: в приложении — `CredentialSyncer` (`SonarApp.credentialSwitch`), в тестах — подставной. */
interface CredentialSwitch {
    /** Запустить цикл обмена (повторный вызов ничего не делает). */
    fun start()

    /** Вошли новым входом: прошлые неудачи ни о чём не говорят, обмен — сразу. */
    fun signedIn()

    /** Вышли: цикл остановить. */
    fun signedOut()
}

/** Включатель синка медиатеки: в приложении — `SyncService` (`SonarApp.syncSwitch`), в тестах — подставной. */
interface SyncSwitch {
    /** Поднять синк (вход, восстановленная сессия); повторный вызов ничего не ломает. */
    fun start()

    /** Вышли: остановить синк и забыть журнал (другой аккаунт — чистое слияние), данные на телефоне остаются. */
    fun stopAndForget()

    companion object {
        /** Синка нет (тесты без него). */
        val None: SyncSwitch = object : SyncSwitch {
            override fun start() = Unit

            override fun stopAndForget() = Unit
        }
    }
}

class SessionHooks(
    /** `SessionVault.deviceId` — читается при входе, а не при создании (хранилище на диске). */
    private val deviceId: () -> String,
    /** Отправка `PUT /player/state`. */
    private val send: suspend (NowPush.State) -> Unit,
    private val credentials: CredentialSwitch,
    /** Заблокированный аккаунт — музыку остановить. */
    private val stopPlayback: () -> Unit,
    private val sync: SyncSwitch = SyncSwitch.None,
    /** Выход — текст песни прошлого пользователя убрать с экрана (`LyricsStore.reset`). */
    private val resetLyrics: () -> Unit = {},
    /** Выход — друзья, заявки и входящие прошлого пользователя убрать (`FriendsStore.reset`, `InboxStore.reset`). */
    private val resetSocial: () -> Unit = {},
    /** Личные сообщения: вход — живые события и опрос, выход — закрыть сокет и забыть ленты (`DMLive`). */
    private val dm: DMSwitch = DMSwitch.None,
    /** Выход — таблица «Слушатели», плейлисты «Сообщества», групповые чаты и их кэш на диске (`CommunityStore.reset`, `GroupsStore.reset`). */
    private val resetCommunity: () -> Unit = {},
    /** Выход — очередь плеера и снимки очереди на диске прежнего пользователя не должны достаться следующему (`SonarApp.forgetPlayback`). */
    private val resetPlayback: () -> Unit = {},
    /** Вход из «без аккаунта»: очередь остаётся и дальше пишется под id нового пользователя; снимок `local` стирается (`SonarApp.adoptPlayback`). */
    private val adoptPlayback: () -> Unit = {},
) {
    /** Аккаунт, под которым сейчас играем; null — без входа (или сессия ещё не поднята). */
    @Volatile
    private var activeAccount: String? = null

    fun handle(event: SessionEvent) {
        when (event) {
            is SessionEvent.SignedIn -> signedIn(event)
            is SessionEvent.SignedOut -> signedOut(event)
        }
    }

    private fun signedIn(event: SessionEvent.SignedIn) {
        // другой пользователь без выхода между ними — очередь прежнего не достаётся новому; из «без входа» — очередь остаётся
        when (AccountSwitch.decide(activeAccount, event.user.id)) {
            AccountSwitch.Action.ERASE -> resetPlayback()
            // восстановленная сессия при запуске — очередь ещё не поднята, переписывать нечего
            AccountSwitch.Action.ADOPT -> if (!event.restored) adoptPlayback()
            AccountSwitch.Action.KEEP -> Unit
        }
        activeAccount = event.user.id
        NowPushGate.deviceId = deviceId()
        NowPushGate.sender = send
        credentials.start()
        // восстановленная сессия (запуск): цикл сам начинает с обмена; новый вход — сброс неудач и обмен вне очереди
        if (!event.restored) credentials.signedIn()
        sync.start()
        dm.start()
    }

    private fun signedOut(event: SessionEvent.SignedOut) {
        activeAccount = null
        NowPushGate.sender = null
        NowPushGate.deviceId = null
        // сокет прошлого аккаунта — первым: иначе его события лягут в только что очищенные сторы
        dm.stopAndForget()
        credentials.signedOut()
        sync.stopAndForget()
        ShareLinks.shared.clearCodes()
        resetLyrics()
        resetSocial()
        resetCommunity()
        resetPlayback()
        // блокировка — музыку остановить без условий (играет, грузится или стоит на паузе — стоп всегда безопасен)
        if (event.ban != null) stopPlayback()
    }

    companion object {
        /** `PUT /player/state` через общий клиент; отказ — [NowPushHttpError], по нему `NowPusher` решает, повторять ли. */
        fun nowPushSender(client: ApiClient): suspend (NowPush.State) -> Unit = { state ->
            try {
                client.call("PUT", "player/state", ApiClient.encode(NowPush.State.serializer(), state))
            } catch (error: ApiError) {
                throw NowPushHttpError(error.status, error.code, error.message, error.detail)
            }
        }
    }
}
