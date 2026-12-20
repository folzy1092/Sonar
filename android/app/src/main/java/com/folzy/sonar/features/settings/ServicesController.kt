package com.folzy.sonar.features.settings

import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.ServiceAccount
import com.folzy.sonar.core.providers.ServiceErrorText
import com.folzy.sonar.core.providers.SoundCloud
import com.folzy.sonar.core.providers.SoundCloudCreds
import com.folzy.sonar.core.providers.SoundCloudManualInput
import com.folzy.sonar.core.providers.connectSpotify
import com.folzy.sonar.core.providers.disconnectSpotify
import com.folzy.sonar.core.providers.YandexLogin
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// Состояние и действия экрана «Сервисы» (`@State` из `ServicesView.swift`): подключение SoundCloud, Яндекса, YouTube Music и Spotify, вход по коду,
// «Другой аккаунт», «Отключить». Без Android и Compose: всё, что трогает ядро, идёт через `ServicesBackend`.

/** Где вход в Яндекс по коду. */
sealed interface YandexStep {
    data object Idle : YandexStep

    /** Просим у Яндекса код. */
    data object Starting : YandexStep

    /** Код на экране, ждём подтверждения на ya.ru/device. */
    data class Code(val code: YandexLogin.DeviceCode) : YandexStep

    /** Токен получен, проверяем аккаунт. */
    data object Connecting : YandexStep
}

data class ServicesState(
    /** Сервис, с которым сейчас что-то делаем: кнопки на время выключены. */
    val busy: Service? = null,
    /** Текст последней ошибки, уже на языке интерфейса. */
    val error: String? = null,
    /** SoundCloud отверг сохранённый вход — вместо «Подключено» «Вход устарел» и «Войти заново». */
    val soundCloudStale: Boolean = false,
    val soundCloudLoginOpen: Boolean = false,
    /** Токен, который SoundCloud уже не принимает, — окно входа его не возьмёт. */
    val staleToken: String? = null,
    val yandex: YandexStep = YandexStep.Idle,
    /** Окно входа Google для YouTube Music открыто. */
    val youTubeLoginOpen: Boolean = false,
    /** Spotify не в `Service`, поэтому у него свой флаг «занят» и окно входа. */
    val spotifyBusy: Boolean = false,
    /** Окно входа Spotify открыто. */
    val spotifyLoginOpen: Boolean = false,
    /** Ошибка ручного входа показывается только в его карточке. */
    val manualSoundCloudError: String? = null,
) {
    /** Что-то подключается: кнопки всех сервисов на это время выключены. */
    val anyBusy: Boolean get() = busy != null || spotifyBusy
}

/** Всё, что экран берёт у ядра и у WebView. Подмена нужна тестам. */
interface ServicesBackend {
    val status: StateFlow<MusicCore.Status>

    suspend fun connectSoundCloud(creds: SoundCloudCreds): ServiceAccount

    suspend fun connectYandex(token: String): ServiceAccount

    /** Cookie music.youtube.com (из окна входа или вставленный) → проверка аккаунта → хранилище секретов. */
    suspend fun connectYouTube(cookie: String): ServiceAccount

    /** `sp_dc` (из окна входа или вставленный: `sp_dc=…`, вся строка Cookie) → проверка профилем → хранилище секретов. */
    suspend fun connectSpotify(spDc: String): ServiceAccount

    /** Публичный client_id с soundcloud.com — к нему добавляется токен из окна входа. */
    suspend fun publicClientId(): String

    suspend fun soundCloudSignedIn(): Boolean

    fun soundCloudToken(): String?

    fun disconnect(service: Service)

    fun disconnectSpotify()

    /** «Отключить» SoundCloud — забываем и вход на сайте, иначе следующее окно входа сразу возьмёт его. */
    fun forgetSoundCloudSession()

    suspend fun yandexStart(deviceId: String): YandexLogin.DeviceCode

    suspend fun yandexWaitToken(code: YandexLogin.DeviceCode): String
}

/** После входа в окне SoundCloud: публичный client_id с сайта + токен из cookie → подключение. */
suspend fun ServicesBackend.connectSoundCloudWithToken(token: String): ServiceAccount =
    connectSoundCloud(SoundCloudCreds(clientId = publicClientId(), oauthToken = token))

/** Бэкенд на настоящем ядре и WebView. */
class MusicServices(private val music: MusicCore) : ServicesBackend {
    override val status: StateFlow<MusicCore.Status> get() = music.status

    override suspend fun connectSoundCloud(creds: SoundCloudCreds) = music.connectSoundCloud(creds)

    override suspend fun connectYandex(token: String) = music.connectYandex(token)

    override suspend fun connectYouTube(cookie: String) = music.connectYouTube(cookie)

    override suspend fun connectSpotify(spDc: String) = music.connectSpotify(spDc)

    override suspend fun publicClientId() = SoundCloud.publicClientId()

    override suspend fun soundCloudSignedIn() = music.soundCloudSignedIn()

    override fun soundCloudToken() = music.soundCloudToken()

    override fun disconnect(service: Service) = music.disconnect(service)

    override fun disconnectSpotify() = music.disconnectSpotify()

    override fun forgetSoundCloudSession() = SoundCloudWeb.forget()

    override suspend fun yandexStart(deviceId: String) = YandexLogin.start(deviceId)

    override suspend fun yandexWaitToken(code: YandexLogin.DeviceCode) = YandexLogin.waitToken(code)
}

class ServicesController(
    private val scope: CoroutineScope,
    private val backend: ServicesBackend,
    private val isOffline: () -> Boolean,
    private val deviceId: () -> String,
    /** Ошибка → причина человеческим языком (`ServiceErrorText`); `null` вместо сервиса — Spotify. */
    private val describe: (Throwable, Service?) -> String = { error, service -> ServiceErrorText.text(error, service) },
    private val starterEvent: (String) -> ((Boolean) -> Unit) = { { _ -> } },
) {
    private val mutable = MutableStateFlow(ServicesState())
    val state: StateFlow<ServicesState> = mutable.asStateFlow()

    private var yandexJob: Job? = null
    private val webAttempt = mutableMapOf<String,(Boolean) -> Unit>()

    private val busy: Boolean get() = mutable.value.anyBusy

    /** «Подключено» — только если SoundCloud правда принимает вход (а не просто ключи сохранены). */
    suspend fun refresh() {
        if (isOffline() || backend.status.value.soundCloud == null) return
        val signedIn = backend.soundCloudSignedIn()
        mutable.update { it.copy(soundCloudStale = !signedIn) }
    }

    // SoundCloud

    /** Окно входа SoundCloud; в офлайне не открываем (WebView ходит в сеть мимо сторожа). */
    fun openSoundCloudLogin() {
        if (isOffline() || busy) return
        webAttempt["sc"] = starterEvent("sc")
        mutable.update { it.copy(error = null, staleToken = backend.soundCloudToken(), soundCloudLoginOpen = true) }
    }

    fun closeSoundCloudLogin() {
        webAttempt.remove("sc")
        mutable.update { it.copy(soundCloudLoginOpen = false) }
    }

    /** Окно входа отдало `oauth_token`. */
    fun soundCloudTokenReceived(token: String) {
        val auth = webAttempt.remove("sc") ?: return
        closeSoundCloudLogin()
        connect(Service.Soundcloud, report = auth) { backend.connectSoundCloudWithToken(token) }
    }

    /** Свои ключи: client_id и, если есть, OAuth-токен. */
    fun connectSoundCloud(clientId: String, oauthToken: String) {
        if (busy || isOffline()) return
        val error = SoundCloudManualInput.error(clientId, oauthToken)
        if (error != null) {
            mutable.update { it.copy(manualSoundCloudError = t(error), error = null) }
            return
        }
        val token = oauthToken.trim().ifEmpty { null }
        connect(Service.Soundcloud, confirmed = token != null, manualSoundCloud = true) {
            backend.connectSoundCloud(SoundCloudCreds(clientId.trim(), token))
        }
    }

    fun clearManualSoundCloudError() {
        if (mutable.value.manualSoundCloudError != null) mutable.update { it.copy(manualSoundCloudError = null) }
    }

    // Яндекс

    fun connectYandex(token: String) {
        connect(Service.Yandex) { backend.connectYandex(token) }
    }

    /** Код устройства → ya.ru/device → ждём подтверждения → токен → подключение. Отмена корутины — отмена входа. */
    fun startYandexLogin() {
        if (busy) return
        mutable.update { it.copy(error = null, busy = Service.Yandex, yandex = YandexStep.Starting) }
        val report = starterEvent("ym")
        yandexJob = scope.launch {
            try {
                val code = backend.yandexStart(deviceId())
                mutable.update { it.copy(yandex = YandexStep.Code(code)) }
                val token = backend.yandexWaitToken(code)
                mutable.update { it.copy(yandex = YandexStep.Connecting) }
                backend.connectYandex(token)
                report(true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutable.update { it.copy(error = describe(error, Service.Yandex)) }
            } finally {
                mutable.update { it.copy(busy = null, yandex = YandexStep.Idle) }
            }
        }
    }

    /** «Отмена» под кодом и закрытие экрана. */
    fun cancelYandexLogin() {
        yandexJob?.cancel()
    }

    // YouTube Music

    /** Окно входа Google; в офлайне не открываем (WebView ходит в сеть мимо сторожа). */
    fun openYouTubeLogin() {
        if (isOffline() || busy) return
        webAttempt["yt"] = starterEvent("yt")
        mutable.update { it.copy(error = null, youTubeLoginOpen = true) }
    }

    fun closeYouTubeLogin() {
        webAttempt.remove("yt")
        mutable.update { it.copy(youTubeLoginOpen = false) }
    }

    /** Окно входа отдало cookie music.youtube.com. */
    fun youTubeCookieReceived(cookie: String) {
        val auth = webAttempt.remove("yt") ?: return
        closeYouTubeLogin()
        connect(Service.Youtube, report = auth) { backend.connectYouTube(cookie) }
    }

    /** Cookie из окна входа или вставленный руками (если Google не пустил во встроенный браузер). */
    fun connectYouTube(cookie: String) {
        connect(Service.Youtube) { backend.connectYouTube(cookie) }
    }

    // Spotify

    /** Окно входа Spotify; в офлайне не открываем (WebView ходит в сеть мимо сторожа). */
    fun openSpotifyLogin() {
        if (isOffline() || busy) return
        webAttempt["sp"] = starterEvent("sp")
        mutable.update { it.copy(error = null, spotifyLoginOpen = true) }
    }

    fun closeSpotifyLogin() {
        webAttempt.remove("sp")
        mutable.update { it.copy(spotifyLoginOpen = false) }
    }

    /** Окно входа отдало `sp_dc`. */
    fun spotifyKeyReceived(spDc: String) {
        val auth = webAttempt.remove("sp") ?: return
        closeSpotifyLogin()
        connect(null, report = auth) { backend.connectSpotify(spDc) }
    }

    /** Ключ из окна входа или вставленный руками. */
    fun connectSpotify(spDc: String) {
        connect(null) { backend.connectSpotify(spDc) }
    }

    /** «Отключить» Spotify: ключ и токен забыты; окно входа стирает свой вход при закрытии. */
    fun disconnectSpotify() {
        val report = starterEvent("sp")
        backend.disconnectSpotify()
        report(false)
    }

    /** «Другой аккаунт» Spotify: отключить и сразу открыть вход. */
    fun switchSpotifyAccount() {
        if (busy || isOffline()) return
        mutable.update { it.copy(error = null) }
        disconnectSpotify()
        openSpotifyLogin()
    }

    // Общее

    /**
     * «Отключить»: сервис отключаем, вход на сайте SoundCloud стираем (у Яндекса окна нет — стирать нечего; окна YouTube и
     * Spotify стирают свой вход при закрытии).
     */
    fun disconnect(service: Service) {
        val report = starterEvent(service.id.raw)
        backend.disconnect(service)
        report(false)
        if (service == Service.Soundcloud) {
            backend.forgetSoundCloudSession()
            mutable.update { it.copy(soundCloudStale = false, staleToken = null) }
        }
    }

    /** «Отключить» по id реестра: Spotify — своим действием, остальные — через [disconnect]. */
    fun disconnect(id: ServiceID) {
        val service = Service.fromId(id)
        if (service != null) disconnect(service) else if (id == ServiceID.Sp) disconnectSpotify()
    }

    /** «Другой аккаунт» и «Войти заново»: отключить, стереть и сразу открыть вход. */
    fun switchAccount(service: Service) {
        if (busy || isOffline()) return
        mutable.update { it.copy(error = null) }
        disconnect(service)
        when (service) {
            Service.Soundcloud -> openSoundCloudLogin()
            Service.Yandex -> startYandexLogin()
            Service.Youtube -> openYouTubeLogin()
        }
    }

    /** [service] — `null` для Spotify: его «занят» — отдельный флаг. */
    private fun connect(service: Service?, confirmed: Boolean = true, report: ((Boolean) -> Unit)? = null, manualSoundCloud: Boolean = false, action: suspend () -> Unit) {
        if (busy) return
        mutable.update { it.copy(busy = service, spotifyBusy = service == null, error = null, manualSoundCloudError = null) }
        val emit = report ?: starterEvent(service?.id?.raw ?: "sp")
        scope.launch {
            try {
                action()
                if (confirmed) emit(true)
                if (service == Service.Soundcloud) mutable.update { it.copy(soundCloudStale = false, staleToken = null) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (manualSoundCloud) {
                    // Не выводим сырые тексты исключений HTTP/заголовков в форме с секретом.
                    val reason = ServiceErrorText.line(error, Service.Soundcloud, ServiceErrorText.Subject.List)
                    val message = if (reason.key in ServiceErrorText.ALL_KEYS && reason.key != ServiceErrorText.GENERIC) {
                        t(reason.key, reason.params)
                    } else {
                        t("Не удалось подключить SoundCloud. Проверь client_id и токен и попробуй снова.")
                    }
                    mutable.update { it.copy(manualSoundCloudError = message) }
                } else {
                    mutable.update { it.copy(error = describe(error, service)) }
                }
            } finally {
                mutable.update { it.copy(busy = null, spotifyBusy = false) }
            }
        }
    }
}
