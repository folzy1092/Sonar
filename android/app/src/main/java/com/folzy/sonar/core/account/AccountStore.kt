package com.folzy.sonar.core.account

import com.folzy.sonar.core.onboarding.OnboardingHooks
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

// Аккаунт Sonar на телефоне — порт `ios/Sonar/Core/Account/AccountStore.swift`: вход логином и паролем, регистрация,
// вход быстрой ссылкой (бот или другое устройство), подтверждение чужого входа, профиль и устройства.
//
// Вход обязателен (решение владельца 2026-11-26, как на ПК и iPhone): `gateRequired` — сервер включён, отвечает на `/health`
// (`checkServer`), а входа нет; тогда UI закрывает приложение воротами входа. Сервер лёг или офлайн-режим — ворот нет,
// приложение работает без аккаунта. Сервер выключен (`enabled() == false`) — ни одного запроса, ворот нет.
// **Условие ворот и правило «401 / бан → выход» — общие для ПК, iPhone и Android: менять во всех местах.**
//
// Сессия одна и долгоживущая, refresh-токена нет: 401 или `account_banned` стирает её `ApiClient` и зовёт `sessionEnded`
// (SonarApp подключает его к `onSessionEnded` клиента). Заблокированный аккаунт — состояние `Banned` со сроком и причиной;
// `SessionEvent.SignedOut(ban)` с `ban != null` — остановить музыку.
//
// Потоки: состояние можно трогать с любого потока (ответы сервера приходят не с главного).

/** Что показать вместо аккаунта. `ServerOff` — только пока не вошли: вошедшему выключенный сервер не стирает профиль. */
sealed interface AccountState {
    data object SignedOut : AccountState

    /** Идёт вход или регистрация логином и паролем. */
    data object SigningIn : AccountState

    data class SignedIn(val user: AccountUser) : AccountState

    /** Сервер ответил `account_banned` на вход или на запрос с сессией; входом в другой аккаунт сбрасывается. */
    data class Banned(val info: BanInfo) : AccountState

    data object ServerOff : AccountState
}

/**
 * Вошли / вышли — на это подписываются `NowPush`, `CredentialSync` и синк. Событие уходит только тем, кто уже подписан
 * (без повтора для опоздавших): опоздавший читает `AccountStore.state`.
 */
sealed interface SessionEvent {
    /** `restored` — сессия поднята с диска при запуске (`start`), а не новым входом. */
    data class SignedIn(val user: AccountUser, val restored: Boolean = false) : SessionEvent

    /** Сессии больше нет: выход, 401, завершили с другого устройства или заблокировали (`ban != null`). */
    data class SignedOut(val ban: BanInfo? = null) : SessionEvent
}

class AccountStore(
    private val vault: SessionVault,
    private val api: AccountAPI,
    /** Описание этого устройства для сервера по его постоянному id (`DeviceInfo.current`). */
    private val device: (deviceId: String) -> JsonObject,
    /** Включён ли сервер (настройка `server.enabled` и адрес заданы). Выключен — ни одного запроса. */
    private val enabled: () -> Boolean = { true },
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
    private val now: () -> Long = System::currentTimeMillis,
    /**
     * Поток первого запуска: метка «создан здесь» при регистрации и сброс при выходе. Провайдер, а не сам объект: стор потока
     * читает аккаунт, а аккаунт — стор потока; обращение случается уже при регистрации или выходе, когда оба созданы.
     */
    private val onboarding: () -> OnboardingHooks = { OnboardingHooks.None },
    /**
     * Свежий профиль с сервера (успешный `/me`, вход) или `null` при выходе: так обновления запоминают `build_channels`
     * аккаунта на устройстве (docs/UPDATE_CHANNELS.md) и стирают их выходом.
     */
    private val onProfile: (AccountUser?) -> Unit = {},
    /** Before publishing a new session, even if a fresh login has the same account id. Never runs for a routine /me. */
    private val onSessionBoundary: () -> Unit = {},
    private val detailedCheck: (suspend () -> String)? = null,
    private val selectLocalSettings: (String?) -> Unit = {},
) {
    private data class Core(
        val user: AccountUser? = null,
        val banned: BanInfo? = null,
        val signingIn: Boolean = false,
        val reachable: Boolean = false,
        val healthHint: String? = null,
        val healthChecked: Boolean = false,
        val healthChecking: Boolean = false,
    )

    private val lock = Any()
    private var core = Core(user = vault.token?.let { vault.user(AccountUser.serializer()) })

    private val _state = MutableStateFlow<AccountState>(AccountState.SignedOut)
    private val _reachable = MutableStateFlow(false)
    private var healthGeneration = 0L // guarded by lock
    private val _healthHint = MutableStateFlow<String?>(null)
    val healthHint: StateFlow<String?> = _healthHint.asStateFlow()
    private val _healthChecked = MutableStateFlow(false)
    val healthChecked: StateFlow<Boolean> = _healthChecked.asStateFlow()
    private val _healthChecking = MutableStateFlow(false)
    val healthChecking: StateFlow<Boolean> = _healthChecking.asStateFlow()
    private val _gateRequired = MutableStateFlow(false)
    private val _devices = MutableStateFlow<List<AccountDevice>>(emptyList())
    private val _pendingApproval = MutableStateFlow<String?>(null)
    private val _events = MutableSharedFlow<SessionEvent>(extraBufferCapacity = EVENT_BUFFER)

    // Process-only ownership boundary. Unlike comparing IDs at completion, it also detects A → logout → A.
    private val _ownerGeneration = MutableStateFlow(0L)
    val ownerGeneration: StateFlow<Long> = _ownerGeneration.asStateFlow()

    /** Commit a small synchronous local edit, or skip it if the account changed before the click was handled. */
    internal fun <T> withCurrentOwner(generation: Long, edit: () -> T): T? = synchronized(lock) {
        if (generation == _ownerGeneration.value) edit() else null
    }

    internal fun sessionForOwner(generation: Long, userId: String): String? = withCurrentOwner(generation) {
        if (core.user?.id == userId && enabled()) vault.tokenFor(userId) else null
    }

    val state: StateFlow<AccountState> = _state.asStateFlow()

    /** Сервер ответил на `/health` при последней проверке (`checkServer`). */
    val reachable: StateFlow<Boolean> = _reachable.asStateFlow()

    /** Ворота входа: сервер включён и отвечает, а входа нет. */
    val gateRequired: StateFlow<Boolean> = _gateRequired.asStateFlow()

    /** Вход / выход — для `NowPush`, `CredentialSync`, синка. */
    val events: SharedFlow<SessionEvent> = _events.asSharedFlow()

    /** Устройства аккаунта, это — первым (после [loadDevices]). */
    val devices: StateFlow<List<AccountDevice>> = _devices.asStateFlow()

    /** Код быстрой ссылки, открытой на этом устройстве (`sonar://auth/<code>`) — показать окно подтверждения. */
    val pendingApproval: StateFlow<String?> = _pendingApproval.asStateFlow()

    val user: AccountUser? get() = synchronized(lock) { core.user }
    val signedIn: Boolean get() = user != null

    /** Токен для синка и других клиентов API (`null` — не вошли или сервер выключен). */
    val sessionToken: String? get() = if (enabled()) vault.token else null

    val deviceId: String get() = vault.deviceId

    val currentDevice: AccountDevice? get() = _devices.value.firstOrNull { it.current }

    init {
        publish()
    }

    /** Можно ли сейчас выходить на других устройствах (своя сессия старше 24 ч). */
    fun canRevokeOthers(nowMs: Long = now()): Boolean {
        val current = currentDevice ?: return false
        return DeviceRules.canRevokeOthers(current.createdAt, nowMs)
    }

    /** Настройка сервера поменялась — пересчитать состояние и ворота. */
    fun refreshEnabled() {
        change {
            if (enabled()) it else {
                ++healthGeneration
                it.copy(reachable = false, healthHint = null, healthChecked = false, healthChecking = false)
            }
        }
    }

    private fun api(): AccountAPI {
        if (!enabled()) throw ApiError.serverOff
        return api
    }

    private fun descriptor(): JsonObject = device(vault.deviceId)

    // --- запуск и сервер

    /**
     * При запуске: спросить сервер, поднять сессию с диска (событие `SignedIn(restored = true)`), обновить `/me`, сообщить
     * серверу версию и имя устройства. Нет сети — не ошибка: профиль остаётся тем, что был на диске.
     */
    suspend fun start() {
        checkServer()
        if (!enabled()) return
        val restored = user
        if (restored != null) _events.tryEmit(SessionEvent.SignedIn(restored, restored = true))
        if (vault.token == null) return
        try {
            refreshMe()
        } catch (_: ApiError) {
            // сеть или сервер недоступны; 401 / бан уже обработал `sessionEnded`
        }
        val refreshed = user
        if (restored == null && refreshed != null) _events.tryEmit(SessionEvent.SignedIn(refreshed, restored = true))
        reportLaunch()
    }

    /** Спросить сервер, жив ли он: ворота входа встают только тогда (при запуске, на возврате в приложение, после офлайна). */
    suspend fun checkServer(detailed: Boolean = false) {
        val generation = synchronized(lock) {
            ++healthGeneration
            core = core.copy(healthChecking = true)
            publish()
            healthGeneration
        }
        try {
            if (detailed && detailedCheck != null && enabled()) {
                val result = detailedCheck.invoke()
                val alive = result == com.folzy.sonar.core.net.SonarNetworkCheck.ONLINE
                change { if (generation == healthGeneration) it.copy(reachable = alive, healthHint = result.takeUnless { alive }, healthChecked = true) else it }
                return
            }
            val error = if (enabled()) api.healthFailure() else ApiError.serverOff
            val hint = when (error?.kind) {
                ApiError.Kind.NETWORK, ApiError.Kind.SERVER_OFF -> error.message
                ApiError.Kind.SERVER -> ApiError.SERVER_RESPONSE_HINT
                else -> null // A 4xx or malformed reply is not a network diagnosis.
            }
            change { if (generation == healthGeneration) it.copy(reachable = error == null, healthHint = hint, healthChecked = true) else it }
        } finally {
            change { if (generation == healthGeneration) it.copy(healthChecking = false) else it }
        }
    }

    // --- вход

    suspend fun login(login: String, password: String) {
        entering { api().login(login, password, descriptor()) }
    }

    suspend fun register(login: String, password: String) {
        val problem = AccountValidation.loginProblem(login) ?: AccountValidation.passwordProblem(password)
        if (problem != null) throw ApiError(400, "invalid", problem)
        // метка «создан здесь» — до запроса: иначе поток первого запуска выберет шаг раньше, чем придёт ответ
        val flow = onboarding()
        flow.markCreatedHere()
        try {
            entering { api().register(login, password, descriptor()) }
        } catch (error: Throwable) {
            flow.unmarkCreatedHere()
            throw error
        }
    }

    /** Вход или регистрация: заблокированному сервер отвечает `account_banned` — запоминаем срок и причину для ворот. */
    private suspend fun entering(work: suspend () -> AuthResult) {
        change { it.copy(signingIn = true) }
        try {
            signedIn(work())
        } catch (error: ApiError) {
            val ban = BanInfo.from(error) ?: throw error
            change { it.copy(banned = ban) }
            throw ApiError(error.status, error.code, "Учётная запись заблокирована", until = error.until, reason = error.reason)
        } finally {
            change { it.copy(signingIn = false) }
        }
    }

    /** Быстрая ссылка для входа этого устройства: показать её (бот / QR), потом [waitForLink]. */
    suspend fun createLoginLink(): AuthLink = api().createLink(descriptor())

    /** Ждать, пока ссылку подтвердят в боте или на другом устройстве. `Approved` — уже вошли; `Expired` — ссылка истекла. */
    suspend fun waitForLink(link: AuthLink): AuthLinkPoll.Status {
        val api = api()
        while (true) {
            currentCoroutineContext().ensureActive()
            if (now() > link.expiresAt) return AuthLinkPoll.Status.Expired
            // мобильная сеть теряет ответы: сбой одного опроса не конец ожидания — пробуем снова, пока не истечёт ссылка
            val poll = lenient { api.pollLink(link.code) }
            if (poll == null) {
                delay(pollIntervalMs)
                continue
            }
            when (poll.status) {
                AuthLinkPoll.Status.Pending, AuthLinkPoll.Status.Unknown -> delay(pollIntervalMs)
                AuthLinkPoll.Status.Approved -> {
                    val session = poll.session
                    val account = poll.user
                    if (session == null || account == null) throw ApiError.badResponse
                    signedIn(AuthResult(session, account))
                    return AuthLinkPoll.Status.Approved
                }
                AuthLinkPoll.Status.Rejected, AuthLinkPoll.Status.Expired -> return poll.status
            }
        }
    }

    /**
     * Один опрос по ненадёжной сети: сбой сети (`network`), 429 и 5xx (сервер перезапускается) — `null`, «повтори позже»;
     * остальное (отказ сервера, 401, бан) — ошибка.
     */
    private suspend fun <T> lenient(work: suspend () -> T): T? = try {
        work()
    } catch (error: ApiError) {
        if (error.code == ApiError.NETWORK_CODE || error.status == 429 || error.status >= 500) null else throw error
    }

    suspend fun logout() {
        val (generation, session) = synchronized(lock) { ownerGeneration.value to vault.token }
        try {
            if (session != null) api().logout(session)
        } catch (_: ApiError) {
            // При недоступном сервере локальный выход всё равно возможен.
        }
        synchronized(lock) {
            if (ownerGeneration.value == generation && vault.token == session) signedOut()
        }
    }

    private fun signedIn(result: AuthResult) = synchronized(lock) {
        if (user?.id != result.user.id) com.folzy.sonar.Actions.clear()
        vault.save(result.session, result.user, AccountUser.serializer())
        // ожидание первого обмена — до «вошёл»: поток первого запуска читает его, как только увидит вход (не из асинхронного сборщика событий)
        onboarding().beginFirstSync()
        change(newSession = true) { it.copy(user = result.user, banned = null, signingIn = false) }
        onProfile(result.user)
        _events.tryEmit(SessionEvent.SignedIn(result.user))
        Unit
    }

    /** Сессия закончилась (выход, 401, завершили с другого устройства). */
    fun signedOut() {
        end(ban = null)
    }

    /**
     * Сервер сказал, что сессии больше нет: 401 — отозвана, 403 `account_banned` — заблокирован (запоминаем срок и причину).
     * `ApiClient` зовёт это сам через `onSessionEnded`; он уже стёр сессию в `SessionVault`.
     */
    fun sessionEnded(error: ApiError) {
        synchronized(lock) {
            // Новый вход мог завершиться между очисткой vault и доставкой события из ApiClient.
            if (vault.token == null) end(ban = BanInfo.from(error))
        }
    }

    private fun end(ban: BanInfo?) = synchronized(lock) {
        com.folzy.sonar.Actions.clear()
        vault.clear()
        val before = change(newSession = true) { it.copy(user = null, banned = ban ?: it.banned) }
        onProfile(null)
        onboarding().reset()
        _devices.value = emptyList()
        _pendingApproval.value = null
        // `logout` после 401 и `sessionEnded` — одно и то же завершение: событие одно
        if (before.user != null || ban != null) _events.tryEmit(SessionEvent.SignedOut(ban))
        Unit
    }

    // --- подтверждение чужого входа (BOT.md §3)

    /** Сервер включён (настройка и адрес): выключен — ссылка `sonar://auth/…` молча игнорируется, как на iPhone. */
    val serverEnabled: Boolean get() = enabled()

    /** `sonar://auth/<code>` открыт здесь: `true` — показать окно подтверждения (только если вошли). `false` — «Войди в Sonar, чтобы подтвердить вход». */
    fun handleAuthLink(rawCode: String): Boolean {
        val code = rawCode.trim('/', ' ')
        if (!enabled() || code.isEmpty() || !signedIn) return false
        _pendingApproval.value = code
        return true
    }

    /** Закрыть окно подтверждения без ответа серверу (не загрузилось, «Отклонить» не дошло): iPhone пишет `pendingApproval = nil`. */
    fun dismissApproval() {
        _pendingApproval.value = null
    }

    suspend fun linkInfo(code: String): AuthLinkInfo = api().linkInfo(code)

    suspend fun approve(code: String) {
        api().approveLink(code)
        _pendingApproval.value = null
    }

    suspend fun reject(code: String) {
        api().rejectLink(code)
        _pendingApproval.value = null
    }

    // --- профиль, безопасность

    suspend fun refreshMe() {
        val request = api()
        val (generation, session, base) = synchronized(lock) {
            Triple(ownerGeneration.value, vault.token ?: return, request.currentBase())
        }
        val me = request.meForSession(session)
        // Совпадения ID недостаточно при выходе и повторном входе в тот же профиль.
        withCurrentOwner(generation) {
            if (!enabled() || request.currentBase() != base || vault.token != session) return@withCurrentOwner
            vault.saveUser(me, AccountUser.serializer())
            change { it.copy(user = me) }
            onProfile(me)
        }
    }

    internal suspend fun editProfile(generation: Long, id: String, username: String?, name: String?): AccountUser {
        val request = api()
        val base = request.currentBase()
        val session = sessionForOwner(generation, id) ?: throw ApiError.serverOff
        val updated = request.editProfile(session, username, name)
        if (updated.id != id) throw ApiError.badResponse
        return withCurrentOwner(generation) {
            if (request.currentBase() != base || !enabled() || vault.token != session) throw ApiError.serverOff
            vault.saveUser(updated, AccountUser.serializer())
            change { it.copy(user = updated) }
            onProfile(updated)
            updated
        } ?: throw ApiError.serverOff
    }

    suspend fun changePassword(old: String?, new: String) {
        val problem = AccountValidation.passwordProblem(new)
        if (problem != null) throw ApiError(400, "invalid", problem)
        api().changePassword(old, new)
        updateUser { if (it.hasPassword) it else it.copy(hasPassword = true) }
    }

    /** Привязать Telegram: ссылка в бота (открыть через [open]), затем ждать подтверждения. `true` — привязан. */
    suspend fun linkTelegram(open: (String) -> Unit): Boolean {
        val api = api()
        val start = api.startTelegramLink()
        open(start.link)
        while (true) {
            currentCoroutineContext().ensureActive()
            if (now() > start.expiresAt) return false
            val poll = lenient { api.telegramPoll(start.requestId) }
            if (poll == null) {
                delay(pollIntervalMs)
                continue
            }
            when (poll.status) {
                AuthLinkPoll.Status.Pending, AuthLinkPoll.Status.Unknown -> delay(pollIntervalMs)
                AuthLinkPoll.Status.Approved -> {
                    refreshMe()
                    return true
                }
                AuthLinkPoll.Status.Rejected, AuthLinkPoll.Status.Expired -> return false
            }
        }
    }

    suspend fun unlinkTelegram() {
        api().unlinkTelegram()
        updateUser { it.copy(telegram = null) }
    }

    private fun updateUser(transform: (AccountUser) -> AccountUser) {
        change { core -> core.copy(user = core.user?.let(transform)) }
        user?.let { vault.saveUser(it, AccountUser.serializer()) }
    }

    // --- устройства

    suspend fun loadDevices() {
        val generation = ownerGeneration.value
        val devices = DeviceRules.sorted(api().devices())
        withCurrentOwner(generation) { _devices.value = devices }
    }

    suspend fun renameDevice(id: String, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        val updated = api().renameDevice(id, trimmed.take(DEVICE_NAME_MAX))
        _devices.value = _devices.value.map { if (it.id == id) updated else it }
    }

    /** Выйти на устройстве. Своё — это обычный выход. */
    suspend fun revokeDevice(id: String) {
        if (_devices.value.firstOrNull { it.id == id }?.current == true) {
            logout()
            return
        }
        api().revokeDevice(id)
        _devices.value = _devices.value.filterNot { it.id == id }
    }

    // --- ключ API и вебхуки (Интеграции)

    internal suspend fun integrationKeyForOwner(method: String, generation: Long): ApiKeyInfo {
        val session = withCurrentOwner(generation) { if (enabled()) core.user?.id?.let { vault.tokenFor(it) } else null }
            ?: throw kotlinx.coroutines.CancellationException("Account changed")
        return api().integrationKeyForSession(method, session)
    }

    suspend fun apiKey(): ApiKeyInfo = api().apiKey()

    suspend fun newApiKey(): ApiKeyInfo = api().newApiKey()

    suspend fun deleteApiKey() = api().deleteApiKey()

    suspend fun webhooks(): JsonElement = api().webhooks()

    suspend fun addWebhook(url: String, events: List<String>): JsonElement = api().addWebhook(url, events)

    suspend fun deleteWebhook(id: String) = api().deleteWebhook(id)

    suspend fun testWebhook(id: String): JsonElement = api().testWebhook(id)

    /** При каждом запуске (если вошли): сообщить серверу версию Sonar, ОС и имя устройства. */
    suspend fun reportLaunch() {
        if (!signedIn || !enabled()) return
        try {
            val me = api().reportDevice(descriptor())
            _devices.value = _devices.value.map { if (it.id == me.id) me else it }
        } catch (_: ApiError) {
            // не вышло — сообщим при следующем запуске
        }
    }

    // --- состояние

    /** Меняет состояние и публикует его; отдаёт состояние «до». */
    private fun change(newSession: Boolean = false, transform: (Core) -> Core): Core = synchronized(lock) {
        val before = core
        val next = transform(before)
        if (newSession || next.user?.id != before.user?.id) {
            _ownerGeneration.value += 1
            onSessionBoundary()
            selectLocalSettings(next.user?.id)
        }
        core = next
        publish()
        before
    }

    private fun publish() {
        val current = core
        val on = enabled()
        val user = current.user
        // режим «Тест Free» — только для того же подтверждённого Dev: выход, другой аккаунт или `/me` без dev — сброс
        FreeTestMode.sync(user)
        _state.value = when {
            user != null -> AccountState.SignedIn(user)
            !on -> AccountState.ServerOff
            current.signingIn -> AccountState.SigningIn
            current.banned != null -> AccountState.Banned(current.banned)
            else -> AccountState.SignedOut
        }
        _healthHint.value = if (on) current.healthHint else null
        _healthChecked.value = on && current.healthChecked
        _healthChecking.value = on && current.healthChecking
        _reachable.value = current.reachable
        _gateRequired.value = on && current.reachable && user == null
    }

    companion object {
        const val POLL_INTERVAL_MS = 2_000L
        private const val DEVICE_NAME_MAX = 48
        private const val EVENT_BUFFER = 16
    }
}
