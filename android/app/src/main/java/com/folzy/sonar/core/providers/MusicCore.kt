package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.core.model.SearchResults
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServicePlaylist
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.model.bool
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.storage.SecretStore
import com.folzy.sonar.core.storage.SecretStoreException
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response

// Общее ядро сервисов — порт `ios/Sonar/Core/Providers/MusicCore.swift` (на ПК — `windows/src-tauri/src/services.rs`).
// **Правила менять во всех местах: iOS, Windows, Android.** Ключи (в хранилище секретов), поиск, ссылки на поток с кэшем,
// страницы исполнителя / альбома / плейлиста. Экраны и плеер ходят в сервисы только через него. В сервисы ходит сам телефон,
// со своего IP. Сеть — только через `Http`.
// Не перенесено: YouTube Music и Spotify (A9) — места помечены «A9», кода нет; «Поделиться» и «Релизы» (`MusicCore+Share/Releases/Shared`); `CredentialSync` (A4);
// `downloadSource` (скачивание, вместе с резервом).
// Резервный сервис — `MusicCoreFallback.kt` (`playable`, `playSources`); его состояние (замены, пары ref → ref, настройки) —
// `FallbackState`, одно поле `fallbackState`.
// Вызовы SoundCloud с починкой ключей и тихий вход — в `SoundCloudSession.kt` (вынесено, чтобы файл не рос).
// Актор Swift здесь — класс: состояние под одним замком (`lock`, короткие секции без приостановки), сетевые вызовы идут
// мимо замка — как реентерабельный актор: пока один запрос ждёт сеть, остальные работают.

/** Токен Яндекс Музыки `y0_…`. */
@Serializable
data class YandexCreds(val token: String)

/** Подключённый сервис: ключи и аккаунт. В хранилище — одним JSON на сервис (как `ServiceVault` на iPhone). */
@Serializable
data class StoredService<Creds>(val creds: Creds, val account: ServiceAccount)

/** Что нашлось по ссылке из строки поиска. */
sealed interface LinkItem {
    data class FoundTrack(val track: Track) : LinkItem

    data class FoundAlbum(val album: Album) : LinkItem

    data class FoundArtist(val artist: Artist) : LinkItem

    data class FoundPlaylist(val playlist: ServicePlaylist) : LinkItem
}

/** Страница исполнителя: шапка, популярные треки, альбомы и синглы. */
data class ArtistPage(val artist: Artist, val tracks: List<Track>, val albums: List<Album>)

/** Альбом или релиз с треками. */
data class AlbumPage(val album: Album, val tracks: List<Track>)

/** Плейлист сервиса с треками. */
data class PlaylistContents(val head: ServicePlaylist, val tracks: List<Track>)

/** Журнал сбоев (`CrashLog` на iPhone): строки без значений ключей. Приложение подставит свой, по умолчанию — никуда. */
interface Journal {
    fun note(text: String)

    fun warn(text: String)

    companion object {
        val None: Journal = object : Journal {
            override fun note(text: String) = Unit

            override fun warn(text: String) = Unit
        }
    }
}

/**
 * Как ядро создаёт клиентов сервисов и ходит за чужими ключами. Подмена нужна тестам (MockWebServer вместо настоящих
 * адресов); приложение берёт значения по умолчанию.
 */
class ServiceClients(
    val soundCloud: (SoundCloudCreds) -> SoundCloud = { SoundCloud(it.clientId, it.oauthToken) },
    val yandex: (String) -> Yandex = { Yandex(it) },
    /** Публичный client_id с soundcloud.com. */
    val publicClientId: suspend () -> String = { SoundCloud.publicClientId() },
    /** Куда привёл переход по адресу (короткие ссылки SoundCloud). */
    val landedUrl: suspend (String) -> String = { followRedirects(it) },
)

private const val REDIRECT_TIMEOUT_SECONDS = 15L

/**
 * Адрес, на который привёл переход по `url`: тело страницы не читаем — хватает заголовков (как `bytes.task.cancel()` на iPhone).
 * Клиент — общий `Http.client` (сторож офлайна первым в цепочке).
 */
internal suspend fun followRedirects(url: String): String = suspendCancellableCoroutine { continuation ->
    val call = Http.client.newCall(Http.get(url, headers = mapOf("User-Agent" to Http.DESKTOP_AGENT)))
    call.timeout().timeout(REDIRECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    continuation.invokeOnCancellation { call.cancel() }
    call.enqueue(
        object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val landed = response.request.url.toString()
                response.close()
                continuation.resumeWith(Result.success(landed))
            }
        },
    )
}

class MusicCore(
    private val secrets: SecretStore,
    private val clients: ServiceClients = ServiceClients(),
    /** Вход SoundCloud с сервера Sonar (`GET /services/credentials`, шаг починки перед плашкой); нет входа в аккаунт, сервера или сети — null. Подставит A4. */
    private val serverCreds: suspend () -> SoundCloudCreds? = { null },
    internal val journal: Journal = Journal.None,
    private val clockMs: () -> Long = System::currentTimeMillis,
    /** Где читаем и пишем секреты: Keystore медленный, на главном потоке ему не место. Тесты подставляют `Unconfined`. */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Подключённые аккаунты — для экрана «Сервисы» (YouTube Music добавит A9). */
    data class Status(val soundCloud: ServiceAccount? = null, val yandex: ServiceAccount? = null)

    private val lock = Any()

    /** Тихие входы и чужие ожидания живут в своей области: отмена вызвавшего запроса не должна рвать вход, на который ждут остальные. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Вход читается с диска на `ioDispatcher` (Keystore) — до конца чтения поля пусты, `status` пустой; запросы ждут `loaded`.
    private var soundCloud: StoredService<SoundCloudCreds>? = null
    private var yandex: StoredService<YandexCreds>? = null

    /** Сервисы, которые уже отключили или подключили до конца чтения: прочитанное с диска их не перезапишет. */
    private val touched = mutableSetOf<Service>()
    private val loaded = CompletableDeferred<Unit>()

    private val session = SoundCloudSession(
        host = object : SoundCloudHost {
            override fun stored() = locked { soundCloud }

            override suspend fun replaceCreds(creds: SoundCloudCreds): Boolean {
                val account = locked { soundCloud?.account } ?: return false
                val stored = StoredService(creds, account)
                saveStored(Service.Soundcloud, SoundCloudCreds.serializer(), stored)
                locked {
                    soundCloud = stored
                    streams.clear()
                    publishStatus()
                }
                return true
            }
        },
        clients = clients,
        serverCreds = serverCreds,
        journal = journal,
        clockMs = clockMs,
        secrets = secrets,
        scope = scope,
        io = ioDispatcher,
        onReloginNeeded = { reloginNeededFlow.tryEmit(Unit) },
    )

    /** Сырой JSON треков SoundCloud — в нём варианты потока. */
    private val soundCloudRaw = HashMap<String, JsonElement>()
    private val streams = HashMap<String, Pair<StreamSource, Long>>()

    /** Состояние резерва: что играет вместо трека, найденные пары ref → ref, настройки (`MusicCoreFallback.kt`). */
    internal val fallbackState = FallbackState()

    /** «Все треки» исполнителей, открытых последними. */
    private val artistTracksCache = HashMap<String, List<ArtistTrack>>()

    /** Потолок битрейта Яндекса (`audio.quality`): 192 / 256 / 320 / 1411 (FLAC). */
    private var maxKbps = Yandex.LOSSLESS_KBPS

    /** Трек SoundCloud играть с Яндекса, если там есть тот же (`audio.sc_via_yandex`): читает резерв (A2). */
    @Volatile
    var soundCloudViaYandex: Boolean = false
        private set

    private val statusFlow = MutableStateFlow(Status(soundCloud?.account, yandex?.account))
    private val reloginNeededFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Подключённые аккаунты; обновляется при входе, выходе и починке ключей. */
    val status: StateFlow<Status> = statusFlow.asStateFlow()

    /** «Ядро не починило ключи — показать плашку „Войди заново“» (`SoundCloudRepair.reloginNeeded` на iPhone). */
    val reloginNeeded: SharedFlow<Unit> = reloginNeededFlow.asSharedFlow()

    init {
        scope.launch(ioDispatcher) {
            try {
                val soundCloudStored = loadStored(Service.Soundcloud, SoundCloudCreds.serializer())
                val yandexStored = loadStored(Service.Yandex, YandexCreds.serializer())
                locked {
                    if (Service.Soundcloud !in touched) soundCloud = soundCloudStored
                    if (Service.Yandex !in touched) yandex = yandexStored
                    publishStatus()
                }
            } finally {
                loaded.complete(Unit)
            }
        }
    }

    private inline fun <R> locked(block: () -> R): R = synchronized(lock, block)

    private fun publishStatus() {
        statusFlow.value = Status(soundCloud?.account, yandex?.account)
    }

    // Хранилище ключей (`ServiceVault` на iPhone: один JSON на сервис)

    private fun vaultKey(service: Service) = "$VAULT_PREFIX${service.info.key}"

    /** Читает с диска (Keystore) — только на `ioDispatcher`. Битая запись — как будто её нет. */
    private fun <C> loadStored(service: Service, creds: KSerializer<C>): StoredService<C>? {
        val text = secrets.get(vaultKey(service)) ?: return null
        return try {
            SonarJson.decodeFromString(StoredService.serializer(creds), text)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private suspend fun <C> saveStored(service: Service, creds: KSerializer<C>, value: StoredService<C>) {
        val text = SonarJson.encodeToString(StoredService.serializer(creds), value)
        try {
            withContext(ioDispatcher) { secrets.put(vaultKey(service), text) }
        } catch (_: SecretStoreException) {
            throw ServiceError(SecretStoreException.MESSAGE)
        }
    }

    // Подключение

    /**
     * Потолок битрейта Яндекса, «SoundCloud через Яндекс» и настройки резерва (`youTubeHigh` добавит A9). `fallback` — null:
     * оставить прежние. Поменялись правила — прежние замены не годятся, следующий трек решит заново.
     */
    fun configure(maxKbps: Int, soundCloudViaYandex: Boolean, fallback: FallbackSettings? = null) {
        locked {
            if (maxKbps != this.maxKbps) streams.clear()
            this.maxKbps = maxKbps
        }
        val viaYandexChanged = soundCloudViaYandex != this.soundCloudViaYandex
        this.soundCloudViaYandex = soundCloudViaYandex
        fallbackState.configure(fallback, rulesChanged = viaYandexChanged)
    }

    suspend fun connectSoundCloud(creds: SoundCloudCreds): ServiceAccount {
        loaded.await()
        val clean = SoundCloudCreds(creds.clientId.trim(), creds.oauthToken?.trim()?.takeIf { it.isNotEmpty() })
        if (clean.clientId.length < MIN_CLIENT_ID) throw ServiceError("client_id SoundCloud — строка из 32 символов")
        val account = clients.soundCloud(clean).account()
        val stored = StoredService(clean, account)
        saveStored(Service.Soundcloud, SoundCloudCreds.serializer(), stored)
        locked {
            soundCloud = stored
            streams.clear()
            publishStatus()
        }
        session.reset()
        return account
    }

    suspend fun connectYandex(token: String): ServiceAccount {
        loaded.await()
        val clean = token.trim()
        if (clean.isEmpty()) throw ServiceError("Вставь токен Яндекс Музыки")
        val account = clients.yandex(clean).account()
        val stored = StoredService(YandexCreds(clean), account)
        saveStored(Service.Yandex, YandexCreds.serializer(), stored)
        locked {
            yandex = stored
            streams.clear()
            publishStatus()
        }
        return account
    }

    fun disconnect(service: Service) {
        locked {
            touched += service
            when (service) {
                Service.Soundcloud -> soundCloud = null
                Service.Yandex -> yandex = null
                Service.Youtube -> Unit // A9
            }
            secrets.remove(vaultKey(service))
            streams.clear()
            publishStatus()
        }
    }

    /**
     * Живой ли вход SoundCloud: профиль с починкой ключей (свежий client_id, тихий вход). false — только когда SoundCloud
     * отверг вход; без токена, без сети и при прочих ошибках — true (не пугаем зря).
     */
    suspend fun soundCloudSignedIn(): Boolean {
        loaded.await()
        if (locked { soundCloud?.creds?.oauthToken.isNullOrEmpty() }) return true
        return try {
            withSoundCloud { it.account() }
            true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            !(isAuthError(error) || session.isStale())
        }
    }

    /** Хук тихого входа SoundCloud и «Sonar на экране» — ставит приложение (скрытый WebView). */
    fun setSoundCloudRelogin(hook: suspend (String?) -> SoundCloudRepair.Silent, ready: suspend () -> Boolean) {
        session.setHook(hook, ready)
    }

    /** Токен входа SoundCloud, который сейчас сохранён (окно входа не берёт эту же устаревшую cookie). */
    fun soundCloudToken(): String? = locked { soundCloud?.creds?.oauthToken }

    val hasYandex: Boolean get() = locked { yandex != null }

    // Клиенты

    /**
     * Вызов SoundCloud с починкой ключей при 401/403: публичный client_id — берём свежий; свои ключи — свежий client_id,
     * тихий вход, вход с сервера, иначе плашка «Войди заново» (`SoundCloudSession`, `SoundCloudRepair`).
     */
    suspend fun <T> withSoundCloud(call: suspend (SoundCloud) -> T): T {
        loaded.await()
        return session.call(call)
    }

    /**
     * Sonar открыли: если вход SoundCloud не освежали больше `maxAgeMs`, тихо берём свежий `oauth_token` заранее — чтобы в
     * фоне он не протух (`SoundCloudSession.refreshIfOld`). Ошибки молча.
     */
    suspend fun refreshSoundCloudIfOld(maxAgeMs: Long = REFRESH_MAX_AGE_MS) {
        loaded.await()
        session.refreshIfOld(maxAgeMs)
    }

    /** Яндекс Музыка; не подключена — ошибка с подсказкой, куда идти. До конца чтения входа с диска — «не подключена». */
    fun yandexClient(): Yandex {
        val stored = locked { yandex } ?: throw ServiceError(YANDEX_NOT_CONNECTED)
        return clients.yandex(stored.creds.token)
    }

    private suspend fun yandex(): Yandex {
        loaded.await()
        return yandexClient()
    }

    /** Вход с диска прочитан — до этого `hasYandex` ещё «нет» (резерв решает, где искать, до первого запроса потока). */
    internal suspend fun ready() {
        loaded.await()
    }

    /** Забыть запомненную ссылку на поток `ref` (резерв: сломалась замена). */
    internal fun forgetStream(ref: String) {
        locked { streams.remove(ref) }
    }

    /** Сырой JSON трека SoundCloud, если он уже виден ядру (из поиска или потока). */
    internal fun cachedRaw(ref: String): JsonElement? = locked { soundCloudRaw[ref] }

    internal fun rememberRaw(ref: String, json: JsonElement) {
        locked {
            if (soundCloudRaw.size > RAW_LIMIT) soundCloudRaw.clear()
            soundCloudRaw[ref] = json
        }
    }

    /** Сырой JSON SoundCloud → модели; JSON запоминаем для потока. */
    fun keep(raw: List<JsonElement>): List<Track> = locked {
        if (soundCloudRaw.size > RAW_LIMIT) soundCloudRaw.clear()
        raw.mapNotNull { json ->
            SoundCloud.parseTrack(json)?.also { soundCloudRaw[it.ref] = json }
        }
    }

    // Поиск

    suspend fun search(query: String, service: Service, limit: Int = 30): List<Track> = when (service) {
        Service.Soundcloud -> keep(withSoundCloud { it.search(query, limit) }.map { it.json })
        Service.Yandex -> yandex().search(query, limit)
        Service.Youtube -> throw youTubeLater()
    }

    suspend fun searchMore(query: String, service: Service, limit: Int = 12): SearchResults = when (service) {
        Service.Soundcloud -> withSoundCloud { it.searchMore(query, limit) }
            .let { SearchResults(artists = it.artists, albums = it.albums, playlists = it.playlists) }
        Service.Yandex -> yandex().searchMore(query, limit)
            .let { SearchResults(artists = it.artists, albums = it.albums, playlists = it.playlists) }
        Service.Youtube -> throw youTubeLater()
    }

    /** Ссылка из строки поиска → что за ней. */
    suspend fun resolveLink(text: String): LinkItem {
        val link = ServiceLink.parse(text)
            ?: throw ServiceError("Это не ссылка на трек, альбом, артиста или плейлист музыкального сервиса")
        return when (link) {
            is ServiceLink.Ref -> resolveRef(link.ref)
            is ServiceLink.Apple -> throw ServiceError("Apple Music: перенос плейлиста по ссылке пока только на ПК")
            is ServiceLink.SoundCloudUrl -> resolveSoundCloud(link.url)
        }
    }

    /** Как `resolve_link` на ПК: альбом, исполнитель и плейлист — любого сервиса, трек — только Яндекса. */
    private suspend fun resolveRef(ref: String): LinkItem {
        val parts = ref.split(":", limit = 2)
        return when (parts[0]) {
            "ym" -> {
                val track = yandex().tracks(listOf(parts[1])).firstOrNull()
                    ?: throw ServiceError("Яндекс Музыка: трек не найден")
                LinkItem.FoundTrack(track)
            }
            "sp" -> throw ServiceError(SPOTIFY_TRACK_LINK)
            "yt" -> throw ServiceError(YOUTUBE_TRACK_LINK)
            "ymalb", "spalb", "ytalb" -> LinkItem.FoundAlbum(album(ref).album)
            "yma", "spa", "yta" -> LinkItem.FoundArtist(artist(ref).artist)
            else -> LinkItem.FoundPlaylist(playlist(ref).head)
        }
    }

    private suspend fun resolveSoundCloud(short: String): LinkItem {
        val url = expandedSoundCloud(short)
        val json = withSoundCloud { it.resolve(url) }
        val nothing = ServiceError("SoundCloud: по ссылке ничего не нашлось")
        return when (json["kind"].string) {
            "track" -> LinkItem.FoundTrack(keep(listOf(json)).firstOrNull() ?: throw nothing)
            "playlist" -> {
                val isAlbum = (json["set_type"].string ?: "") in ALBUM_SET_TYPES || json["is_album"].bool == true
                if (isAlbum) {
                    LinkItem.FoundAlbum(SoundCloud.parseAlbum(json) ?: throw nothing)
                } else {
                    LinkItem.FoundPlaylist(SoundCloud.parsePlaylist(json) ?: throw nothing)
                }
            }
            "user" -> LinkItem.FoundArtist(SoundCloud.parseArtist(json) ?: throw nothing)
            else -> throw nothing
        }
    }

    /**
     * Короткая `on.soundcloud.com/<код>` → адрес страницы: `/resolve` на неё отвечает 404 (раньше это читалось как «удалено»).
     * Остальные ссылки — как есть.
     */
    private suspend fun expandedSoundCloud(url: String): String {
        if (!ServiceLink.isShortSoundCloud(url)) return url
        return ServiceLink.expandedSoundCloud(clients.landedUrl(url))
            ?: throw ServiceError("SoundCloud: по ссылке ничего не нашлось")
    }

    /** Похожие на трек — для «Авто похожих» и волны. */
    suspend fun similar(ref: String, limit: Int = 20): List<Track> {
        val parts = ref.split(":", limit = 2)
        if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) return emptyList()
        return when (parts[0]) {
            "sc" -> keep(withSoundCloud { it.related(parts[1], limit) })
            "ym" -> yandex().similar(parts[1])
            else -> emptyList() // yt — A9
        }
    }

    // Страницы: исполнитель, альбом, плейлисты

    /** Страница исполнителя (`sca:` / `yma:`; `yta:` и `spa:` — A9): шапка, популярные треки, альбомы и синглы. */
    suspend fun artist(ref: String): ArtistPage {
        val (kind, id) = split(ref)
        return when (kind) {
            "sca" -> {
                val (user, top, albums) = withSoundCloud { client ->
                    coroutineScope {
                        val user = async { client.user(id) }
                        val top = async { attempt { client.topTracks(id, ARTIST_TOP) }.orEmpty() }
                        val albums = async { attempt { client.userAlbums(id) }.orEmpty() }
                        Triple(user.await(), top.await(), albums.await())
                    }
                }
                val artist = SoundCloud.parseArtist(user) ?: throw ServiceError("SoundCloud: исполнитель не найден")
                ArtistPage(artist, keep(top), albums)
            }
            "yma" -> yandex().artist(id).let { ArtistPage(it.artist, it.top, it.albums) }
            "yta", "spa" -> throw laterOnAndroid(kind)
            else -> throw ServiceError("Неизвестный исполнитель $ref")
        }
    }

    /** Альбом или релиз (`scalb:` / `ymalb:`; `ytalb:` и `spalb:` — A9) с треками. */
    suspend fun album(ref: String): AlbumPage {
        val (kind, id) = split(ref)
        return when (kind) {
            "scalb" -> {
                val page = withSoundCloud { it.playlist(id) }
                val album = SoundCloud.parseAlbum(page.head) ?: throw ServiceError("SoundCloud: альбом не найден")
                AlbumPage(album, keep(page.tracks))
            }
            "ymalb" -> yandex().album(id).let { AlbumPage(it.album, it.tracks) }
            "ytalb", "spalb" -> throw laterOnAndroid(kind)
            else -> throw ServiceError("Неизвестный альбом $ref")
        }
    }

    /** Популярные треки исполнителя — «знакомое» для волны и «Для вас». */
    suspend fun artistTop(ref: String, limit: Int): List<Track> {
        val (kind, id) = split(ref)
        return when (kind) {
            "sca" -> keep(withSoundCloud { it.topTracks(id, limit) })
            "yma" -> yandex().artist(id).top.take(limit)
            "yta", "spa" -> throw laterOnAndroid(kind)
            else -> throw ServiceError("Неизвестный исполнитель $ref")
        }
    }

    /** Репосты исполнителя — есть только у SoundCloud, у остальных сервисов пусто. */
    suspend fun artistReposts(ref: String, limit: Int): List<Track> {
        val (kind, id) = split(ref)
        if (kind != "sca") return emptyList()
        return keep(withSoundCloud { it.userReposts(id, limit) })
    }

    /** Альбомы и синглы исполнителя — для «Релизов». */
    suspend fun artistAlbums(ref: String): List<Album> {
        val (kind, id) = split(ref)
        return when (kind) {
            "sca" -> withSoundCloud { it.userAlbums(id) }
            "yma" -> yandex().artist(id).albums
            "yta", "spa" -> throw laterOnAndroid(kind)
            else -> throw ServiceError("Неизвестный исполнитель $ref")
        }
    }

    /** Новинки Яндекса; не подключён — пусто. */
    suspend fun newReleases(limit: Int): List<Album> {
        loaded.await()
        if (!hasYandex) return emptyList()
        return yandex().newReleases(limit)
    }

    /**
     * Свои плейлисты подключённых сервисов для Медиатеки: сначала SoundCloud (первым — «Лайки SoundCloud», нужен OAuth-токен),
     * потом Яндекс («Мне нравится» первым); YouTube Music и Spotify добавит A9. Ошибка одного сервиса не мешает другому.
     */
    suspend fun myPlaylists(): List<ServicePlaylist> {
        loaded.await()
        val out = mutableListOf<ServicePlaylist>()
        val sc = locked { soundCloud }
        val scUid = sc?.account?.uid
        if (sc != null && !sc.creds.oauthToken.isNullOrEmpty() && scUid != null) {
            out += ServicePlaylist("scpl:likes", SC_LIKES_TITLE, sc.account.name.orEmpty())
            out += attempt { withSoundCloud { it.userPlaylists(scUid) } }.orEmpty()
        }
        val ym = locked { yandex }
        val ymUid = ym?.account?.uid
        if (ym != null && ymUid != null) {
            out += ServicePlaylist("ympl:likes", YM_LIKES_TITLE, ym.account.name.orEmpty())
            val lists = attempt { clients.yandex(ym.creds.token).userPlaylists(ymUid) }.orEmpty()
            // «Мне нравится» в Яндексе — kind 3, он уже есть строкой выше; бывает и под другим kind — второй раз не показываем
            out += lists.filter { !it.ref.endsWith(":3") && it.title != YM_LIKES_TITLE }
        }
        return out
    }

    /**
     * Плейлист сервиса с треками: `scpl:<id>`, `scpl:likes`, `ympl:<uid>:<kind>`, `ympl:likes`
     * (`ytpl:` и `sppl:` — A9).
     */
    suspend fun playlist(ref: String): PlaylistContents {
        val (kind, id) = split(ref)
        return when {
            kind == "scpl" && id == "likes" -> scLikes(ref)
            kind == "scpl" -> {
                val page = withSoundCloud { it.playlist(id) }
                val head = SoundCloud.parsePlaylist(page.head) ?: throw ServiceError("SoundCloud: плейлист не найден")
                PlaylistContents(head, keep(page.tracks))
            }
            kind == "ympl" && id == "likes" -> yandexLikes(ref)
            kind == "ympl" -> {
                val ids = id.split(":").filter { it.isNotEmpty() }
                if (ids.size != 2) throw ServiceError("Неверная ссылка на плейлист")
                yandex().playlist(ids[0], ids[1]).let { PlaylistContents(it.head, it.tracks) }
            }
            kind == "ytpl" || kind == "sppl" -> throw laterOnAndroid(kind)
            else -> throw ServiceError("Неизвестный плейлист $ref")
        }
    }

    private suspend fun scLikes(ref: String): PlaylistContents {
        loaded.await()
        val stored = locked { soundCloud }
        val uid = stored?.account?.uid
        if (stored == null || stored.creds.oauthToken.isNullOrEmpty() || uid == null) {
            throw ServiceError("Для лайков SoundCloud нужен OAuth-токен — Профиль → Сервисы")
        }
        // через withSoundCloud: на 401 — свежий client_id и тихий вход, а не голая ошибка
        val tracks = keep(withSoundCloud { it.userLikes(uid, MAX_SERVICE_LIKES) })
        return PlaylistContents(
            ServicePlaylist(ref, SC_LIKES_TITLE, stored.account.name.orEmpty(), tracks.firstOrNull()?.coverUrl, tracks.size),
            tracks,
        )
    }

    private suspend fun yandexLikes(ref: String): PlaylistContents {
        loaded.await()
        val stored = locked { yandex }
        val uid = stored?.account?.uid ?: throw ServiceError(YANDEX_NOT_CONNECTED)
        val tracks = clients.yandex(stored.creds.token).likes(uid, MAX_SERVICE_LIKES)
        return PlaylistContents(
            ServicePlaylist(ref, YM_LIKES_TITLE, stored.account.name.orEmpty(), tracks.firstOrNull()?.coverUrl, tracks.size),
            tracks,
        )
    }

    // Поток

    /**
     * Свой поток трека `sc:123` / `ym:456` — без резерва (с ним — `playable` в `MusicCoreFallback.kt`). `fresh` — не брать из кэша (ссылка протухла).
     * `safe` — запасной путь, если поток не открылся: без FLAC (Яндекс — mp3 до 320). Не играет — `Unplayable` с причиной.
     * YouTube Music (`yt:`) — A9: пока «не играет», трек сыграет резервный сервис.
     */
    suspend fun stream(ref: String, fresh: Boolean = false, safe: Boolean = false): StreamSource {
        // Spotify на телефоне не играет — трек сыграет резервный сервис
        if (ServiceRegistry.serviceOf(ref) == ServiceID.Sp) throw Unplayable(FallbackReason.Premium, SPOTIFY_NEEDS_FALLBACK)
        rejectRetired(ref)
        val parts = ref.split(":", limit = 2)
        if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) throw ServiceError("Неверный трек $ref")
        if (!safe && !fresh) {
            val cached = locked { streams[ref] }
            if (cached != null && clockMs() - cached.second < STREAM_TTL_MS) return cached.first
        }
        val id = parts[1]
        val source = when (parts[0]) {
            "sc" -> soundCloudStream(ref, id, fresh = fresh || safe)
            "ym" -> yandex().stream(id, if (safe) minOf(locked { maxKbps }, SAFE_MAX_KBPS) else locked { maxKbps })
            "yt" -> throw Unplayable(FallbackReason.Unavailable, YOUTUBE_NOT_PLAYING)
            else -> if (safe) soundCloudStream(ref, id, fresh = true) else throw ServiceError("Неизвестный источник в $ref")
        }
        locked { streams[ref] = source to clockMs() }
        return source
    }

    /**
     * Поток SoundCloud. Только отрывок (`policy: SNIP`, обрезанный вариант) — `Unplayable` с превью: резерв найдёт полный
     * трек, а нет — сыграет отрывок.
     */
    private suspend fun soundCloudStream(ref: String, id: String, fresh: Boolean): StreamSource {
        val cached = if (fresh) null else locked { soundCloudRaw[ref] }
        val played: Pair<JsonElement, StreamSource> = try {
            withSoundCloud { client ->
                val json = cached ?: client.trackJson(id)
                json to client.stream(json)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (cached == null) throw error
            // в сохранённом JSON могла протухнуть track_authorization — берём трек заново
            val json = withSoundCloud { it.trackJson(id) }
            json to withSoundCloud { it.stream(json) }
        }
        locked { soundCloudRaw[ref] = played.first }
        if (SoundCloud.isSnippet(played.first)) {
            throw Unplayable(FallbackReason.Preview, "SoundCloud: доступен только отрывок", preview = played.second)
        }
        return played.second
    }

    // Исполнитель: все треки и похожие

    /**
     * Все треки исполнителя (до 1000), сначала самые прослушиваемые — порт `artist_tracks` ПК (SoundCloud, Яндекс). Последние
     * несколько — в памяти: страница исполнителя и «Все треки» не качают одно и то же дважды. `fresh` — «потянуть вниз»: мимо
     * памяти, результат заменяет запомненный (кэша `URLCache` на Android нет — `Http` ответы не копит).
     */
    suspend fun artistTracks(ref: String, fresh: Boolean = false): List<ArtistTrack> {
        if (!fresh) locked { artistTracksCache[ref] }?.let { return it }
        val (kind, id) = split(ref)
        val list = when (kind) {
            "sca" -> {
                val raw = withSoundCloud { it.allUserTracks(id, ARTIST_TRACKS_MAX) }
                // в `soundCloudRaw` не складываем: тысяча сырых ответов вытеснила бы JSON треков очереди
                popular(raw.mapNotNull { json -> SoundCloud.parseTrack(json)?.let { ArtistTrack(it, SoundCloud.releaseDate(json)) } })
            }
            "yma" -> yandex().artistTracks(id, ARTIST_TRACKS_MAX)
            else -> artist(ref).tracks.map { ArtistTrack(it, null) }
        }
        locked {
            if (artistTracksCache.size >= ARTIST_CACHE_LIMIT) artistTracksCache.clear()
            artistTracksCache[ref] = list
        }
        return list
    }

    /** Похожие исполнители от сервиса: Яндекс — `/artists/{id}/similar`, SoundCloud — `relatedartists`; у остальных — нет. */
    suspend fun similarArtists(ref: String): List<Artist> {
        val (kind, id) = runCatching { split(ref) }.getOrNull() ?: return emptyList()
        return when (kind) {
            "sca" -> attempt { withSoundCloud { it.relatedArtists(id) } }.orEmpty()
            "yma" -> attempt { yandex().similarArtists(id) }.orEmpty()
            else -> emptyList()
        }
    }

    companion object {
        /** Ссылки SoundCloud и Яндекса живут минуты — держим чуть меньше, при 403 берём заново. */
        const val STREAM_TTL_MS = 240_000L

        /** Лайков сервиса в плейлисте «Лайки» — не больше. */
        const val MAX_SERVICE_LIKES = 2000

        /** Сколько треков исполнителя тянем для «Все треки» — как ПК (`services.rs` `MAX`). */
        const val ARTIST_TRACKS_MAX = 1000

        private const val ARTIST_TOP = 10
        private const val ARTIST_CACHE_LIMIT = 4
        private const val RAW_LIMIT = 5000
        private const val MIN_CLIENT_ID = 20
        private const val SAFE_MAX_KBPS = 320
        private const val REFRESH_MAX_AGE_MS = 6 * 3600 * 1000L
        private const val VAULT_PREFIX = "service."
        private const val SC_LIKES_TITLE = "Лайки SoundCloud"
        private const val YM_LIKES_TITLE = "Мне нравится"
        private const val YANDEX_NOT_CONNECTED = "Яндекс Музыка не подключена — открой Профиль → Сервисы"
        private const val SPOTIFY_NEEDS_FALLBACK = "Spotify: нужен резервный сервис"
        private const val SPOTIFY_TRACK_LINK =
            "Spotify: ссылки на отдельные треки пока не открываются — вставь ссылку на плейлист или альбом"
        private const val YOUTUBE_TRACK_LINK =
            "YouTube Music: ссылки на отдельные треки пока не открываются — вставь ссылку на плейлист или альбом"
        private const val YOUTUBE_NOT_PLAYING = "YouTube Music на Android пока не играет"
        private val ALBUM_SET_TYPES = setOf("album", "ep", "single", "compilation")

        /** 401/403 — ключ не подошёл (публичный client_id SoundCloud время от времени меняется). */
        fun isAuthError(error: Throwable): Boolean = SoundCloudRepair.isAuthError(error)

        /** `audio.quality` → потолок битрейта Яндекса. По умолчанию — максимум (FLAC, если есть). */
        fun qualityKbps(value: String?): Int = when (value) {
            "low" -> 192
            "medium" -> 256
            "high" -> 320
            else -> Yandex.LOSSLESS_KBPS
        }

        /** Есть ли у сервиса полный список треков исполнителя («Все треки · N»): SoundCloud и Яндекс. */
        fun hasAllTracks(ref: String): Boolean = ref.startsWith("sca:") || ref.startsWith("yma:")

        /**
         * Убранный сервис (VK, 2026-11-25): старые ссылки разбираются, но не открываются — «нет на сервисе», поэтому трек
         * сыграет резервный сервис (как `retired` в `services.rs`).
         */
        fun retiredError(ref: String): Unplayable? {
            val id = ServiceRegistry.serviceOf(ref)?.takeIf { it in ServiceRegistry.retired } ?: return null
            return Unplayable(FallbackReason.Unavailable, "${ServiceRegistry.info(id).name} убрана из Sonar")
        }

        private fun rejectRetired(ref: String) {
            retiredError(ref)?.let { throw it }
        }

        private fun split(ref: String): Pair<String, String> {
            val parts = ref.split(":", limit = 2)
            if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) throw ServiceError("Неверная ссылка $ref")
            rejectRetired(ref)
            return parts[0] to parts[1]
        }

        private fun youTubeLater() = ServiceError("YouTube Music на Android появится позже")

        /** `yta:` / `ytalb:` / `ytpl:` (YouTube Music) и `spa:` / `spalb:` / `sppl:` (Spotify) — A9. */
        private fun laterOnAndroid(kind: String): ServiceError =
            if (kind.startsWith("yt")) youTubeLater() else ServiceError("Spotify на Android появится позже")

        /** «Популярные»: по числу прослушиваний, при равенстве — исходный порядок сервиса (как `ArtistTrackSort.popular`). */
        private fun popular(list: List<ArtistTrack>): List<ArtistTrack> = list.sortedByDescending { it.track.plays ?: -1 }

        /** `try?` из Swift: ошибка — null, но отмену не глотаем. */
        private suspend fun <T> attempt(block: suspend () -> T): T? = try {
            block()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }
}
