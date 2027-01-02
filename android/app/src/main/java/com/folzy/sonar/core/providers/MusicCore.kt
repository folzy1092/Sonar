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
import com.folzy.sonar.core.model.idString
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.storage.SecretStore
import com.folzy.sonar.core.storage.SecretStoreException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

// Общее ядро сервисов — порт `ios/Sonar/Core/Providers/MusicCore.swift` (на ПК — `windows/src-tauri/src/services.rs`).
// **Правила менять во всех местах: iOS, Windows, Android.** Ключи (в хранилище секретов), поиск, ссылки на поток с кэшем,
// страницы исполнителя / альбома / плейлиста. Экраны и плеер ходят в сервисы только через него. В сервисы ходит сам телефон,
// со своего IP. Сеть — только через `Http`.
// YouTube Music — `YouTube.kt`, `YouTubeParse.kt`, `MusicCoreYouTube.kt`; Spotify — `SpotifyCore.kt`, `Spotify.kt`, `SpotifyGQL.kt`, `MusicCoreSpotify.kt`; «Поделиться» и «Релизы» (`MusicCore+Share/Releases/Shared`);
// Откуда качать трек файлом (`downloadSource`) — `core/downloads/MusicCoreDownload.kt` (читает `streamMaxKbps`).
// Входы сервисов с сервера Sonar — `core/account/CredentialSync.kt` (здесь только `credentialSnapshot`).
// Резервный сервис — `MusicCoreFallback.kt` (`playable`, `playSources`); его состояние (замены, пары ref → ref, настройки) —
// `FallbackState`, одно поле `fallbackState`.
// Фабрики клиентов (`ServiceClients`) — `ServiceClients.kt`.
// Свои плейлисты сервисов и открытие плейлиста по ref (`myPlaylists`, `playlist`) — расширения в `MusicCorePlaylists.kt`.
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

class MusicCore(
    private val secrets: SecretStore,
    internal val clients: ServiceClients = ServiceClients(),
    /** Вход SoundCloud с сервера Sonar (`GET /services/credentials`, шаг починки перед плашкой); нет входа в аккаунт, сервера или сети — null. Подставит A4. */
    private val serverCreds: suspend () -> SoundCloudCreds? = { null },
    internal val journal: Journal = Journal.None,
    private val clockMs: () -> Long = System::currentTimeMillis,
    /** Где читаем и пишем секреты: Keystore медленный, на главном потоке ему не место. Тесты подставляют `Unconfined`. */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Подключённые аккаунты — для экрана «Сервисы». */
    data class Status(
        val soundCloud: ServiceAccount? = null,
        val yandex: ServiceAccount? = null,
        val youtube: ServiceAccount? = null,
        val spotify: ServiceAccount? = null,
        /** Только локальный номер сеанса, без ключей. Отличает повторный вход с тем же аккаунтом. */
        val yandexSession: Long? = null,
    )

    private val lock = Any()

    /** Тихие входы и чужие ожидания живут в своей области: отмена вызвавшего запроса не должна рвать вход, на который ждут остальные. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Вход читается с диска на `ioDispatcher` (Keystore) — до конца чтения поля пусты, `status` пустой; запросы ждут `loaded`.
    private var soundCloud: StoredService<SoundCloudCreds>? = null
    private var yandex: StoredService<YandexCreds>? = null
    private var youtube: StoredService<YouTubeCreds>? = null

    /** `visitorData` гостя и качество потока YouTube Music (`MusicCoreYouTube.kt`). */
    internal val youTubeState = YouTubeState()

    /** Сервисы, которые уже отключили или подключили до конца чтения: прочитанное с диска их не перезапишет. */
    private val touched = mutableSetOf<Service>()
    private val loaded = CompletableDeferred<Unit>()

    /** Spotify: отдельное ядро (как `SpotifyCore` на iPhone) — ключ, токен, метаданные; потока нет, играет резерв. */
    val spotify = SpotifyCore(
        secrets = secrets,
        clients = clients,
        ioDispatcher = ioDispatcher,
        awaitLoaded = { loaded.await() },
        onChange = { locked { publishStatus() } },
    )

    private val session = SoundCloudSession(
        host = object : SoundCloudHost {
            override fun stored() = locked { soundCloud }

            override suspend fun replaceCreds(expected: StoredService<SoundCloudCreds>, creds: SoundCloudCreds): Boolean =
                withContext(ioDispatcher) {
                    locked {
                        if (soundCloud !== expected) return@locked false
                        val stored = StoredService(creds, expected.account)
                        val text = SonarJson.encodeToString(StoredService.serializer(SoundCloudCreds.serializer()), stored)
                        try { secrets.put(vaultKey(Service.Soundcloud), text) }
                        catch (_: SecretStoreException) { throw ServiceError(SecretStoreException.MESSAGE) }
                        soundCloud = stored
                        streams.clear()
                        soundCloudRaw.clear()
                        publishStatus()
                        true
                    }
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
    private var soundCloudGeneration = 0L
    // Намерение входа и установленный сеанс независимы: новая попытка не отменяет музыку старого аккаунта, пока не прошла проверку.
    private var yandexAttempt = 0L
    private var yandexGeneration = 0L
    private val streams = HashMap<String, Pair<StreamSource, Long>>()

    /** Состояние резерва: что играет вместо трека, найденные пары ref → ref, настройки (`MusicCoreFallback.kt`). */
    internal val fallbackState = FallbackState()

    /** «Все треки» исполнителей, открытых последними. */
    private val artistTracksCache = HashMap<String, List<ArtistTrack>>()

    /** Трек SoundCloud играть с Яндекса, если там есть тот же (`audio.sc_via_yandex`): читает резерв (A2). */
    @Volatile
    var soundCloudViaYandex: Boolean = false
        private set

    private val statusFlow = MutableStateFlow(Status(soundCloud?.account, yandex?.account, youtube?.account, spotify.account, yandex?.let { yandexGeneration }))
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
                val youtubeStored = loadStored(Service.Youtube, YouTubeCreds.serializer())
                spotify.load()
                locked {
                    if (Service.Soundcloud !in touched) soundCloud = soundCloudStored
                    if (Service.Yandex !in touched) yandex = yandexStored
                    if (Service.Youtube !in touched) youtube = youtubeStored
                    publishStatus()
                }
            } finally {
                loaded.complete(Unit)
            }
        }
    }

    private inline fun <R> locked(block: () -> R): R = synchronized(lock, block)

    private fun publishStatus() {
        statusFlow.value = Status(soundCloud?.account, yandex?.account, youtube?.account, spotify.account, yandex?.let { yandexGeneration })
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

    /** Publish the durable and in-memory connection together, only for the requesting account. */
    private suspend fun <C> saveStored(service: Service, creds: KSerializer<C>, value: StoredService<C>,
                                       commit: CredentialCommit, validate: () -> Unit = {}, install: () -> Unit) {
        val text = SonarJson.encodeToString(StoredService.serializer(creds), value)
        try {
            withContext(ioDispatcher) {
                commit.run {
                    locked {
                        validate()
                        secrets.put(vaultKey(service), text)
                        install()
                        streams.clear()
                        publishStatus()
                    }
                }
            }
        } catch (_: SecretStoreException) {
            throw ServiceError(SecretStoreException.MESSAGE)
        }
    }

    // Подключение

    /**
     * «SoundCloud через Яндекс» и настройки резерва. `fallback` — null: оставить прежние.
     * Поменялись правила — прежние замены не годятся,
     * следующий трек решит заново.
     */
    fun configure(soundCloudViaYandex: Boolean, fallback: FallbackSettings? = null) {
        val viaYandexChanged = soundCloudViaYandex != this.soundCloudViaYandex
        this.soundCloudViaYandex = soundCloudViaYandex
        fallbackState.configure(fallback, rulesChanged = viaYandexChanged)
    }

    suspend fun connectSoundCloud(creds: SoundCloudCreds, commit: CredentialCommit = CredentialCommit.Direct): ServiceAccount {
        loaded.await()
        val clean = SoundCloudCreds(creds.clientId.trim(), creds.oauthToken?.trim()?.takeIf { it.isNotEmpty() })
        if (clean.clientId.length < SoundCloudManualInput.MIN_CLIENT_ID) throw ServiceError("client_id SoundCloud — строка из 32 символов")
        val generation = locked { soundCloudGeneration }
        val account = clients.soundCloud(clean).account()
        if (!clean.oauthToken.isNullOrEmpty() && account.uid.isNullOrEmpty()) throw ServiceError(SoundCloud.UNVERIFIED)
        val stored = StoredService(clean, account)
        withContext(ioDispatcher) {
            commit.run {
                locked {
                    if (soundCloudGeneration != generation) throw CancellationException()
                    val text = SonarJson.encodeToString(StoredService.serializer(SoundCloudCreds.serializer()), stored)
                    try { secrets.put(vaultKey(Service.Soundcloud), text) }
                    catch (_: SecretStoreException) { throw ServiceError(SecretStoreException.MESSAGE) }
                    soundCloud = stored
                    soundCloudGeneration++
                    soundCloudRaw.clear()
                    streams.clear()
                    session.reset()
                    publishStatus()
                }
            }
        }
        return account
    }

    suspend fun connectYandex(token: String, commit: CredentialCommit = CredentialCommit.Direct): ServiceAccount {
        loaded.await()
        val clean = token.trim()
        if (clean.isEmpty()) throw ServiceError("Вставь токен Яндекс Музыки")
        val ticket = locked { ++yandexAttempt }
        val account = try {
            clients.yandex(clean).account()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            locked { if (ticket != yandexAttempt) throw CancellationException() }
            throw error
        }
        currentCoroutineContext().ensureActive()
        val stored = StoredService(YandexCreds(clean), account)
        saveStored(Service.Yandex, YandexCreds.serializer(), stored, commit,
            validate = { if (ticket != yandexAttempt) throw CancellationException() }) {
            yandex = stored
            invalidateYandexSession()
        }
        return account
    }

    /** Cookie music.youtube.com (из окна входа или вставленный) → проверка аккаунтом → защищённое хранилище. */
    suspend fun connectYouTube(cookie: String, commit: CredentialCommit = CredentialCommit.Direct): ServiceAccount {
        loaded.await()
        val creds = YouTubeCreds(YouTubeAuth.normalize(cookie))
        val account = clients.youtube(creds).account()
        val stored = StoredService(creds, account)
        saveStored(Service.Youtube, YouTubeCreds.serializer(), stored, commit) { youtube = stored }
        return account
    }

    fun disconnect(service: Service) {
        locked {
            touched += service
            when (service) {
                Service.Soundcloud -> { soundCloud = null; soundCloudGeneration++; soundCloudRaw.clear(); session.reset() }
                Service.Yandex -> { yandex = null; yandexAttempt++; invalidateYandexSession() }
                Service.Youtube -> youtube = null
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
        if (session.isStale()) return false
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

    /** Ключи сервиса для обмена входами с сервером (`CredentialSync`): сырые поля (пустые отсеет вызывающий) и имя аккаунта. */
    class ServiceKeys(val fields: Map<String, String?>, val accountName: String?)

    /** Ключи подключённых сервисов; ждёт чтения с диска — иначе пустой снимок сочли бы «здесь всё отключено». */
    suspend fun credentialSnapshot(): Map<Service, ServiceKeys> {
        loaded.await()
        return locked {
            buildMap {
                soundCloud?.let {
                    put(Service.Soundcloud, ServiceKeys(mapOf("client_id" to it.creds.clientId, "oauth_token" to it.creds.oauthToken), it.account.name))
                }
                yandex?.let { put(Service.Yandex, ServiceKeys(mapOf("token" to it.creds.token), it.account.name)) }
                youtube?.let { put(Service.Youtube, ServiceKeys(mapOf("cookie" to it.creds.cookie), it.account.name)) }
            }
        }
    }

    /** Запись о входе лежит в хранилище, даже если не читается; `key` — ключ сервиса, как в `ServiceInfo`. */
    suspend fun hasCredentialRecord(key: String): Boolean = withContext(ioDispatcher) { secrets.has("$VAULT_PREFIX$key") }

    // Клиенты

    /**
     * Вызов SoundCloud с починкой ключей при 401/403: публичный client_id — берём свежий; свои ключи — свежий client_id,
     * тихий вход, вход с сервера, иначе плашка «Войди заново» (`SoundCloudSession`, `SoundCloudRepair`).
     */
    suspend fun <T> withSoundCloud(call: suspend (SoundCloud) -> T): T {
        loaded.await()
        return session.call(call)
    }

    suspend fun checkSoundCloudOnForeground() {
        loaded.await()
        session.checkOnForeground()
    }

    suspend fun <T> withPublicSoundCloud(call: suspend (SoundCloud) -> T): T {
        loaded.await()
        return session.publicCall(call)
    }

    /**
     * Sonar открыли: если вход SoundCloud не освежали больше `maxAgeMs`, тихо берём свежий `oauth_token` заранее — чтобы в
     * фоне он не протух (`SoundCloudSession.refreshIfOld`). Ошибки молча.
     */
    suspend fun refreshSoundCloudIfOld(maxAgeMs: Long = REFRESH_MAX_AGE_MS) {
        loaded.await()
        session.refreshIfOld(maxAgeMs)
    }

    /** Только под общим замком: новые ключи не используют кэш карточек/пар предыдущего аккаунта. */
    private fun invalidateYandexSession() {
        yandexGeneration++
        artistTracksCache.keys.removeAll { it.startsWith("yma:") }
        fallbackState.invalidateYandex()
    }

    internal fun currentYandexGeneration(): Long = locked { yandexGeneration }

    /** Применить результат только в том сеансе, который его запросил; null — операция другого сервиса. */
    internal fun <T> withYandexGeneration(generation: Long?, publish: () -> T): T = if (generation == null) publish() else locked {
        if (generation != yandexGeneration) throw CancellationException()
        publish()
    }

    /** Запрос на неизменном подключении. Для личного списка передаём и снимок аккаунта с его uid. */
    internal suspend fun <T> withYandex(expected: StoredService<YandexCreds>? = null, generation: Long? = null,
                                       call: suspend (Yandex) -> T): T {
        loaded.await()
        val (epoch, stored) = locked {
            if (generation != null && generation != yandexGeneration || expected != null && expected !== yandex) throw CancellationException()
            yandexGeneration to (yandex ?: throw ServiceError(YANDEX_NOT_CONNECTED))
        }
        val result = try {
            call(clients.yandex(stored.creds.token))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            withYandexGeneration(epoch) { throw error }
        }
        currentCoroutineContext().ensureActive()
        return withYandexGeneration(epoch) { result }
    }

    /** Подключённый SoundCloud (после чтения входа с диска); нет — null. Для `MusicCorePlaylists.kt`. */
    internal suspend fun storedSoundCloud(): StoredService<SoundCloudCreds>? {
        loaded.await()
        return locked { soundCloud }
    }

    /** Подключённая Яндекс Музыка (после чтения входа с диска); нет — null. Для `MusicCorePlaylists.kt`. */
    internal suspend fun storedYandex(): StoredService<YandexCreds>? {
        loaded.await()
        return locked { yandex }
    }

    /** Подключённый YouTube Music (после чтения входа с диска); нет — null: каталог и поток работают гостем. */
    internal suspend fun storedYouTube(): StoredService<YouTubeCreds>? {
        loaded.await()
        return locked { youtube }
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
        Service.Soundcloud -> withPublicSoundCloud { it.search(query, limit) }.map { it.track }
        Service.Yandex -> withYandex { it.search(query, limit) }
        Service.Youtube -> youTubeClient().search(query, limit)
    }

    suspend fun searchMore(query: String, service: Service, limit: Int = 12): SearchResults = when (service) {
        Service.Soundcloud -> withPublicSoundCloud { it.searchMore(query, limit) }
            .let { SearchResults(artists = it.artists, albums = it.albums, playlists = it.playlists) }
        Service.Yandex -> withYandex { it.searchMore(query, limit) }
            .let { SearchResults(artists = it.artists, albums = it.albums, playlists = it.playlists) }
        Service.Youtube -> youTubeClient().searchMore(query, limit)
    }

    /** Ссылка из строки поиска → что за ней. */
    suspend fun resolveLink(text: String): LinkItem {
        val link = ServiceLink.parse(text)
            ?: throw ServiceError("Это не ссылка на трек, альбом, артиста или плейлист музыкального сервиса")
        return when (link) {
            is ServiceLink.Ref -> resolveRef(link.ref)
            is ServiceLink.Catalog -> throw ServiceError(
                if (link.item.importable) com.folzy.sonar.core.importer.CATALOG_GUIDE
                else com.folzy.sonar.core.importer.CATALOG_EXTERNAL,
            )
            is ServiceLink.SoundCloudUrl -> resolveSoundCloud(link.url)
        }
    }

    /** Ссылки сайта берут только карточку с запрошенным ID, а не первый похожий результат. */
    suspend fun sharedTrack(ref: String): Track? {
        val service = ref.substringBefore(':')
        val id = ref.substringAfter(':', "")
        if (!com.folzy.sonar.core.share.ShareLinkCodec.validId(service, id)) return null
        return when (service) {
            "sc" -> keep(listOf(withSoundCloud { it.trackJson(id) })).firstOrNull()
            "ym" -> withYandex { it.tracks(listOf(id)).firstOrNull() }
            "sp" -> spotify.track(id)
            "yt" -> youTubeClient().sharedTrack(id)
            else -> null
        }?.takeIf { it.ref == ref && it.available }
    }

    /** Как `resolve_link` на ПК: альбом, исполнитель и плейлист — любого сервиса, трек — Яндекса и Spotify (YouTube Music — пока нет). */
    private suspend fun resolveRef(ref: String): LinkItem {
        val parts = ref.split(":", limit = 2)
        return when (parts[0]) {
            "ym" -> {
                val track = withYandex { it.tracks(listOf(parts[1])).firstOrNull() }
                    ?: throw ServiceError("Яндекс Музыка: трек не найден")
                LinkItem.FoundTrack(track)
            }
            "sp" -> LinkItem.FoundTrack(spotify.track(parts[1]))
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
            "ym" -> withYandex { it.similar(parts[1]) }
            "yt" -> youTubeClient().similar(parts[1]).take(limit)
            else -> emptyList()
        }
    }

    // Страницы: исполнитель, альбом, плейлисты

    /** A single metadata lookup. Do not fetch a discography or substitute a namesake. */
    suspend fun profileArtistHeader(ref: String): String? {
        if (com.folzy.sonar.core.net.OfflineFlag.isOn) return null
        val (kind, id) = split(ref)
        val artist = when (kind) {
            "sca" -> SoundCloud.parseArtist(withPublicSoundCloud { it.user(id) })
            "yma" -> withYandex { it.artist(id).artist } // one brief-info response
            else -> null
        }
        return artist?.takeIf { it.ref == ref }?.avatarUrl
    }

    /** Страница исполнителя (`sca:` / `yma:` / `yta:`; `spa:`): шапка, популярные треки, альбомы и синглы. */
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
            "yma" -> withYandex { it.artist(id) }.let { ArtistPage(it.artist, it.top, it.albums) }
            "yta" -> youTubeClient().artist(id).let { ArtistPage(it.artist, it.top, it.albums) }
            "spa" -> spotify.artist(id)
            else -> throw ServiceError("Неизвестный исполнитель $ref")
        }
    }

    /** Альбом или релиз (`scalb:` / `ymalb:` / `ytalb:` / `spalb:`) с треками. */
    suspend fun album(ref: String): AlbumPage {
        val (kind, id) = split(ref)
        return when (kind) {
            "scalb" -> {
                val page = withSoundCloud { it.playlist(id) }
                val album = SoundCloud.parseAlbum(page.head) ?: throw ServiceError("SoundCloud: альбом не найден")
                AlbumPage(album, keep(page.tracks))
            }
            "ymalb" -> withYandex { it.album(id) }.let { AlbumPage(it.album, it.tracks) }
            "ytalb" -> youTubeClient().album(id)
            "spalb" -> spotify.album(id)
            else -> throw ServiceError("Неизвестный альбом $ref")
        }
    }

    /** Популярные треки исполнителя — «знакомое» для волны и «Для вас». */
    suspend fun artistTop(ref: String, limit: Int): List<Track> {
        val (kind, id) = split(ref)
        return when (kind) {
            "sca" -> keep(withSoundCloud { it.topTracks(id, limit) })
            "yma" -> withYandex { it.artist(id).top.take(limit) }
            "yta" -> youTubeClient().artist(id).top.take(limit)
            "spa" -> spotify.artist(id).tracks.take(limit)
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
            "yma" -> withYandex { it.artist(id).albums }
            "yta" -> youTubeClient().artist(id).albums
            "spa" -> spotify.artistAlbums(id)
            else -> throw ServiceError("Неизвестный исполнитель $ref")
        }
    }

    /** Новинки Яндекса; не подключён — пусто. */
    suspend fun newReleases(limit: Int): List<Album> {
        loaded.await()
        if (!hasYandex) return emptyList()
        return withYandex { it.newReleases(limit) }
    }

    // Поток

    /**
     * Свой поток трека `sc:123` / `ym:456` — без резерва (с ним — `playable` в `MusicCoreFallback.kt`). SoundCloud
     * на каждом разрешении получает новую метадату/разрешение; `fresh` — не брать из кэша остальных источников.
     * `safe` — запасной путь, если поток не открылся: без FLAC (Яндекс — mp3 до 320). Не играет — `Unplayable` с причиной.
     * YouTube Music (`yt:`) — гостем, AAC (`MusicCoreYouTube.kt`).
     */
    suspend fun stream(ref: String, fresh: Boolean = false, safe: Boolean = false,
                       expectedYandexGeneration: Long? = null): StreamSource {
        // Spotify на телефоне не играет — трек сыграет резервный сервис
        if (ServiceRegistry.serviceOf(ref) == ServiceID.Sp) throw Unplayable(FallbackReason.Premium, Spotify.NEEDS_FALLBACK)
        rejectRetired(ref)
        val parts = ref.split(":", limit = 2)
        if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) throw ServiceError("Неверный трек $ref")
        loaded.await()
        val scGeneration = locked { soundCloudGeneration }
        val ymGeneration = if (parts[0] == "ym") expectedYandexGeneration ?: currentYandexGeneration() else null
        if (!safe && !fresh && parts[0] != "sc") {
            val cached = withYandexGeneration(ymGeneration) { locked { streams[ref] } }
            if (cached != null && clockMs() - cached.second < STREAM_TTL_MS) {
                return withYandexGeneration(ymGeneration) { cached.first }
            }
        }
        val id = parts[1]
        val source = when (parts[0]) {
            "sc" -> soundCloudStream(ref, id, scGeneration)
            "ym" -> withYandex(generation = ymGeneration) { it.stream(id, if (safe) SAFE_MAX_KBPS else Yandex.LOSSLESS_KBPS) }
            "yt" -> youTubeStream(id, fresh = fresh || safe)
            else -> if (safe) soundCloudStream(ref, id, scGeneration) else throw ServiceError("Неизвестный источник в $ref")
        }
        currentCoroutineContext().ensureActive()
        locked {
            if (parts[0] == "sc" && soundCloudGeneration != scGeneration) throw CancellationException()
            if (ymGeneration != null && yandexGeneration != ymGeneration) throw CancellationException()
            if (parts[0] == "ym" || parts[0] == "yt") streams[ref] = source to clockMs()
        }
        return source
    }

    /**
     * Поток SoundCloud. Только отрывок (`policy: SNIP`, обрезанный вариант) — `Unplayable` с превью: резерв найдёт полный
     * трек, а нет — сыграет отрывок.
     */
    private suspend fun soundCloudStream(ref: String, id: String, generation: Long): StreamSource {
        // The anonymous route is available only on its own fresh provider metadata.
        // Never supply a cached personal authorization or URL to the anonymous client.
        val hasPersonal = locked {
            if (soundCloudGeneration != generation) throw CancellationException()
            !soundCloud?.creds?.oauthToken.isNullOrEmpty()
        }
        var publicPreview: Unplayable? = null
        var needsAccount = false
        try {
            return session.publicCall { client ->
                val json = client.trackJson(id)
                val variant = if (json["id"].idString == id) client.playbackVariant(json) else null
                if (variant == null) {
                    needsAccount = json["id"].idString == id && json["policy"].string in setOf("ALLOW", "SNIP")
                    throw Unplayable(FallbackReason.Unavailable, "SoundCloud: публичный поток недоступен")
                }
                val source = client.stream(json, variant)
                if (locked { soundCloudGeneration != generation }) throw CancellationException()
                if (variant["snipped"].bool == true) {
                    throw Unplayable(FallbackReason.Preview, "SoundCloud: доступен только отрывок", preview = source)
                }
                source
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (!hasPersonal || !session.canCheckPlayback() || FallbackGate.isNetwork(error)) throw error
            val accessDenied = needsAccount || (error is Unplayable && error.reason == FallbackReason.Preview) || MusicCore.isAuthError(error) ||
                (error is ServiceError && error.message.contains("HTTP 404"))
            if (!accessDenied) throw error
            publicPreview = (error as? Unplayable)?.takeIf { it.reason == FallbackReason.Preview && it.preview != null }
            // Personal authorization is still required for non-public access; no entitlement bypass.
        }
        if (locked { soundCloudGeneration != generation }) throw CancellationException()
        val played = try {
            withSoundCloud { client ->
                if (locked { soundCloudGeneration != generation }) throw CancellationException()
                val json = client.trackJson(id)
                if (locked { soundCloudGeneration != generation }) throw CancellationException()
                if (json["id"].idString != id) throw ServiceError("SoundCloud: неверный идентификатор трека")
                val variant = client.playbackVariant(json)
                    ?: throw Unplayable(FallbackReason.Unavailable, "SoundCloud: у трека нет доступного потока")
                val source = client.stream(json, variant)
                if (variant["snipped"].bool == true) {
                    throw Unplayable(FallbackReason.Preview, "SoundCloud: доступен только отрывок", preview = source)
                }
                json to source
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (locked { soundCloudGeneration != generation }) throw CancellationException()
            throw publicPreview ?: error
        }
        locked {
            if (soundCloudGeneration != generation) throw CancellationException()
            // Public metadata is never written here. Existing download behavior is not expanded.
            soundCloudRaw[ref] = played.first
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
        val (kind, id) = split(ref)
        val ymGeneration = if (kind == "yma") { ready(); currentYandexGeneration() } else null
        if (!fresh) withYandexGeneration(ymGeneration) { locked { artistTracksCache[ref] } }?.let { return it }
        val list = when (kind) {
            "sca" -> {
                val raw = withSoundCloud { it.allUserTracks(id, ARTIST_TRACKS_MAX) }
                // в `soundCloudRaw` не складываем: тысяча сырых ответов вытеснила бы JSON треков очереди
                popular(raw.mapNotNull { json -> SoundCloud.parseTrack(json)?.let { ArtistTrack(it, SoundCloud.releaseDate(json)) } })
            }
            "yma" -> withYandex(generation = ymGeneration) { it.artistTracks(id, ARTIST_TRACKS_MAX) }
            else -> artist(ref).tracks.map { ArtistTrack(it, null) }
        }
        return withYandexGeneration(ymGeneration) {
            locked {
                if (artistTracksCache.size >= ARTIST_CACHE_LIMIT) artistTracksCache.clear()
                artistTracksCache[ref] = list
            }
            list
        }
    }

    /** Похожие исполнители от сервиса: Яндекс — `/artists/{id}/similar`, SoundCloud — `relatedartists`; у остальных — нет. */
    suspend fun similarArtists(ref: String): List<Artist> {
        val (kind, id) = runCatching { split(ref) }.getOrNull() ?: return emptyList()
        return when (kind) {
            "sca" -> attempt { withSoundCloud { it.relatedArtists(id) } }.orEmpty()
            "yma" -> attempt { withYandex { it.similarArtists(id) } }.orEmpty()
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
        private const val SAFE_MAX_KBPS = 320
        private const val REFRESH_MAX_AGE_MS = 6 * 3600 * 1000L
        private const val VAULT_PREFIX = "service."
        internal const val YANDEX_NOT_CONNECTED = "Яндекс Музыка не подключена — открой Профиль → Сервисы"
        private const val YOUTUBE_TRACK_LINK =
            "YouTube Music: ссылки на отдельные треки пока не открываются — вставь ссылку на плейлист или альбом"
        private val ALBUM_SET_TYPES = setOf("album", "ep", "single", "compilation")

        /** 401/403 — ключ не подошёл (публичный client_id SoundCloud время от времени меняется). */
        fun isAuthError(error: Throwable): Boolean = SoundCloudRepair.isAuthError(error)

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

        internal fun split(ref: String): Pair<String, String> {
            val parts = ref.split(":", limit = 2)
            if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) throw ServiceError("Неверная ссылка $ref")
            rejectRetired(ref)
            return parts[0] to parts[1]
        }

        /** «Популярные»: по числу прослушиваний, при равенстве — исходный порядок сервиса (как `ArtistTrackSort.popular`). */
        private fun popular(list: List<ArtistTrack>): List<ArtistTrack> = list.sortedByDescending { it.track.plays ?: -1 }

        /** `try?` из Swift: ошибка — null, но отмену не глотаем. */
        internal suspend fun <T> attempt(block: suspend () -> T): T? = try {
            block()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }
}
