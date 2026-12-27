package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.SearchResults
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServicePlaylist
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.SecretStore
import com.folzy.sonar.core.storage.SecretStoreException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

// Spotify на телефоне — порт `ios/Sonar/Core/Providers/SpotifyCore.swift` (на ПК — `services/sp.rs` без потока).
// **Менять во всех местах: iOS, Windows, Android.** Ключ `sp_dc` в защищённом хранилище (запись `service.spotify`, как
// остальные сервисы), общий токен веб-плеера и метаданные — поиск, «Любимые треки», плейлисты, исполнитель, альбом. Играть
// `sp:` телефон не умеет: `MusicCore.stream` отдаёт «нужен резервный сервис», играет резерв (`MusicCoreFallback.kt`).
// Как и на iPhone, Spotify — не в `Service` (там только сервисы с потоком), а отдельное ядро, которое держит `MusicCore`.

class SpotifyCore(
    private val secrets: SecretStore,
    private val clients: ServiceClients,
    private val ioDispatcher: CoroutineDispatcher,
    /** Ждёт, пока `MusicCore` прочитает ключи с диска: до этого «не подключён» было бы ложью. */
    private val awaitLoaded: suspend () -> Unit,
    /** Подключили или отключили — `MusicCore` обновит `status`. Зовётся вне замков этого класса. */
    private val onChange: () -> Unit,
) {
    private val lock = Any()
    private var tokens = SpotifyTokens() // paired with stored under lock

    @Volatile
    private var stored: StoredService<SpotifyCreds>? = null

    /** Подключили или отключили до конца чтения с диска: прочитанное его не перезапишет. */
    private var touched = false

    /** Аккаунт, если подключён (после чтения с диска). */
    val account: ServiceAccount? get() = stored?.account

    /** Читает с диска (Keystore) — только на `ioDispatcher`, из `MusicCore.init`. Битая запись — как будто её нет. */
    internal fun load() {
        val text = secrets.get(VAULT_KEY)
        val value = text?.let {
            try {
                SonarJson.decodeFromString(StoredService.serializer(SpotifyCreds.serializer()), it)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        synchronized(lock) { if (!touched) stored = value }
    }

    /**
     * Подключить по `sp_dc` из окна входа или вставленному (с `sp_dc=` или без): токен, профиль, защищённое хранилище.
     * Ключ не подошёл — токен забыт, ничего не сохранено.
     */
    suspend fun connect(raw: String, commit: CredentialCommit = CredentialCommit.Direct): ServiceAccount {
        awaitLoaded()
        val spDc = Spotify.normalizeSpDc(raw) ?: throw ServiceError(Spotify.PASTE_SP_DC)
        val creds = SpotifyCreds(spDc)
        // A pending login must not clear or populate the active connection's token cache.
        val nextTokens = SpotifyTokens()
        val account = clients.spotify(creds, nextTokens).account()
        val value = StoredService(creds, account)
        val text = SonarJson.encodeToString(StoredService.serializer(SpotifyCreds.serializer()), value)
        try {
            withContext(ioDispatcher) {
                commit.run {
                    synchronized(lock) {
                        secrets.put(VAULT_KEY, text)
                        touched = true
                        stored = value
                        tokens = nextTokens
                    }
                    onChange()
                }
            }
        } catch (_: SecretStoreException) {
            throw ServiceError(SecretStoreException.MESSAGE)
        }
        return account
    }

    /** Свой ключ для обмена с сервером (`CredentialSync`): после чтения с диска. */
    suspend fun credentialKeys(): MusicCore.ServiceKeys? {
        awaitLoaded()
        val value = stored ?: return null
        return MusicCore.ServiceKeys(mapOf("sp_dc" to value.creds.spDc), value.account.name)
    }

    fun disconnect() {
        synchronized(lock) {
            touched = true
            stored = null
            tokens = SpotifyTokens()
            secrets.remove(VAULT_KEY)
        }
        onChange()
    }

    private suspend fun client(): Spotify {
        awaitLoaded()
        val (credentials, cache) = synchronized(lock) {
            (stored ?: throw ServiceError(Spotify.NOT_CONNECTED)).creds to tokens
        }
        return clients.spotify(credentials, cache)
    }

    // Метаданные

    suspend fun search(query: String, limit: Int = 30): List<Track> = client().search(query, limit)

    suspend fun searchMore(query: String, limit: Int = 12): SearchResults {
        val found = client().searchMore(query, limit)
        return SearchResults(artists = found.artists, albums = found.albums, playlists = found.playlists)
    }

    suspend fun artist(id: String): ArtistPage = client().artist(id).let { ArtistPage(it.artist, it.top, it.albums) }

    suspend fun artistAlbums(id: String): List<Album> = client().artistAlbums(id)

    suspend fun album(id: String): AlbumPage = client().album(id)

    /** Отдельный трек по id — для ссылки `open.spotify.com/track/ID`. */
    suspend fun track(id: String): Track = client().track(id)

    /** Для Медиатеки: «Любимые треки» первыми, потом плейлисты аккаунта. */
    suspend fun playlists(): ServicePlaylistSnapshot {
        awaitLoaded()
        val value = stored ?: return ServicePlaylistSnapshot()
        val likes = ServicePlaylist(ref = LIKES_REF, title = LIKES_TITLE, owner = value.account.name.orEmpty(), coverUrl = null, trackCount = 0)
        return readServicePlaylists(ServiceID.Sp, likes) { clients.spotify(value.creds, tokens).playlists() }
    }

    /** Плейлист `sppl:<id>` или `sppl:likes` с треками. */
    suspend fun playlist(id: String, max: Int): PlaylistContents {
        val client = client()
        if (id != LIKES_ID) return client.playlist(id, max)
        val tracks = client.likes(max)
        val head = ServicePlaylist(
            ref = LIKES_REF, title = LIKES_TITLE, owner = stored?.account?.name.orEmpty(),
            coverUrl = tracks.firstOrNull()?.coverUrl, trackCount = tracks.size,
        )
        return PlaylistContents(head, tracks)
    }

    companion object {
        /** Запись в защищённом хранилище — как у остальных сервисов (`service.<key>`), тот же ключ `spotify` в реестре. */
        const val VAULT_KEY = "service.spotify"

        /** «Любимые треки» как плейлист сервиса. */
        const val LIKES_ID = "likes"
        const val LIKES_REF = "sppl:$LIKES_ID"
        const val LIKES_TITLE = "Любимые треки"
    }
}
