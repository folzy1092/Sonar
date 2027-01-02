package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServicePlaylist
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.model.bool
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.idString
import com.folzy.sonar.core.model.int
import com.folzy.sonar.core.model.isNull
import com.folzy.sonar.core.model.isObject
import com.folzy.sonar.core.model.items
import com.folzy.sonar.core.model.long
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.net.HttpStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

// SoundCloud через api-v2: поиск, трек, ссылка на поток, похожие, плейлисты, лайки. Порт
// `ios/Sonar/Core/Providers/SoundCloud.swift` (там — порт `windows/src-tauri/src/providers/soundcloud.rs`).
// Правила разбора (ref-ы, выбор потока, подпись качества, `Unplayable`) — **менять во всех местах: iOS, Windows, Android.**
// Сеть — только через `Http` (общий клиент с сторожем офлайна); свой `OkHttpClient` — только `Http.client.newBuilder()`
// в тестах. Базовые адреса — параметры, чтобы гонять разбор на MockWebServer.

/** Ключи SoundCloud: публичный client_id и необязательный `oauth_token` (как `SoundCloudCreds` в `MusicCore.swift`). */
@Serializable
data class SoundCloudCreds(
    val clientId: String,
    val oauthToken: String? = null,
)

/** Трек из поиска и его сырой JSON: в нём данные для потока. */
data class TrackHit(val track: Track, val json: JsonElement)

/** Вкладки поиска «Исполнители», «Альбомы», «Плейлисты». */
data class MoreResults(
    val artists: List<Artist>,
    val albums: List<Album>,
    val playlists: List<ServicePlaylist>,
)

/** Плейлист или альбом целиком: шапка и сырой JSON всех треков по порядку. */
data class PlaylistPage(val head: JsonElement, val tracks: List<JsonElement>)

class SoundCloud(
    val clientId: String,
    /** OAuth-токен необязателен: без него играют только открытые треки. */
    val oauthToken: String? = null,
    private val apiBase: String = API,
    private val client: OkHttpClient = Http.client,
) {
    private suspend fun get(url: String, query: List<Pair<String, String>> = emptyList()): JsonElement {
        val headers = buildMap {
            put("User-Agent", Http.BROWSER_AGENT)
            if (!oauthToken.isNullOrEmpty()) put("Authorization", "OAuth $oauthToken")
        }
        return serviceCall { Http.getJson(url, listOf("client_id" to clientId) + query, headers, client) }
    }

    /** Проверка ключей: с токеном — профиль, без — пробный поиск. */
    suspend fun account(): ServiceAccount {
        if (!oauthToken.isNullOrEmpty()) {
            val me = get("$apiBase/me")
            return ServiceAccount(name = me["username"].string, avatarUrl = me["avatar_url"].string, uid = me["id"].idString)
        }
        get("$apiBase/search/tracks", listOf("q" to "a", "limit" to "1"))
        return ServiceAccount()
    }

    /** Поиск треков. Вместе с моделью — сырой JSON: в нём данные для потока. */
    suspend fun search(query: String, limit: Int): List<TrackHit> {
        val data = get("$apiBase/search/tracks", listOf("q" to query, "limit" to "$limit"))
        return data["collection"].items.mapNotNull { json -> parseTrack(json)?.let { TrackHit(it, json) } }
    }

    /** Исполнители, альбомы и плейлисты для вкладок поиска; упавшая вкладка — пустая, остальные живут. */
    suspend fun searchMore(query: String, limit: Int): MoreResults = coroutineScope {
        val params = listOf("q" to query, "limit" to "$limit")
        val users = async { attempt { get("$apiBase/search/users", params) } }
        val albums = async { attempt { get("$apiBase/search/albums", params) } }
        val lists = async { attempt { get("$apiBase/search/playlists_without_albums", params) } }
        MoreResults(
            artists = users.await()?.get("collection")?.items?.mapNotNull(::parseArtist).orEmpty(),
            albums = albums.await()?.get("collection")?.items?.mapNotNull(::parseAlbum).orEmpty(),
            playlists = lists.await()?.get("collection")?.items?.mapNotNull(::parsePlaylist).orEmpty(),
        )
    }

    suspend fun user(id: String): JsonElement = get("$apiBase/users/$id")

    suspend fun topTracks(id: String, limit: Int): List<JsonElement> =
        get("$apiBase/users/$id/toptracks", listOf("limit" to "$limit"))["collection"].items

    /** Все треки пользователя (до max) страницами по `next_href` — порт `user_tracks` ПК (`soundcloud.rs`). */
    suspend fun allUserTracks(id: String, max: Int): List<JsonElement> {
        val out = mutableListOf<JsonElement>()
        var page = get("$apiBase/users/$id/tracks", listOf("limit" to "200", "linked_partitioning" to "true"))
        while (true) {
            out += page["collection"].items
            val next = page["next_href"].string
            if (out.size >= max || next == null) break
            page = get(next)
        }
        return out.take(max)
    }

    /** Похожие исполнители (`/users/{id}/relatedartists`). */
    suspend fun relatedArtists(id: String): List<Artist> =
        get("$apiBase/users/$id/relatedartists", listOf("limit" to "20"))["collection"].items.mapNotNull(::parseArtist)

    /** Последние заливы пользователя, новые первыми — для «Новинок» (`release_feed`). */
    suspend fun userTracks(id: String, limit: Int): List<JsonElement> =
        get("$apiBase/users/$id/tracks", listOf("limit" to "$limit"))["collection"].items

    suspend fun userAlbums(id: String): List<Album> =
        get("$apiBase/users/$id/albums", listOf("limit" to "30"))["collection"].items.mapNotNull(::parseAlbum)

    /** Что пользователь репостнул (`/stream/users/{id}/reposts`) — раздел «Репосты» на странице исполнителя. */
    suspend fun userReposts(id: String, limit: Int): List<JsonElement> =
        repostTracks(get("$apiBase/stream/users/$id/reposts", listOf("limit" to "$limit")))

    /** Свои плейлисты пользователя (без альбомов) — фантомные плейлисты в медиатеке. */
    suspend fun userPlaylists(id: String): List<ServicePlaylist> =
        get("$apiBase/users/$id/playlists_without_albums", listOf("limit" to "50"))["collection"].items.mapNotNull(::parsePlaylist)

    /**
     * Плейлист или альбом целиком: шапка + сырой JSON всех треков по порядку. SoundCloud отдаёт целиком
     * только первые треки, остальные — заглушки с id: дозапрашиваем по 50.
     */
    suspend fun playlist(id: String): PlaylistPage {
        val head = get("$apiBase/playlists/$id", listOf("representation" to "full"))
        return PlaylistPage(head, fillStubs(head["tracks"].items))
    }

    /** Exactly the first page: onboarding never downloads a whole library to pick eight artists. */
    internal suspend fun firstLikedTracks(id: String, limit: Int): List<JsonElement> =
        get("$apiBase/users/$id/track_likes", listOf("limit" to limit.toString(), "linked_partitioning" to "1"))["collection"]
            .items.map { it["track"] }.filter { it.isObject }.take(limit)

    /** Лайки пользователя (до max, новые первыми), постранично по `next_href`. */
    suspend fun userLikes(id: String, max: Int): List<JsonElement> {
        val out = mutableListOf<JsonElement>()
        var url = "$apiBase/users/$id/track_likes?limit=200&linked_partitioning=1"
        while (true) {
            val page = get(url)
            out += page["collection"].items.map { it["track"] }.filter { it.isObject }
            val next = page["next_href"].string
            if (next == null || out.size >= max) break
            url = next
        }
        return out.take(max)
    }

    private suspend fun fillStubs(items: List<JsonElement>): List<JsonElement> {
        val missing = items.filter { it["title"].isNull }.mapNotNull { it["id"].long }
        val full = HashMap<Long, JsonElement>()
        for (chunk in missing.chunked(ID_PAGE)) {
            for (track in get("$apiBase/tracks", listOf("ids" to chunk.joinToString(","))).items) {
                track["id"].long?.let { full[it] = track }
            }
        }
        return items.mapNotNull { item -> if (item["title"].isNull) item["id"].long?.let(full::get) else item }
    }

    /** Похожие треки (`/tracks/{id}/related`) — кандидаты для волны и «Авто похожих». */
    suspend fun related(id: String, limit: Int): List<JsonElement> =
        get("$apiBase/tracks/$id/related", listOf("limit" to "$limit"))["collection"].items

    /** Что за адресом soundcloud.com (трек, плейлист / альбом, пользователь). */
    suspend fun resolve(url: String): JsonElement {
        try {
            return get("$apiBase/resolve", listOf("url" to url))
        } catch (error: ServiceError) {
            // 404 на `/resolve` — адрес не нашёлся, а не «трек удалён»: сам трек по id отвечает другим путём
            if (error.message.endsWith("(HTTP 404)")) throw ServiceError("SoundCloud: по ссылке ничего не нашлось")
            throw error
        }
    }

    suspend fun trackJson(id: String): JsonElement = get("$apiBase/tracks/$id")

    /** Треки по id пачкой (`/tracks?ids=`, до 50 за запрос) — для очереди «Продолжить с …». */
    suspend fun tracksJson(ids: List<String>): List<JsonElement> {
        val out = mutableListOf<JsonElement>()
        for (chunk in ids.chunked(ID_PAGE)) out += get("$apiBase/tracks", listOf("ids" to chunk.joinToString(","))).items
        return out
    }

    private fun isMediaEndpoint(url: String): Boolean {
        val endpoint = url.toHttpUrlOrNull() ?: return false
        val origin = apiBase.toHttpUrlOrNull() ?: return false
        return endpoint.scheme == origin.scheme && endpoint.host == origin.host && endpoint.port == origin.port &&
            endpoint.username.isEmpty() && endpoint.password.isEmpty() &&
            (apiBase != API || endpoint.scheme == "https" && endpoint.port == 443)
    }

    /** Выбираем вариант из свежей карточки текущего клиента. Зеркало SoundCloud.playback в iOS. */
    internal fun playbackVariant(track: JsonElement): JsonElement? {
        val policy = track["policy"].string
        if (!knownPlaybackPolicy(track)) return null
        if (oauthToken.isNullOrEmpty() && track["sharing"].string != "public") return null
        val explicitRequired = oauthToken.isNullOrEmpty() || policy == "MONETIZE"
        if (track["streamable"].bool != true && (explicitRequired || !track["streamable"].isNull)) return null
        if (track["track_authorization"].string.isNullOrBlank()) return null
        return pickTranscoding(track) { item ->
            (!previewOnly(track) || item["snipped"].bool == true) && isMediaEndpoint(item["url"].string.orEmpty())
        }
    }

    /** JSON трека → ссылка на поток (вариант выбирает `pickTranscoding`). */
    suspend fun stream(track: JsonElement): StreamSource {
        if (track["policy"].string == "BLOCK") throw Unplayable(FallbackReason.Unavailable, "SoundCloud: поток недоступен")
        val transcoding = pickTranscoding(track)
            ?: throw Unplayable(FallbackReason.Unavailable, "SoundCloud: у трека нет доступного потока")
        return stream(track, transcoding)
    }

    /** Ссылка на поток выбранного варианта (для скачивания — `pickProgressive`). */
    suspend fun stream(track: JsonElement, transcoding: JsonElement): StreamSource {
        val url = transcoding["url"].string ?: throw ServiceError("SoundCloud: пустая ссылка потока")
        if (!isMediaEndpoint(url)) throw ServiceError("SoundCloud: неверный адрес потока")
        if (track["policy"].string == "BLOCK" || track["policy"].string == "SNIP" && transcoding["snipped"].bool != true) {
            throw Unplayable(FallbackReason.Unavailable, "SoundCloud: поток недоступен")
        }
        val auth = track["track_authorization"].string?.takeIf { it.isNotBlank() }
            ?: throw ServiceError("SoundCloud: нет разрешения на поток")
        val data = get(url, listOf("track_authorization" to auth))
        val link = data["url"].string?.takeIf { it.toHttpUrlOrNull() != null } ?: throw ServiceError("SoundCloud: поток без ссылки")
        val quality = qualityLabel(transcoding)
        return if (transcoding["format"]["protocol"].string == "progressive") {
            StreamSource.File(link, quality)
        } else {
            StreamSource.Hls(link, quality)
        }
    }

    companion object {
        const val API = "https://api-v2.soundcloud.com"
        const val SITE = "https://soundcloud.com/"
        private const val ID_PAGE = 50
        private const val CLIENT_ID_LENGTH = 32
        private const val ASSETS_PREFIX = "https://a-v2.sndcdn.com/assets/"
        private const val DEFAULT_KBPS = 128

        /** Сервис ответил, но без аккаунта: ключ проверить не вышло, о самом ключе это не говорит. */
        const val UNVERIFIED = "SoundCloud: не удалось проверить аккаунт"

        /** Десктопный агент: с мобильным soundcloud.com уводит на m.soundcloud.com, где нужных скриптов нет. */
        const val CLIENT_ID_AGENT = Http.DESKTOP_AGENT

        // MARK: Публичный client_id

        /**
         * Публичный client_id с soundcloud.com (как `_sc_refresh_client_id` в selfbot): страница → скрипты
         * `a-v2.sndcdn.com/assets/…js` с конца → `client_id:"<32 символа>"`.
         */
        suspend fun publicClientId(site: String = SITE, client: OkHttpClient = Http.client): String {
            suspend fun text(url: String): String =
                serviceCall { Http.data(Http.get(url, headers = mapOf("User-Agent" to CLIENT_ID_AGENT)), client) }.decodeToString()

            val page = text(site)
            for (source in scriptUrls(page).asReversed()) {
                val id = attempt { text(source) }?.let(::findClientId)
                if (id != null) return id
            }
            throw ServiceError("SoundCloud: не нашёл client_id на сайте — вставь свой в Профиль → Сервисы")
        }

        fun scriptUrls(html: String): List<String> {
            val out = mutableListOf<String>()
            var from = 0
            while (true) {
                val start = html.indexOf(ASSETS_PREFIX, from)
                if (start < 0) break
                val quote = html.indexOf('"', start)
                val end = if (quote < 0) html.length else quote
                val candidate = html.substring(start, end)
                if (candidate.endsWith(".js")) out += candidate
                from = end
            }
            return out
        }

        fun findClientId(js: String): String? {
            for (pattern in listOf("client_id:\"", "client_id=\"")) {
                var from = 0
                while (true) {
                    val found = js.indexOf(pattern, from)
                    if (found < 0) break
                    val begin = found + pattern.length
                    var end = begin
                    while (end < js.length && js[end].isAsciiAlphanumeric()) end++
                    if (end - begin == CLIENT_ID_LENGTH && js.getOrNull(end) == '"') return js.substring(begin, end)
                    from = begin
                }
            }
            return null
        }

        private fun Char.isAsciiAlphanumeric() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

        // MARK: Разбор JSON

        /** Из ленты репостов — только треки (репосты плейлистов мимо), каждый один раз, по порядку. Как Rust `repost_tracks`. */
        fun repostTracks(page: JsonElement): List<JsonElement> {
            val seen = HashSet<Long>()
            return page["collection"].items
                .filter { it["type"].string?.startsWith("track") ?: true }
                .map { it["track"] }
                .filter { track -> track.isObject && (track["id"].long?.let { seen.add(it) } ?: false) }
        }

        /** Дата выхода трека SoundCloud: релиз, показанная или загрузки — `YYYY-MM-DD`. */
        fun releaseDate(json: JsonElement): String? =
            (json["release_date"].string ?: json["display_date"].string ?: json["created_at"].string)?.take(10)

        /** «aac_160k» → «AAC 160», mp3 → «MP3 128» (битрейт у mp3_* в пресете не пишут). */
        fun qualityLabel(transcoding: JsonElement): String {
            val codec = if ((transcoding["format"]["mime_type"].string ?: "").contains("mpeg")) "MP3" else "AAC"
            return "$codec ${kbps(transcoding["preset"].string ?: "")}"
        }

        private fun kbps(preset: String): Int =
            preset.split("_").firstNotNullOfOrNull { part -> if (part.endsWith("k")) part.dropLast(1).toIntOrNull() else null }
                ?: DEFAULT_KBPS

        private const val SCORE_HLS_AAC = 3000
        private const val SCORE_PROGRESSIVE_MP3 = 2000
        private const val SCORE_HLS_MP3 = 1000
        private const val SNIPPET_PENALTY = 10_000

        /**
         * Лучшее, что умеет плеер: AAC HLS (больший битрейт) → mp3 файлом → mp3 HLS. DRM и Opus пропускаем;
         * превью 30 с — только если другого нет.
         */
        fun pickTranscoding(track: JsonElement, accepting: (JsonElement) -> Boolean = { true }): JsonElement? {
            fun score(t: JsonElement): Int? {
                val proto = t["format"]["protocol"].string ?: return null
                val mime = t["format"]["mime_type"].string ?: return null
                val base = when {
                    proto == "hls" && mime.startsWith("audio/mp4") -> SCORE_HLS_AAC
                    proto == "progressive" && mime == "audio/mpeg" -> SCORE_PROGRESSIVE_MP3
                    proto == "hls" && mime == "audio/mpeg" -> SCORE_HLS_MP3
                    else -> return null
                }
                val total = base + kbps(t["preset"].string ?: "")
                return if (t["snipped"].bool == true) total - SNIPPET_PENALTY else total
            }
            return track["media"]["transcodings"].items
                .filter(accepting)
                .mapNotNull { t -> score(t)?.let { it to t } }
                .maxByOrNull { it.first }?.second
        }

        // MONETIZE не определяет формат. Для воспроизведения нужны streamable и подходящий вариант.
        internal fun knownPlaybackPolicy(track: JsonElement): Boolean {
            val access = track["access"]
            return track["policy"].string in setOf("ALLOW", "SNIP", "MONETIZE") &&
                (access.isNull || access.string == "playable" || access.string == "preview")
        }

        private fun previewOnly(track: JsonElement): Boolean =
            track["policy"].string == "SNIP" || track["access"].string == "preview"

        /** Only affirmative public metadata, same ID and available non-DRM variant. */
        fun publicStreamTrack(track: JsonElement, id: String): Boolean =
            track["id"].idString == id && knownPlaybackPolicy(track) &&
                track["sharing"].string == "public" && track["streamable"].bool == true &&
                !track["track_authorization"].string.isNullOrBlank() && pickTranscoding(track) != null &&
                (!previewOnly(track) || pickTranscoding(track)?.get("snipped")?.bool == true)

        fun publicFullTrack(track: JsonElement, id: String): Boolean =
            publicStreamTrack(track, id) && !isSnippet(track)

        /** Играть можно только отрывок: `policy: SNIP` (без Go+) или лучший вариант потока — обрезанный. */
        fun isSnippet(track: JsonElement): Boolean =
            track["policy"].string == "SNIP" || pickTranscoding(track)?.get("snipped")?.bool == true

        /** Прямой mp3 файлом (`progressive`, не превью) — его можно скачать; у многих треков его нет, только HLS. */
        fun pickProgressive(track: JsonElement): JsonElement? =
            track["media"]["transcodings"].items.firstOrNull { t ->
                t["format"]["protocol"].string == "progressive" && t["format"]["mime_type"].string == "audio/mpeg" &&
                    t["snipped"].bool != true
            }

        fun parseTrack(json: JsonElement): Track? {
            val id = json["id"].long ?: return null
            val title = json["title"].string ?: return null
            val user = json["user"]
            val name = user["username"].string ?: ""
            return Track(
                ref = "sc:$id",
                title = title,
                artist = name,
                artists = listOf(ArtistRef(ref = "sca:${user["id"].long ?: 0}", name = name, avatarUrl = user["avatar_url"].string)),
                album = null,
                durationMs = json["full_duration"].int ?: json["duration"].int ?: 0,
                coverUrl = (json["artwork_url"].string ?: user["avatar_url"].string)?.let(::bigArtwork),
                url = json["permalink_url"].string,
                explicit = json["publisher_metadata"]["explicit"].bool ?: false,
                available = json["policy"].string != "BLOCK",
                plays = json["playback_count"].int,
                tags = tags(json),
                releaseYear = (json["release_year"].int ?: json["release_date"].string?.take(4)?.toIntOrNull())?.takeIf { it in 1000..9999 },
            )
        }

        fun parseArtist(json: JsonElement): Artist? {
            val id = json["id"].long ?: return null
            val name = json["username"].string ?: return null
            return Artist(
                ref = "sca:$id",
                name = name,
                avatarUrl = json["avatar_url"].string?.let(::bigArtwork),
                followers = json["followers_count"].int,
                url = json["permalink_url"].string,
            )
        }

        /** Обложка плейлиста: своя, иначе первого трека. */
        private fun playlistCover(json: JsonElement): String? =
            (json["artwork_url"].string ?: json["tracks"][0]["artwork_url"].string)?.let(::bigArtwork)

        /** Альбом SoundCloud — плейлист с `set_type` album/ep; ref `scalb:<id>`. */
        fun parseAlbum(json: JsonElement): Album? {
            val id = json["id"].long ?: return null
            val title = json["title"].string ?: return null
            val user = json["user"]
            val name = user["username"].string ?: ""
            val date = json["release_date"].string ?: json["published_at"].string ?: json["created_at"].string ?: ""
            val released = if (date.length >= 10 && date[4] == '-') date.take(10) else null
            return Album(
                ref = "scalb:$id",
                title = title,
                artist = name,
                artists = user["id"].long?.let { listOf(ArtistRef(ref = "sca:$it", name = name, avatarUrl = user["avatar_url"].string)) }
                    ?: emptyList(),
                coverUrl = playlistCover(json),
                year = date.take(4).toIntOrNull(),
                released = released,
                trackCount = json["track_count"].int ?: 0,
                url = json["permalink_url"].string,
            )
        }

        fun parsePlaylist(json: JsonElement): ServicePlaylist? {
            val id = json["id"].long ?: return null
            val title = json["title"].string ?: return null
            return ServicePlaylist(
                ref = "scpl:$id",
                title = title,
                owner = json["user"]["username"].string ?: "",
                coverUrl = playlistCover(json),
                trackCount = json["track_count"].int ?: 0,
            )
        }

        /** `…-large.jpg` → `…-t500x500.jpg`. */
        fun bigArtwork(url: String): String = url.replace("-large.", "-t500x500.")

        /** Жанр и теги одной строкой в нижнем регистре — по ним волна понимает настроение. */
        fun tags(json: JsonElement): String? {
            val parts = listOf("genre", "tag_list").mapNotNull { json[it].string?.trim() }.filter { it.isNotEmpty() }
            return if (parts.isEmpty()) null else parts.joinToString(" ") { it.lowercase() }
        }

        /** Не 2xx — `ServiceError` с понятной причиной (`HttpStatus` → «SoundCloud: … (HTTP 401)»); остальное — как есть. */
        private suspend fun <T> serviceCall(block: suspend () -> T): T =
            try {
                block()
            } catch (status: HttpStatus) {
                throw status.toServiceError(SERVICE)
            }

        /** `try?` из Swift: любая ошибка — null, но отмена корутины не глотается. */
        private inline fun <T> attempt(block: () -> T): T? =
            try {
                block()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }

        private const val SERVICE = "SoundCloud"
    }
}
