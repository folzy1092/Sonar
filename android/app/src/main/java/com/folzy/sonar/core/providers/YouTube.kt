package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServicePlaylist
import com.folzy.sonar.core.model.SearchResults
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.net.HttpStatus
import java.security.MessageDigest
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// YouTube Music через InnerTube — порт `ios/Sonar/Core/Providers/YouTube.swift` (на ПК —
// `windows/src-tauri/src/providers/youtube/{mod,auth}.rs`, окно входа — `login.rs`). **Менять во всех местах: iOS, Windows, Android.**
// Каталог, похожие и поток работают гостем; «Лайки» и плейлисты библиотеки — с cookie. Поток берётся клиентом VISIONOS (без
// подписи cookie), формат — только AAC (паритет с iPhone). Сеть — только через общий `Http` (сторож офлайна); аудио играет
// телефон со своего IP, сервер Sonar его не проксирует. Cookie — секрет: живёт только в защищённом хранилище, в строку и
// в журнал не попадает.

/** Cookie входа в music.youtube.com. Секрет: в описание не печатается. */
@Serializable
data class YouTubeCreds(val cookie: String) {
    override fun toString(): String = "YouTubeCreds(cookie: <скрыт>)"
}

/**
 * Вход YouTube Music по cookie браузера (как `auth.rs`): из cookie берём `SAPISID` (или `__Secure-3PAPISID`) и подписываем
 * каждый запрос `Authorization: SAPISIDHASH <ts>_<sha1>` — так делает сам music.youtube.com.
 */
object YouTubeAuth {
    /** Адрес сайта, с которого «пришёл» запрос, — часть подписи. */
    const val ORIGIN = "https://music.youtube.com"

    /** Cookie, по которым видно, что вход выполнен (любая годится для подписи). */
    val sapisidNames = listOf("SAPISID", "__Secure-3PAPISID")

    /** Страница входа Google, после которой браузер возвращается на music.youtube.com (как на ПК, `login.rs`). */
    const val LOGIN_URL = "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fmusic.youtube.com%2F"

    /** Хост, на котором вход считается завершённым. */
    const val MUSIC_HOST = "music.youtube.com"

    private const val SHA1_HEX_BYTE = "%02x"
    private const val FIRST_PRINTABLE = 0x20
    private const val LAST_PRINTABLE = 0x7E

    /** Значение cookie `name` из строки вида `a=1; b=2`. */
    fun cookieValue(cookie: String, name: String): String? {
        for (part in cookie.split(";")) {
            val trimmed = part.trim()
            val eq = trimmed.indexOf('=')
            if (eq < 0 || trimmed.substring(0, eq).trim() != name) continue
            return trimmed.substring(eq + 1).trim().takeIf { it.isNotEmpty() }
        }
        return null
    }

    fun sapisid(cookie: String): String? = sapisidNames.firstNotNullOfOrNull { cookieValue(cookie, it) }

    /** `SAPISIDHASH <ts>_<sha1(ts + " " + SAPISID + " " + origin)>`. */
    fun sapisidHash(sapisid: String, timestamp: Long): String {
        val digest = MessageDigest.getInstance("SHA-1").digest("$timestamp $sapisid $ORIGIN".toByteArray())
        val hex = digest.joinToString("") { SHA1_HEX_BYTE.format(it) }
        return "SAPISIDHASH ${timestamp}_$hex"
    }

    /**
     * Вставленный cookie → одна строка `a=1; b=2`. Принимает заголовок целиком (`Cookie: …`), переносы строк и лишние `;`.
     * Без `SAPISID` — понятная ошибка (сам cookie в текст не попадает). Символы вне печатного ASCII в заголовок не годятся —
     * тоже ошибка: иначе запрос упал бы уже в сети.
     */
    fun normalize(raw: String): String {
        var body = raw.trim()
        for (prefix in listOf("Cookie:", "cookie:")) {
            if (body.startsWith(prefix)) {
                body = body.removePrefix(prefix)
                break
            }
        }
        val cookie = body.split(';', '\n', '\r')
            .map { it.trim() }
            .filter { it.contains("=") && !it.startsWith("=") }
            .joinToString("; ")
        if (cookie.isEmpty()) throw ServiceError("Вставь cookie YouTube Music")
        if (cookie.any { it.code !in FIRST_PRINTABLE..LAST_PRINTABLE }) {
            throw ServiceError("В cookie лишние символы — скопируй cookie заново")
        }
        if (sapisid(cookie) == null) {
            throw ServiceError("В cookie нет SAPISID — войди на music.youtube.com и скопируй cookie заново")
        }
        return cookie
    }

    /**
     * Cookie окна входа (имя, значение) → строка `a=1; b=2` — порт `yt_cookie_header` из `login.rs`. Пустые имена и значения
     * выкидываются; без `SAPISID` / `__Secure-3PAPISID` вход ещё не завершён — null.
     */
    fun cookieHeader(pairs: List<Pair<String, String>>): String? {
        val header = pairs
            .filter { it.first.isNotEmpty() && it.second.isNotEmpty() }
            .joinToString("; ") { "${it.first}=${it.second}" }
        return if (sapisid(header) == null) null else header
    }
}

/**
 * Клиент YouTube Music. `apiBase`, `playerUrl` и часы — для тестов (MockWebServer, подпись по известному времени).
 * Вкладки поиска (`searchMore`) отдаёт как [SearchResults].
 */
class YouTube(
    /** Без cookie работают поиск, страницы и поток; библиотеке нужен вход. */
    private val creds: YouTubeCreds? = null,
    private val apiBase: String = API,
    private val playerUrl: String = PLAYER,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / MILLIS_IN_SECOND },
) {
    /** Запрос к InnerTube сайта; с cookie — подписанный. */
    private suspend fun post(endpoint: String, fields: Map<String, JsonElement>): JsonElement {
        val body = JsonObject(fields + ("context" to remixContext()))
        val headers = mutableMapOf(
            "User-Agent" to Http.BROWSER_AGENT,
            "Origin" to YouTubeAuth.ORIGIN,
            "Referer" to "${YouTubeAuth.ORIGIN}/",
        )
        if (creds != null) {
            val sapisid = YouTubeAuth.sapisid(creds.cookie)
                ?: throw ServiceError("YouTube Music: в cookie нет SAPISID — войди заново")
            headers["Cookie"] = creds.cookie
            headers["Authorization"] = YouTubeAuth.sapisidHash(sapisid, nowSeconds())
            headers["X-Origin"] = YouTubeAuth.ORIGIN
            headers["X-Goog-AuthUser"] = "0"
        }
        return service { Http.postJson("$apiBase/$endpoint?prettyPrint=false", body, headers) }
    }

    private suspend fun searchRaw(query: String, params: String): JsonElement =
        post("search", mapOf("query" to JsonPrimitive(query), "params" to JsonPrimitive(params)))

    suspend fun search(query: String, limit: Int): List<Track> =
        YTParse.searchTracks(searchRaw(query, SEARCH_SONGS)).take(limit)

    /** Исполнители, альбомы и плейлисты для вкладок поиска (три запроса разом). */
    suspend fun searchMore(query: String, limit: Int): SearchResults = coroutineScope {
        val artists = async { searchRaw(query, SEARCH_ARTISTS) }
        val albums = async { searchRaw(query, SEARCH_ALBUMS) }
        val lists = async { searchRaw(query, SEARCH_PLAYLISTS) }
        SearchResults(
            artists = YTParse.searchArtists(artists.await()).take(limit),
            albums = YTParse.searchAlbums(albums.await()).take(limit),
            playlists = YTParse.searchPlaylists(lists.await()).take(limit),
        )
    }

    suspend fun artist(channelId: String): YouTubeArtistPage {
        requireBrowseId(channelId)
        return YTParse.artistPage(post("browse", mapOf("browseId" to JsonPrimitive(channelId))), channelId)
    }

    suspend fun album(browseId: String): AlbumPage {
        requireBrowseId(browseId)
        return YTParse.albumPage(post("browse", mapOf("browseId" to JsonPrimitive(browseId))), browseId)
    }

    /** Плейлист (`listId` без `VL`; `likes` — «Понравившиеся», нужен вход) до `max` треков. */
    suspend fun playlist(listId: String, max: Int): PlaylistContents {
        if (listId != LIKES_ID) requireBrowseId(listId)
        val browse = if (listId == LIKES_ID) YTParse.LIKES_BROWSE_ID else "VL$listId"
        val first = YTParse.playlistPage(post("browse", mapOf("browseId" to JsonPrimitive(browse))), listId)
        var tracks = first.tracks
        var token = first.next
        var pages = 0
        while (token != null && tracks.size < max && pages < MAX_PAGES) {
            val page = YTParse.continuationPage(post("browse", mapOf("continuation" to JsonPrimitive(token))))
            if (page.tracks.isEmpty()) break
            tracks = tracks + page.tracks
            token = page.next
            pages += 1
        }
        tracks = tracks.take(max)
        var head = first.playlist
        if (listId == LIKES_ID) head = head.copy(title = LIKES_TITLE, trackCount = maxOf(head.trackCount, tracks.size))
        if (head.trackCount == 0) head = head.copy(trackCount = tracks.size)
        return PlaylistContents(head, tracks)
    }

    /** Очередь «радио» по треку (`RDAMVM<id>`) — похожие треки. */
    private suspend fun radioPanel(videoId: String): JsonElement {
        requireVideoId(videoId)
        val body = mapOf(
            "videoId" to JsonPrimitive(videoId),
            "playlistId" to JsonPrimitive("RDAMVM$videoId"),
            "isAudioOnly" to JsonPrimitive(true),
            "enablePersistentPlaylistPanel" to JsonPrimitive(true),
            "tunerSettingValue" to JsonPrimitive("AUTOMIX_SETTING_NORMAL"),
        )
        return post("next", body)
    }

    suspend fun similar(videoId: String): List<Track> = YTParse.nextTracks(radioPanel(videoId), videoId)

    suspend fun sharedTrack(videoId: String): Track? {
        return YTParse.findAll(radioPanel(videoId), "playlistPanelVideoRenderer")
            .asSequence().mapNotNull(YTParse::trackOfPanel).firstOrNull { it.ref == "yt:$videoId" }
    }

    /** Плейлисты библиотеки (нужен вход), без «Понравившихся». */
    suspend fun libraryPlaylists(): List<ServicePlaylist> =
        YTParse.libraryPlaylists(post("browse", mapOf("browseId" to JsonPrimitive("FEmusic_liked_playlists"))))

    /** Аккаунт по cookie: имя, аватар, YouTube Premium. */
    suspend fun account(): ServiceAccount {
        if (creds == null) throw ServiceError("YouTube Music не подключён")
        return YTParse.account(post("account/account_menu", emptyMap()))
    }

    /** Ответ `player` клиентом VISIONOS (гостем: подпись cookie этот клиент не принимает). */
    suspend fun player(videoId: String, visitor: String): JsonElement {
        requireVideoId(videoId)
        val headers = mapOf(
            "User-Agent" to VISION_AGENT,
            "X-YouTube-Client-Name" to VISION_CLIENT_ID,
            "X-YouTube-Client-Version" to VISION_VERSION,
            "X-Goog-Visitor-Id" to visitor,
        )
        return service { Http.postJson(playerUrl, playerBody(videoId, visitor), headers) }
    }

    /** Ссылка на аудио: «Высокое» — AAC 256, если есть, иначе 128; «Обычное» — AAC 128. */
    suspend fun stream(videoId: String, visitor: String, high: Boolean): StreamSource {
        val formats = YTParse.playerFormats(player(videoId, visitor))
        val format = YTParse.pickFormat(formats, high) ?: throw ServiceError("YouTube Music: у трека нет аудио AAC")
        return StreamSource.File(format.url, YTParse.qualityLabel(format))
    }

    private suspend fun <T> service(block: suspend () -> T): T = try {
        block()
    } catch (e: HttpStatus) {
        throw e.toServiceError(NAME)
    }

    companion object {
        const val API = "https://music.youtube.com/youtubei/v1"
        const val PLAYER = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"
        const val REMIX_VERSION = "1.20251110.01.00"
        const val VISION_VERSION = "0.1"
        const val VISION_CLIENT_ID = "101"
        const val VISION_AGENT = "Mozilla/5.0 (iPad; CPU OS 16_7_10 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko)"

        /** Фильтры поиска WEB_REMIX: песни, исполнители, альбомы, плейлисты. */
        const val SEARCH_SONGS = "EgWKAQIIAWoKEAkQBRAKEAMQBA=="
        const val SEARCH_ARTISTS = "EgWKAQIgAWoKEAkQChAFEAMQBA=="
        const val SEARCH_ALBUMS = "EgWKAQIYAWoKEAkQChAFEAMQBA=="
        const val SEARCH_PLAYLISTS = "EgeKAQQoAEABagoQAxAEEAoQCRAF"

        /** Страниц продолжения плейлиста за один раз (по ~100 треков). */
        const val MAX_PAGES = 30
        const val LIKES_TITLE = "Лайки YouTube Music"
        const val LIKES_ID = "likes"
        const val NOT_CONNECTED = "YouTube Music не подключён — открой Профиль → Сервисы"
        private const val HL = "ru"
        private const val GL = "LV"
        private const val NAME = "YouTube Music"
        private const val MILLIS_IN_SECOND = 1000L

        fun remixContext(): JsonObject = JsonObject(
            mapOf(
                "client" to JsonObject(
                    mapOf(
                        "clientName" to JsonPrimitive("WEB_REMIX"),
                        "clientVersion" to JsonPrimitive(REMIX_VERSION),
                        "hl" to JsonPrimitive(HL),
                        "gl" to JsonPrimitive(GL),
                    ),
                ),
            ),
        )

        /** Тело запроса `player` клиентом VISIONOS. */
        fun playerBody(videoId: String, visitor: String): JsonObject = JsonObject(
            mapOf(
                "context" to JsonObject(
                    mapOf(
                        "client" to JsonObject(
                            mapOf(
                                "clientName" to JsonPrimitive("VISIONOS"),
                                "clientVersion" to JsonPrimitive(VISION_VERSION),
                                "deviceMake" to JsonPrimitive("Apple"),
                                "deviceModel" to JsonPrimitive("RealityDevice14,1"),
                                "osName" to JsonPrimitive("visionOS"),
                                "osVersion" to JsonPrimitive("1.3.21O771"),
                                "hl" to JsonPrimitive(HL),
                                "gl" to JsonPrimitive(GL),
                                "visitorData" to JsonPrimitive(visitor),
                            ),
                        ),
                    ),
                ),
                "videoId" to JsonPrimitive(videoId),
                "contentCheckOk" to JsonPrimitive(true),
                "racyCheckOk" to JsonPrimitive(true),
            ),
        )

        /** `visitorData` гостя — без неё `player` чаще просит «подтверди, что ты не бот». */
        suspend fun visitorData(apiBase: String = API): String {
            val body = JsonObject(mapOf("context" to remixContext(), "browseId" to JsonPrimitive("FEmusic_home")))
            val headers = mapOf("User-Agent" to Http.BROWSER_AGENT, "Origin" to YouTubeAuth.ORIGIN)
            val json = try {
                Http.postJson("$apiBase/browse?prettyPrint=false", body, headers)
            } catch (e: HttpStatus) {
                throw e.toServiceError(NAME)
            }
            return json["responseContext"]["visitorData"].string?.takeIf { it.isNotEmpty() }
                ?: throw ServiceError("YouTube Music: не выдал visitorData")
        }

        /** id видео из ref — только проверенный, 11 символов `[A-Za-z0-9_-]`. */
        fun requireVideoId(id: String) {
            if (!YTParse.isVideoId(id)) throw ServiceError("YouTube Music: неверный id трека")
        }

        private fun requireBrowseId(id: String) {
            if (!YTParse.isBrowseId(id)) throw ServiceError("YouTube Music: неверная ссылка")
        }
    }
}
