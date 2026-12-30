package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.AlbumRef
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
import com.folzy.sonar.core.model.isObject
import com.folzy.sonar.core.model.items
import com.folzy.sonar.core.model.number
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.net.HttpStatus
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.json.JsonElement

// Яндекс Музыка: поиск, трек, артист, альбом, плейлисты, лайки, похожие, ссылка на mp3 и FLAC. Порт
// `ios/Sonar/Core/Providers/Yandex.swift`; заголовки и подписи — как `windows/src-tauri/src/providers/yandex.rs` и
// `server/tools/check_ym.py`. **Менять во всех местах: iOS, Windows, Android.**
// Запросы — с телефона; rotor не используем (банит из-за границы). Сеть — только через общий `Http` (сторож офлайна).
// Тексты ошибок — русские, как у Swift: на экран они идут через `ServiceErrorText` и `t()`.

/** Страница исполнителя: шапка, популярные треки, альбомы (`brief-info`). */
data class YandexArtistPage(val artist: Artist, val top: List<Track>, val albums: List<Album>)

/** Исполнители, альбомы и плейлисты для вкладок поиска. */
data class YandexSearchMore(val artists: List<Artist>, val albums: List<Album>, val playlists: List<ServicePlaylist>)

data class YandexAlbumPage(val album: Album, val tracks: List<Track>)

data class YandexPlaylistPage(val head: ServicePlaylist, val tracks: List<Track>)

/**
 * Клиент Яндекс Музыки с токеном `y0_…`. `baseUrl` и часы — для тестов (MockWebServer, подпись по известному времени).
 */
class Yandex(
    private val token: String,
    private val baseUrl: String = API,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / MILLIS_IN_SECOND },
) {
    private val headers: Map<String, String>
        get() = mapOf(
            "X-Yandex-Music-Client" to "YandexMusicAndroid/24023621",
            "User-Agent" to "Yandex-Music-API",
            "Accept-Language" to "ru",
            "Authorization" to "OAuth $token",
        )

    /** `HttpStatus` → понятная ошибка сервиса («Яндекс Музыка: … (HTTP 403)»); остальное — как есть. */
    private suspend fun <T> service(block: suspend () -> T): T = try {
        block()
    } catch (e: HttpStatus) {
        throw e.toServiceError(NAME)
    }

    private suspend fun get(path: String, query: List<Pair<String, String>> = emptyList()): JsonElement =
        service { Http.getJson(if (path.startsWith("http")) path else baseUrl + path, query, headers) }["result"]

    private suspend fun post(path: String, form: List<Pair<String, String>>): JsonElement =
        service { Http.postForm(baseUrl + path, form, headers) }["result"]

    suspend fun account(): ServiceAccount = parseAccount(get("/account/status"))

    suspend fun search(query: String, limit: Int): List<Track> {
        val data = get("/search", listOf("text" to query, "type" to "track", "page" to "0", "nocorrect" to "false"))
        return data["tracks"]["results"].items.mapNotNull(::parseTrack).take(limit)
    }

    /** Исполнители, альбомы и плейлисты для вкладок поиска (один запрос `type=all`). */
    suspend fun searchMore(query: String, limit: Int): YandexSearchMore {
        val data = get("/search", listOf("text" to query, "type" to "all", "page" to "0", "nocorrect" to "false"))
        return YandexSearchMore(
            artists = data["artists"]["results"].items.mapNotNull(::parseArtist).take(limit),
            albums = data["albums"]["results"].items.mapNotNull(::parseAlbum).take(limit),
            playlists = data["playlists"]["results"].items.mapNotNull(::parsePlaylist).take(limit),
        )
    }

    /** Артист: шапка, популярные треки, альбомы (`brief-info`). */
    suspend fun artist(id: String): YandexArtistPage {
        val data = get("/artists/$id/brief-info")
        val artist = parseArtist(data["artist"]) ?: throw ServiceError("Яндекс Музыка: артист не найден")
        return YandexArtistPage(
            artist = artist.copy(listeners = data["stats"]["lastMonthListeners"].int),
            top = data["popularTracks"].items.mapNotNull(::parseTrack),
            albums = data["albums"].items.mapNotNull(::parseAlbum),
        )
    }

    /** Все треки артиста страницами по 100 (до `max`) с датой выхода альбома — порт `artist_tracks` ПК (`yandex.rs`). */
    suspend fun artistTracks(id: String, max: Int): List<ArtistTrack> {
        val out = mutableListOf<ArtistTrack>()
        var page = 0
        while (true) {
            val data = get("/artists/$id/tracks", listOf("page" to "$page", "page-size" to "$ARTIST_PAGE_SIZE"))
            val list = data["tracks"].items
            if (list.isEmpty()) break
            out += artistTracksPage(list)
            page += 1
            val total = data["pager"]["total"].int ?: 0
            if (out.size >= max || out.size >= total) break
        }
        return out.take(max)
    }

    /** Похожие исполнители (`/artists/{id}/similar` → `similarArtists`). */
    suspend fun similarArtists(id: String): List<Artist> =
        get("/artists/$id/similar")["similarArtists"].items.mapNotNull(::parseArtist)

    suspend fun album(id: String): YandexAlbumPage {
        val data = get("/albums/$id/with-tracks")
        val album = parseAlbum(data) ?: throw ServiceError("Яндекс Музыка: альбом не найден")
        return YandexAlbumPage(album, data["volumes"].items.flatMap { it.items }.mapNotNull(::parseTrack))
    }

    suspend fun userPlaylists(uid: String): List<ServicePlaylist> =
        get("/users/$uid/playlists/list").items.mapNotNull(::parsePlaylist)

    /** Плейлист целиком: шапка и треки; пришли без данных — дозапрашиваем по id. */
    suspend fun playlist(uid: String, kind: String): YandexPlaylistPage {
        val data = get("/users/$uid/playlists/$kind", listOf("rich-tracks" to "true"))
        val head = parsePlaylist(data) ?: throw ServiceError("Яндекс Музыка: плейлист не найден")
        val items = data["tracks"].items
        if (items.all { it["track"].isObject }) return YandexPlaylistPage(head, items.mapNotNull { parseTrack(it["track"]) })
        return YandexPlaylistPage(head, tracks(items.mapNotNull { it["id"].idString }))
    }

    /** Лайки в Яндексе (до `max`, новые первыми). */
    suspend fun likes(uid: String, max: Int): List<Track> {
        val ids = get("/users/$uid/likes/tracks")["library"]["tracks"].items.mapNotNull { item ->
            val id = item["id"].idString ?: return@mapNotNull null
            item["albumId"].idString?.let { "$id:$it" } ?: id
        }
        return tracks(ids.take(max))
    }

    /** Похожие треки (`/tracks/{id}/similar`) — кандидаты своей волны. */
    suspend fun similar(id: String): List<Track> =
        get("/tracks/$id/similar")["similarTracks"].items.mapNotNull(::parseTrack)

    /** Треки по id (`POST /tracks`, порциями по 100), в том же порядке. */
    suspend fun tracks(ids: List<String>): List<Track> =
        ids.chunked(TRACKS_CHUNK).flatMap { chunk ->
            post("/tracks", listOf("track-ids" to chunk.joinToString(","))).items.mapNotNull(::parseTrack)
        }

    /** Новинки (`landing3/new-releases` → альбомы по id) — запасной вариант «Релизов». */
    suspend fun newReleases(limit: Int): List<Album> {
        val ids = get("/landing3/new-releases")["newReleases"].items.mapNotNull { it.idString }.take(limit)
        if (ids.isEmpty()) return emptyList()
        return post("/albums", listOf("album-ids" to ids.joinToString(","))).items.mapNotNull(::parseAlbum)
    }

    // region Поток

    /**
     * Без потерь: `get-file-info` с `quality=lossless` → FLAC без шифрования (`transports=raw`). Как на iPhone — только
     * FLAC в MP4 (`flac-mp4`): голый `flac` по сети плееры открывают плохо. Нет FLAC в MP4 (нет Плюса, трек не в
     * lossless) — null, дальше обычный mp3.
     */
    suspend fun losslessUrl(id: String): String? {
        val ts = nowSeconds().toString()
        val codecs = "flac-mp4,aac,he-aac,mp3"
        val transports = "raw"
        val sign = fileInfoSign(ts, id, "lossless", codecs, transports)
        val info = get(
            "/get-file-info",
            listOf("ts" to ts, "trackId" to id, "quality" to "lossless", "codecs" to codecs, "transports" to transports, "sign" to sign),
        )["downloadInfo"]
        if (isPreview(info) || info["codec"].string != "flac-mp4" || info["transport"].string == "encraw") return null
        return (info["url"].string ?: info["urls"][0].string)?.takeIf { it.isNotBlank() }
    }

    /**
     * download-info → лучший mp3 не выше `maxKbps` → XML → подписанная ссылка на CDN. `maxKbps` ≥ 1411 — сначала FLAC.
     * Играет A2; разбор и подпись перенесены сейчас.
     */
    suspend fun stream(id: String, maxKbps: Int): StreamSource {
        if (maxKbps >= LOSSLESS_KBPS) {
            val flac = try {
                losslessUrl(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null // как `try?` у Swift: не вышло с FLAC — берём mp3
            }
            if (flac != null) return StreamSource.File(flac, "FLAC")
        }
        val infos = get("/tracks/$id/download-info")
        val info = pickMp3(infos, maxKbps) ?: throw Unplayable(FallbackReason.Unavailable, "Яндекс Музыка: нет mp3 для этого трека")
        // Do not request any media metadata for a provider-declared preview.
        if (isPreview(info)) throw Unplayable(FallbackReason.Preview, "Яндекс Музыка: доступно только превью")
        val xmlUrl = info["downloadInfoUrl"].string ?: throw ServiceError("Яндекс Музыка: нет downloadInfoUrl")
        val xml = service { Http.data(Http.get(xmlUrl, headers = headers)) }.decodeToString()
        val link = signedLink(xml) ?: throw ServiceError("Яндекс Музыка: не разобрал ссылку на файл")
        return StreamSource.File(link, "MP3 ${info["bitrateInKbps"].int ?: 0}")
    }

    // endregion

    companion object {
        const val API = "https://api.music.yandex.net"
        const val NAME = "Яндекс Музыка"

        /** Соль подписи ссылки на mp3 (как в yandex-music-api). */
        const val SALT = "XGRlBW9FXlekgbPrRHuSiA"

        /** Ключ подписи `get-file-info` (как в yandex-music-api). */
        private const val SIGN_KEY = "p93jhgh689SBReK6ghtw62"

        /** «Без потерь» в настройке качества: FLAC, от 1411 кбит/с. */
        const val LOSSLESS_KBPS = 1411

        private const val MILLIS_IN_SECOND = 1000L
        private const val ARTIST_PAGE_SIZE = 100
        private const val TRACKS_CHUNK = 100
        private const val DATE_LENGTH = 10
        private const val COVER_SIZE = "400x400"

        /** Аккаунт из ответа `/account/status` (`result`): имя, uid и Плюс (`plus.hasPlus`, нет поля — null). */
        fun parseAccount(status: JsonElement): ServiceAccount {
            val account = status["account"]
            val uid = account["uid"].idString ?: throw ServiceError("Яндекс Музыка: токен не подошёл")
            return ServiceAccount(
                name = account["displayName"].string ?: account["login"].string,
                avatarUrl = null,
                uid = uid,
                premium = status["plus"]["hasPlus"].bool,
            )
        }

        /** Страница `/artists/{id}/tracks` → треки с датой выхода (альбом: `releaseDate` или год). */
        fun artistTracksPage(list: List<JsonElement>): List<ArtistTrack> = list.mapNotNull { json ->
            val track = parseTrack(json) ?: return@mapNotNull null
            val album = json["albums"][0]
            val released = album["releaseDate"].string?.take(DATE_LENGTH) ?: album["year"].int?.let { "$it-01-01" }
            ArtistTrack(track, released)
        }

        /** base64(HMAC-SHA256(ts + trackId + quality + codecs без запятых + transports)) без последнего символа. */
        fun fileInfoSign(ts: String, id: String, quality: String, codecs: String, transports: String): String {
            val message = ts + id + quality + codecs.replace(",", "") + transports
            val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(SIGN_KEY.toByteArray(Charsets.UTF_8), "HmacSHA256")) }
            return Base64.getEncoder().encodeToString(mac.doFinal(message.toByteArray(Charsets.UTF_8))).dropLast(1)
        }

        /** Вариант download-info — превью (отрывок), а не весь трек. */
        fun isPreview(info: JsonElement): Boolean = info["preview"].bool == true

        /**
         * Лучший mp3 не выше `maxKbps` (нет такого — самый лёгкий). Полный трек важнее превью: превью берётся, только
         * если ничего другого нет, чтобы сообщить Preview без загрузки.
         */
        fun pickMp3(infos: JsonElement, maxKbps: Int): JsonElement? {
            val all = infos.items.filter { it["codec"].string == "mp3" }
            val full = all.filter { !isPreview(it) }
            val mp3 = full.ifEmpty { all }
            fun kbps(info: JsonElement) = info["bitrateInKbps"].int ?: 0
            return mp3.filter { kbps(it) <= maxKbps }.maxByOrNull(::kbps) ?: mp3.minByOrNull(::kbps)
        }

        private fun tag(xml: String, name: String): String? {
            val open = xml.indexOf("<$name>").takeIf { it >= 0 } ?: return null
            val from = open + name.length + 2
            val close = xml.indexOf("</$name>", from).takeIf { it >= 0 } ?: return null
            return xml.substring(from, close)
        }

        /** `https://{host}/get-mp3/{md5(SALT + path[1:] + s)}/{ts}{path}`. */
        fun signedLink(xml: String): String? {
            val host = tag(xml, "host") ?: return null
            val path = tag(xml, "path") ?: return null
            val ts = tag(xml, "ts") ?: return null
            val s = tag(xml, "s") ?: return null
            if (path.isEmpty()) return null
            val digest = MessageDigest.getInstance("MD5").digest((SALT + path.drop(1) + s).toByteArray(Charsets.UTF_8))
            val sign = digest.joinToString("") { "%02x".format(it) }
            return "https://$host/get-mp3/$sign/$ts$path"
        }

        /** `avatars.yandex.net/…/%%` → `https://avatars.yandex.net/…/400x400`. */
        fun cover(uri: String): String = "https://" + uri.replace("%%", COVER_SIZE)

        /** Пробелы по краям, но не переводы строк — как `.whitespaces` у Swift. */
        private fun String.trimBlanks(): String =
            trim { it == '\t' || Character.getType(it) == Character.SPACE_SEPARATOR.toInt() }

        private fun joinNames(artists: List<ArtistRef>): String =
            artists.map { it.name.trimBlanks() }.filter { it.isNotEmpty() }.joinToString(", ")

        private fun artistRefs(json: JsonElement): List<ArtistRef> = json.items.mapNotNull { item ->
            val id = item["id"].idString ?: return@mapNotNull null
            val name = item["name"].string ?: return@mapNotNull null
            ArtistRef(ref = "yma:$id", name = name, avatarUrl = item["cover"]["uri"].string?.let(::cover))
        }

        fun parseArtist(json: JsonElement): Artist? {
            val id = json["id"].idString ?: return null
            val name = json["name"].string ?: return null
            return Artist(
                ref = "yma:$id",
                name = name,
                avatarUrl = (json["cover"]["uri"].string ?: json["ogImage"].string)?.let(::cover),
                followers = json["likesCount"].int,
                url = "https://music.yandex.ru/artist/$id",
            )
        }

        fun parseAlbum(json: JsonElement): Album? {
            val id = json["id"].idString ?: return null
            val title = json["title"].string ?: return null
            val artists = artistRefs(json["artists"])
            return Album(
                ref = "ymalb:$id",
                title = title,
                artist = joinNames(artists),
                artists = artists,
                coverUrl = (json["coverUri"].string ?: json["ogImage"].string)?.let(::cover),
                year = json["year"].int,
                released = json["releaseDate"].string?.takeIf { it.length >= DATE_LENGTH }?.take(DATE_LENGTH),
                trackCount = json["trackCount"].int ?: 0,
                url = "https://music.yandex.ru/album/$id",
            )
        }

        fun parsePlaylist(json: JsonElement): ServicePlaylist? {
            val uid = json["uid"].idString ?: json["owner"]["uid"].idString ?: return null
            val kind = json["kind"].idString ?: return null
            val title = json["title"].string ?: return null
            val picture = json["cover"]["uri"].string ?: json["cover"]["itemsUri"][0].string ?: json["ogImage"].string
            return ServicePlaylist(
                ref = "ympl:$uid:$kind",
                title = title,
                owner = json["owner"]["name"].string ?: json["owner"]["login"].string ?: "",
                coverUrl = picture?.let(::cover),
                trackCount = json["trackCount"].int ?: 0,
            )
        }

        fun parseTrack(json: JsonElement): Track? {
            val id = json["id"].idString ?: return null
            var title = json["title"].string ?: return null
            json["version"].string?.takeIf { it.isNotEmpty() }?.let { title += " ($it)" }
            val artists = artistRefs(json["artists"])
            val album = json["albums"][0]
            val albumId = album["id"].idString
            return Track(
                ref = "ym:$id",
                title = title,
                artist = joinNames(artists),
                artists = artists,
                album = albumId?.let { AlbumRef(ref = "ymalb:$it", title = album["title"].string ?: "") },
                durationMs = json["durationMs"].int ?: 0,
                coverUrl = (json["coverUri"].string ?: album["coverUri"].string)?.let(::cover),
                url = albumId?.let { "https://music.yandex.ru/album/$it/track/$id" } ?: "https://music.yandex.ru/track/$id",
                explicit = json["contentWarning"].string == "explicit",
                available = json["available"].bool ?: true,
                plays = null,
                tags = album["genre"].string?.takeIf { it.isNotEmpty() }?.lowercase(),
                loudness = json["r128"]["i"].number,
                releaseYear = (album["year"].int ?: album["releaseDate"].string?.take(4)?.toIntOrNull())?.takeIf { it in 1000..9999 },
            )
        }
    }
}
