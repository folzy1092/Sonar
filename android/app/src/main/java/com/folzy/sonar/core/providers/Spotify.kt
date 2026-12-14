package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServicePlaylist
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.model.bool
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.isObject
import com.folzy.sonar.core.model.long
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.net.HttpStatus
import com.folzy.sonar.core.net.OfflineException
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType

// Spotify — порт `ios/Sonar/Core/Providers/Spotify.swift` (на ПК — `windows/src-tauri/src/providers/spotify.rs`).
// **Менять во всех местах: iOS, Windows, Android.** `sp_dc` → токен веб-плеера (TOTP) → внутренний GraphQL веб-плеера
// (`SpotifyGQL`: поиск, «Любимые треки», плейлисты, исполнитель, альбом). Открытый Web API с декабря 2025 отвечает на такой
// токен 429 на всё — им не пользуемся. Рекомендаций не берём. На телефоне Spotify не играет (librespot — только ПК с
// Premium): трек `sp:` — «нужен резервный сервис», играет резерв (SoundCloud и др.) с подписью «играет с …».
// Сеть — только через общий `Http` (сторож офлайна). `sp_dc` не попадает ни в ошибки, ни в журнал, ни в `toString`.

/** Ключ Spotify — cookie `sp_dc` с open.spotify.com. Секрет: в описание не печатается. */
@Serializable
data class SpotifyCreds(@SerialName("sp_dc") val spDc: String) {
    override fun toString(): String = "SpotifyCreds(spDc: <скрыт>)"
}

/** Токен веб-плеера и когда он кончается. */
data class SpotifyWebToken(val accessToken: String, val expiresAtMs: Long) {
    /** Токен обновляем за минуту до конца. */
    fun isFresh(atMs: Long): Boolean = atMs + Spotify.TOKEN_MARGIN_MS < expiresAtMs

    override fun toString(): String = "SpotifyWebToken(accessToken: <скрыт>, expiresAtMs: $expiresAtMs)"
}

/** Общий кэш токена веб-плеера (как `Core.sp_token` в Rust): один на ключ `sp_dc`. */
class SpotifyTokens(private val nowMs: () -> Long = System::currentTimeMillis) {
    private val lock = Any()
    private var cached: SpotifyWebToken? = null

    /** Растёт при `clear`: токен, который принесли после выхода, в кэш не кладём. */
    private var generation = 0

    suspend fun token(renew: Boolean, fetch: suspend () -> SpotifyWebToken): String {
        if (!renew) {
            synchronized(lock) { cached?.takeIf { it.isFresh(nowMs()) } }?.let { return it.accessToken }
        }
        val started = synchronized(lock) { generation }
        val fresh = fetch()
        synchronized(lock) { if (generation == started) cached = fresh }
        return fresh.accessToken
    }

    fun clear() {
        synchronized(lock) {
            cached = null
            generation++
        }
    }
}

class Spotify(
    private val creds: SpotifyCreds,
    private val tokens: SpotifyTokens,
    private val totp: SpotifyTotp = SpotifyTotp.shared,
    private val hashes: SpotifyHashes = SpotifyHashes.shared,
    private val tokenUrl: String = TOKEN_URL,
    private val gqlUrl: String = SpotifyGQL.ENDPOINT,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    /** Ответ GraphQL: код и тело (не 2xx не бросается — 401 и 412 разбирает `query`). */
    private class Reply(val status: Int, val body: String)

    // Сеть

    private suspend fun fetchToken(secret: SpotifyTotpSecret): SpotifyWebToken {
        val request = Http.get(
            tokenUrl,
            query = tokenQuery(secret, nowMs() / MS_IN_SECOND),
            headers = mapOf("Cookie" to "sp_dc=${creds.spDc}", "User-Agent" to Http.DESKTOP_AGENT, "Accept" to "application/json"),
        )
        val reply = try {
            Reply(HTTP_OK, Http.data(request).decodeToString())
        } catch (error: HttpStatus) {
            Reply(error.code, error.body)
        } catch (offline: OfflineException) {
            throw offline
        } catch (_: IOException) {
            throw ServiceError(UNREACHABLE)
        }
        return parseToken(reply.status, reply.body, nowMs())
    }

    /** Токен из общего кэша; renew — взять заново (401 от веб-плеера). */
    private suspend fun token(renew: Boolean = false): String = tokens.token(renew) { freshToken() }

    /** Токен с текущим шифром; шифр устарел — перечитать файл из репо и попробовать ещё раз. */
    private suspend fun freshToken(): SpotifyWebToken {
        totp.refresh(force = false)
        try {
            return fetchToken(totp.current)
        } catch (error: ServiceError) {
            if (error.message != TOTP_STALE || !totp.refresh(force = true)) throw error
            return fetchToken(totp.current)
        }
    }

    private suspend fun send(op: SpotifyGQL.Op, variables: JsonObject, token: String): Reply {
        val body = SonarJson.encodeToString(JsonElement.serializer(), SpotifyGQL.body(op, hashes.hash(op), variables))
        val request = Http.post(
            gqlUrl,
            body.toRequestBody(JSON_TYPE),
            headers = mapOf(
                "Authorization" to "Bearer $token", "App-Platform" to "WebPlayer", "Accept" to "application/json",
                "Accept-Language" to "ru", "User-Agent" to Http.DESKTOP_AGENT,
            ),
        )
        return try {
            Reply(HTTP_OK, Http.data(request).decodeToString())
        } catch (error: HttpStatus) {
            Reply(error.code, error.body)
        }
    }

    /** Операция → `data`; 401 — повтор со свежим токеном, 412 «хэш устарел» — свежие хэши из веб-плеера и повтор. */
    private suspend fun query(op: SpotifyGQL.Op, variables: JsonObject = JsonObject(emptyMap())): JsonElement {
        var reply = send(op, variables, token())
        if (reply.status == HTTP_UNAUTHORIZED) reply = send(op, variables, token(renew = true))
        if (reply.status == HTTP_STALE_HASH && hashes.refresh(op)) reply = send(op, variables, token())
        if (reply.status == HTTP_STALE_HASH) throw ServiceError(GQL_STALE)
        if (reply.status !in HTTP_OK until HTTP_MULTIPLE) throw ServiceError.http("Spotify", reply.status)
        return SpotifyGQL.data(parseJson(reply.body))
    }

    /** Страницы по `offset`, пока не кончатся или не наберётся `max`. */
    private suspend fun <T> paged(
        op: SpotifyGQL.Op,
        max: Int,
        vars: (Int) -> JsonObject,
        parse: (JsonElement) -> SpotifyGQL.Page<T>,
    ): List<T> {
        val out = ArrayList<T>()
        var offset = 0
        repeat(MAX_PAGES) {
            val page = parse(query(op, vars(offset)))
            out += page.rows
            offset += page.seen
            if (page.seen == 0 || out.size >= max || page.total?.let { offset >= it } == true) return out.take(max)
        }
        return out.take(max)
    }

    // Метаданные

    suspend fun account(): ServiceAccount {
        val profile = query(SpotifyGQL.Op.Profile)
        if (!profile.get("me").get("profile").isObject) throw ServiceError(SP_DC_BAD)
        val account = try {
            query(SpotifyGQL.Op.Account)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
        return SpotifyGQL.account(profile, account)
    }

    suspend fun search(query: String, limit: Int): List<Track> {
        val vars = buildJsonObject {
            put("searchTerm", query)
            put("offset", 0)
            put("limit", pageSize(limit))
            put("numberOfTopResults", NUMBER_OF_TOP_RESULTS)
            put("includeAudiobooks", false)
            put("includePreReleases", false)
            put("includeAuthors", false)
        }
        return SpotifyGQL.searchTracks(query(SpotifyGQL.Op.SearchTracks, vars))
    }

    suspend fun searchMore(query: String, limit: Int): SpotifyGQL.SearchMore {
        val vars = buildJsonObject {
            put("searchTerm", query)
            put("offset", 0)
            put("limit", pageSize(limit))
            put("numberOfTopResults", NUMBER_OF_TOP_RESULTS)
            put("includeAudiobooks", false)
            put("includeArtistHasConcertsField", false)
            put("includePreReleases", false)
            put("includeAlbumPreReleases", false)
            put("includeAuthors", false)
            put("includeEpisodeContentRatingsV2", false)
            put("isPrefix", JsonNull)
            put("sectionFilters", JsonArray(listOf(JsonPrimitive("GENERIC"))))
        }
        return SpotifyGQL.searchMore(query(SpotifyGQL.Op.SearchDesktop, vars))
    }

    /** «Любимые треки» аккаунта. */
    suspend fun likes(max: Int): List<Track> = paged(
        SpotifyGQL.Op.LibraryTracks, max,
        vars = { offset -> buildJsonObject { put("offset", offset); put("limit", SpotifyGQL.PAGE) } },
        parse = SpotifyGQL::libraryTracks,
    )

    /** Плейлисты библиотеки (папки раскрыты). */
    suspend fun playlists(): List<ServicePlaylist> = paged(
        SpotifyGQL.Op.LibraryV3, MAX_PLAYLISTS,
        vars = { offset ->
            buildJsonObject {
                put("filters", JsonArray(listOf(JsonPrimitive("Playlists"))))
                put("order", JsonNull)
                put("textFilter", JsonNull)
                put("features", JsonArray(emptyList()))
                put("limit", SpotifyGQL.PAGE)
                put("offset", offset)
                put("flatten", true)
                put("expandedFolders", JsonArray(emptyList()))
                put("folderUri", JsonNull)
                put("includeFoldersWhenFlattening", false)
            }
        },
        parse = SpotifyGQL::libraryPlaylists,
    )

    suspend fun playlist(id: String, max: Int): PlaylistContents {
        val uri = "spotify:playlist:${requireId(id)}"
        var head: ServicePlaylist? = null
        val tracks = paged(
            SpotifyGQL.Op.Playlist, max,
            vars = { offset ->
                buildJsonObject {
                    put("uri", uri)
                    put("offset", offset)
                    put("limit", SpotifyGQL.PAGE)
                    put("enableWatchFeedEntrypoint", false)
                    put("includeEpisodeContentRatingsV2", false)
                }
            },
            parse = { data ->
                val found = SpotifyGQL.playlistPage(data)
                if (head == null) head = found.head
                found.page
            },
        )
        val shown = head ?: throw ServiceError(PLAYLIST_NOT_FOUND)
        return PlaylistContents(shown.copy(trackCount = maxOf(shown.trackCount, tracks.size)), tracks)
    }

    /** Шапка, популярные и альбомы исполнителя. */
    suspend fun artist(id: String): SpotifyArtistPage {
        val uri = "spotify:artist:${requireId(id)}"
        val vars = buildJsonObject {
            put("uri", uri)
            put("locale", "")
            put("preReleaseV2", false)
            put("includeMusicVideoPreviews", false)
        }
        val overview = SpotifyGQL.artistOverview(query(SpotifyGQL.Op.ArtistOverview, vars))
            ?: throw ServiceError(ARTIST_NOT_FOUND)
        val albums = discography(id, ArtistRef(ref = overview.artist.ref, name = overview.artist.name))
        return SpotifyArtistPage(overview.artist, overview.top, albums)
    }

    suspend fun artistAlbums(id: String): List<Album> = discography(id, null)

    private suspend fun discography(id: String, by: ArtistRef?): List<Album> {
        val uri = "spotify:artist:${requireId(id)}"
        return paged(
            SpotifyGQL.Op.Discography, MAX_DISCOGRAPHY,
            vars = { offset ->
                buildJsonObject {
                    put("uri", uri)
                    put("offset", offset)
                    put("limit", SpotifyGQL.PAGE)
                    put("order", "DATE_DESC")
                }
            },
            parse = { SpotifyGQL.discography(it, by) },
        )
    }

    /** Отдельный трек по id (ссылка `open.spotify.com/track/ID`). */
    suspend fun track(id: String): Track {
        val vars = buildJsonObject { put("uri", "spotify:track:${requireId(id)}") }
        return SpotifyGQL.trackUnion(query(SpotifyGQL.Op.Track, vars)) ?: throw ServiceError(TRACK_NOT_FOUND)
    }

    suspend fun album(id: String): AlbumPage {
        val uri = "spotify:album:${requireId(id)}"
        var head: Album? = null
        val tracks = paged(
            SpotifyGQL.Op.Album, ALBUM_MAX_TRACKS,
            vars = { offset ->
                buildJsonObject {
                    put("uri", uri)
                    put("locale", "")
                    put("offset", offset)
                    put("limit", SpotifyGQL.PAGE)
                }
            },
            parse = { data ->
                val found = SpotifyGQL.albumPage(data) ?: return@paged SpotifyGQL.Page(emptyList(), 0, null)
                if (head == null) head = found.album
                found.page
            },
        )
        return AlbumPage(head ?: throw ServiceError(ALBUM_NOT_FOUND), tracks)
    }

    companion object {
        const val TOKEN_URL = "https://open.spotify.com/api/token"

        /** Страница входа: после входа accounts.spotify.com ведёт на open.spotify.com, там ставится `sp_dc`. */
        const val LOGIN_URL = "https://accounts.spotify.com/login?continue=https%3A%2F%2Fopen.spotify.com%2F"

        /** Страница, на которой появляется cookie `sp_dc`. */
        const val WEB_HOST = "open.spotify.com"

        /** Предел страниц одного списка: сервер без `totalCount` не крутит вечно. */
        const val MAX_PAGES = 60

        /** Треков в одном альбоме (сборники на сотни треков). */
        const val ALBUM_MAX_TRACKS = 2000

        /** Токен обновляем за минуту до конца. */
        const val TOKEN_MARGIN_MS = 60_000L

        /** Срок токена, если сервер его не прислал. */
        const val DEFAULT_TOKEN_LIFE_MS = 30 * 60_000L

        /** Плейлистов аккаунта не больше. */
        const val MAX_PLAYLISTS = 500

        private const val MAX_DISCOGRAPHY = 200
        private const val NUMBER_OF_TOP_RESULTS = 5
        private const val MS_IN_SECOND = 1000L
        private const val MIN_SP_DC_LENGTH = 20
        private const val HTTP_OK = 200
        private const val HTTP_MULTIPLE = 300
        private const val HTTP_BAD_REQUEST = 400
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_STALE_HASH = 412
        private val JSON_TYPE = "application/json".toMediaType()
        private val SP_DC_ALLOWED = Regex("^[A-Za-z0-9_-]+$")

        const val NEEDS_FALLBACK = "Spotify: нужен резервный сервис"
        const val TOTP_STALE = "Spotify сменил защиту — Sonar подтянет новый ключ сам, попробуй через минуту"
        const val SP_DC_BAD = "Spotify: ключ sp_dc не подошёл — войди заново"
        const val GQL_STALE = "Spotify обновил веб-плеер — Sonar не смог подхватить новые запросы, попробуй позже"
        const val NOT_CONNECTED = "Spotify не подключён — открой Настройки → Сервисы"
        const val UNREACHABLE = "Spotify: open.spotify.com недоступен"
        const val BAD_REPLY = "Spotify: непонятный ответ веб-плеера"
        const val PASTE_SP_DC = "Вставь значение cookie sp_dc с open.spotify.com"
        const val BAD_ID = "Spotify: неверный id"
        const val PLAYLIST_NOT_FOUND = "Spotify: плейлист не найден"
        const val TRACK_NOT_FOUND = "Spotify: трек не найден"
        const val ALBUM_NOT_FOUND = "Spotify: альбом не найден"
        const val ARTIST_NOT_FOUND = "Spotify: исполнитель не найден"

        private fun pageSize(limit: Int) = minOf(maxOf(limit, 1), SpotifyGQL.PAGE)

        /** id из ref → он же, если это настоящий id (22 символа base62); иначе адрес не собираем. */
        fun requireId(id: String): String = id.takeIf { SpotifyGQL.isId(it) } ?: throw ServiceError(BAD_ID)

        /** `sp_dc` как его вставили: голое значение, `sp_dc=…`, `sp_dc=…;` или вся строка Cookie. null — не похоже на ключ. */
        fun normalizeSpDc(raw: String): String? {
            val trimmed = raw.trim()
            val fromCookie = trimmed.split(";").map { it.trim() }.firstOrNull { it.startsWith("sp_dc=") }?.removePrefix("sp_dc=")
            var value = fromCookie ?: trimmed
            while (value.endsWith(";")) value = value.dropLast(1)
            value = value.trim { it.isWhitespace() || it == '"' }
            return value.takeIf { it.length >= MIN_SP_DC_LENGTH && SP_DC_ALLOWED.matches(it) }
        }

        /** Параметры запроса токена с TOTP на момент `unixSeconds`. */
        fun tokenQuery(secret: SpotifyTotpSecret, unixSeconds: Long): List<Pair<String, String>> {
            val code = SpotifyTotp.totp(SpotifyTotp.key(secret.cipher), unixSeconds)
            return listOf(
                "reason" to "init", "productType" to "web-player", "totp" to code, "totpServer" to code,
                "totpVer" to secret.version.toString(),
            )
        }

        private fun parseJson(text: String): JsonElement = try {
            SonarJson.parseToJsonElement(text)
        } catch (_: IllegalArgumentException) {
            throw ServiceError(BAD_REPLY)
        }

        /** Ответ `api/token` → токен или понятная ошибка (без `sp_dc` в тексте). */
        fun parseToken(status: Int, body: String, nowMs: Long): SpotifyWebToken {
            // «totp» ищем только в ответе с ошибкой: в удачном случайный accessToken может его содержать
            val failed = status !in HTTP_OK until HTTP_MULTIPLE
            if (status == HTTP_BAD_REQUEST || (failed && body.lowercase().contains("totp"))) throw ServiceError(TOTP_STALE)
            if (failed) throw ServiceError.http("Spotify", status)
            val json = parseJson(body)
            val token = json["accessToken"].string?.takeIf { it.isNotEmpty() && json["isAnonymous"].bool != true }
                ?: throw ServiceError(SP_DC_BAD)
            val expires = json["accessTokenExpirationTimestampMs"].long ?: (nowMs + DEFAULT_TOKEN_LIFE_MS)
            return SpotifyWebToken(token, expires)
        }
    }
}

/** Страница исполнителя Spotify: шапка, популярные, альбомы. */
class SpotifyArtistPage(val artist: Artist, val top: List<Track>, val albums: List<Album>)
