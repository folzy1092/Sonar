package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServicePlaylist
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.model.at
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.int
import com.folzy.sonar.core.model.isObject
import com.folzy.sonar.core.model.items
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.net.Http
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// Внутренний GraphQL веб-плеера Spotify («Pathfinder») — порт `ios/Sonar/Core/Providers/SpotifyGQL.swift` и
// `windows/src-tauri/src/providers/spotify_gql.rs`. **Менять во всех местах: iOS, Windows, Android.** С декабря 2025 открытый
// Web API на токен веб-плеера отвечает 429 на всё подряд, а сам веб-плеер ходит сюда. Запросы «сохранённые»: имя операции +
// sha256. Хэши вшиты (проверены 2026-11-24); устаревший сервер отвергает HTTP 412 — тогда `SpotifyHashes.refresh` вынимает
// свежие из скрипта веб-плеера. Разбор ответов — чистые функции, без сети.

object SpotifyGQL {
    const val ENDPOINT = "https://api-partner.spotify.com/pathfinder/v2/query"
    const val WEB_PLAYER = "https://open.spotify.com/"

    /** Строк на страницу. */
    const val PAGE = 50

    /** id Spotify — 22 символа base62. Адреса и URI собираем только из таких. */
    private val ID_PATTERN = Regex("^[0-9A-Za-z]{22}$")

    /**
     * Операция: имя в запросе, вшитый хэш (из `web-player.e2037ec6.js` и его кусков, проверен 2026-11-24) и ленивый кусок
     * веб-плеера, где лежит операция.
     */
    enum class Op(val operationName: String, val builtin: String, val chunk: String? = null) {
        Profile("profileAttributes", "08ffb4730af3746e04a8301396f20875dbbce10c75243803091a9274eacc8ac0"),
        Account("accountAttributes", "be4ce359daee01463ddb8e77536220e108e3d28105e12199f244d7a5954e9d14"),
        SearchTracks("searchTracks", "b02683192a98dde7966b5e6655a79eeb62713eab703eda9902c932818dd52751", "xpui-routes-search"),
        SearchDesktop("searchDesktop", "eef7cc54888d91bdd6802623477873caa3948ae173a0c34fd86827b267e94c03", "xpui-routes-search"),
        LibraryTracks("fetchLibraryTracks", "087278b20b743578a6262c2b0b4bcd20d879c503cc359a2285baf083ef944240"),
        LibraryV3("libraryV3", "390c78e5b951029bad359785e69b07b536a509c581cbcd0aded5e5067f187455"),
        Playlist("fetchPlaylist", "21ea11a6ac75a5f3e01fd365d29c18e0a4a8b7dc09f89bbb5d73910190c6acaf"),
        ArtistOverview("queryArtistOverview", "eafb1620d783ece118e72fbfede2b0064483e029d3c1aafafa1c2de0e25a89e7"),
        Discography("queryArtistDiscographyAll", "5e07d323febb57b4a56a42abbf781490e58764aa45feb6e3dc0591564fc56599", "xpui-routes-artist"),
        Album("getAlbum", "0b6ce3511e1b02e4a40fa95440f992acbe85080eb308af9194322d708fc1914f"),
        /** Отдельный трек (ссылка `open.spotify.com/track/ID`); операция лежит в основном скрипте (`web-player.630c22ed.js`, проверен 2026-12-14). */
        Track("getTrack", "e7b1bf4e95cb3d733d48b442f93006e9712fd504e8b88d7a82e6e3bac9306a6b"),
    }

    /** Тело POST-запроса. */
    fun body(op: Op, hash: String, variables: JsonObject): JsonObject = buildJsonObject {
        put("variables", variables)
        put("operationName", op.operationName)
        put(
            "extensions",
            buildJsonObject { put("persistedQuery", buildJsonObject { put("version", 1); put("sha256Hash", hash) }) },
        )
    }

    // Хэши из скрипта веб-плеера

    private val scriptRegex = Regex("""https://open\.spotifycdn\.com/cdn/build/web-player/[A-Za-z0-9_~.\-]+\.js""")
    private val opRegex = Regex(""""([A-Za-z0-9_]+)",\s*"(?:query|mutation)",\s*"([0-9a-f]{64})"""")
    private val chunkRegex = Regex("""\(\{([^}]*)\}\)\[e\]\|\|e\)\+"\."\+\(\{([^}]*)\}\)\[e\]\+"\.js"""")
    private val pairRegex = Regex("""(\d+):"([^"]+)"""")

    /** Адреса скриптов веб-плеера на странице (без повторов, по порядку). */
    fun scriptUrls(html: String): List<String> = scriptRegex.findAll(html).map { it.value }.distinct().toList()

    /** Пары «операция → хэш» из скрипта. */
    fun scan(js: String): Map<String, String> =
        buildMap { opRegex.findAll(js).forEach { put(it.groupValues[1], it.groupValues[2]) } }

    /** Адрес ленивого куска `name` по карте webpack в основном скрипте. */
    fun chunkUrl(mainUrl: String, mainJs: String, name: String): String? {
        val caps = chunkRegex.find(mainJs)?.groupValues ?: return null
        val slash = mainUrl.lastIndexOf('/')
        if (slash < 0) return null
        // при повторе id остаётся первое значение (как `uniquingKeysWith: { a, _ in a }` на iPhone)
        fun pairs(text: String): Map<String, String> =
            buildMap { pairRegex.findAll(text).forEach { putIfAbsent(it.groupValues[1], it.groupValues[2]) } }
        val id = pairs(caps[1]).entries.firstOrNull { it.value == name }?.key ?: return null
        val hash = pairs(caps[2])[id] ?: return null
        return "${mainUrl.substring(0, slash + 1)}$name.$hash.js"
    }

    // Разбор ответов

    /** `ID` — 22 символа base62 (валидно для адреса и URI). */
    fun isId(id: String): Boolean = ID_PATTERN.matches(id)

    /** `spotify:track:ID` → `ID` (только нужного вида и только настоящий id). */
    fun id(uri: String?, kind: String): String? {
        val prefix = "spotify:$kind:"
        if (uri == null || !uri.startsWith(prefix)) return null
        return uri.removePrefix(prefix).takeIf { isId(it) }
    }

    private fun webUrl(kind: String, id: String) = "https://open.spotify.com/$kind/$id"

    /** Самая крупная картинка; без размеров — последняя (Spotify кладёт 640 в конец). */
    fun bestSource(sources: JsonElement): String? =
        sources.items.withIndex()
            .mapNotNull { (index, s) -> s["url"].string?.let { Triple(s["width"].int ?: 0, index, it) } }
            .maxWithOrNull(compareBy({ it.first }, { it.second }))?.third

    private fun artistRefs(v: JsonElement): List<ArtistRef> = v.at("artists", "items").items.mapNotNull { a ->
        val id = id(a["uri"].string, "artist") ?: return@mapNotNull null
        val name = a.at("profile", "name").string ?: return@mapNotNull null
        ArtistRef(ref = "spa:$id", name = name)
    }

    private fun joined(artists: List<ArtistRef>): String =
        artists.map { it.name.trim() }.filter { it.isNotEmpty() }.joinToString(", ")

    private fun isType(v: JsonElement, name: String): Boolean = v["__typename"].string?.let { it == name } ?: true

    /** Альбом снаружи — у треков альбома своего `albumOfTrack` нет. */
    class AlbumCtx(album: Album) {
        val album: AlbumRef = AlbumRef(album.ref, album.title)
        val cover: String? = album.coverUrl
    }

    /** Трек из `Track`; не трек (эпизод, «не найдено») — null. */
    fun track(v: JsonElement, outer: AlbumCtx? = null): Track? {
        if (!isType(v, "Track")) return null
        val id = id(v["uri"].string, "track") ?: return null
        val title = v["name"].string ?: return null
        val artists = artistRefs(v)
        val alb = v["albumOfTrack"]
        val own = id(alb["uri"].string, "album")?.let { AlbumRef("spalb:$it", alb["name"].string.orEmpty()) }
        val album = own ?: outer?.album
        val cover = if (own != null) bestSource(alb.at("coverArt", "sources")) else outer?.cover
        return Track(
            ref = "sp:$id", title = title, artist = joined(artists), artists = artists, album = album,
            durationMs = v.at("duration", "totalMilliseconds").int ?: 0, coverUrl = cover, url = webUrl("track", id),
            explicit = v.at("contentRating", "label").string == "EXPLICIT",
            // играет через резервный сервис — для очереди трек доступен
            available = true, plays = null, tags = null,
        )
    }

    /**
     * Отдельный трек (`getTrack`): `trackUnion`. Исполнители тут — `firstArtist.items` + `otherArtists.items`, а не
     * `artists.items`, как в поиске: если `artists.items` есть, берём его, иначе склеиваем и отдаём в [track].
     * **Менять в обоих местах:** ПК `spotify_gql.rs` `track_union`, iPhone `SpotifyGQL.swift`.
     */
    fun trackUnion(data: JsonElement): Track? {
        val union: JsonElement = data["trackUnion"]
        // Без `as?`/`is JsonObject` до обращений по пути: иначе union приводится к Map и `[key]` уходит в `Map.get`.
        if (!union.isObject) return null
        if (union.at("artists", "items") is JsonArray) return track(union)
        val items = listOf("firstArtist", "otherArtists").flatMap { key -> union.at(key, "items").items }
        val artists = buildJsonObject { put("items", JsonArray(items)) }
        return track(JsonObject((union as JsonObject) + ("artists" to artists)))
    }

    /** Год и полная дата из `date` (`year` или `isoString` с точностью `DAY`). */
    private fun dates(v: JsonElement): Pair<Int?, String?> {
        val iso = v["isoString"].string
        val year = v["year"].int ?: iso?.take(YEAR_LENGTH)?.toIntOrNull()
        val day = if (v["precision"].string == "DAY") iso?.take(DAY_LENGTH) else null
        return year to day
    }

    fun album(v: JsonElement): Album? {
        if (!isType(v, "Album")) return null
        val id = id(v["uri"].string, "album") ?: return null
        val title = v["name"].string ?: return null
        val artists = artistRefs(v)
        val (year, released) = dates(v["date"])
        return Album(
            ref = "spalb:$id", title = title, artist = joined(artists), artists = artists,
            coverUrl = bestSource(v.at("coverArt", "sources")), year = year, released = released,
            trackCount = v.at("tracks", "totalCount").int ?: v.at("tracksV2", "totalCount").int ?: 0, url = webUrl("album", id),
            kind = releaseKind(v["type"].string),
        )
    }

    /** Тип релиза Spotify (`ALBUM` / `SINGLE` / `EP` / `COMPILATION`) → `album` / `single` / `ep` / `compilation`; чужое — `null`.
     *  Менять в обоих местах: ПК `spotify_gql.rs` (`release_kind`), iPhone `SpotifyGQL.swift` (`releaseKind`). */
    private fun releaseKind(type: String?): String? = when (type) {
        "ALBUM" -> "album"
        "SINGLE" -> "single"
        "EP" -> "ep"
        "COMPILATION" -> "compilation"
        else -> null
    }

    fun artist(v: JsonElement): Artist? {
        if (!isType(v, "Artist")) return null
        val id = id(v["uri"].string, "artist") ?: return null
        val name = v.at("profile", "name").string ?: return null
        return Artist(
            ref = "spa:$id", name = name, avatarUrl = bestSource(v.at("visuals", "avatarImage", "sources")),
            followers = v.at("stats", "followers").int, url = webUrl("artist", id),
            listeners = v.at("stats", "monthlyListeners").int,
        )
    }

    fun playlist(v: JsonElement): ServicePlaylist? {
        if (!isType(v, "Playlist")) return null
        val id = id(v["uri"].string, "playlist") ?: return null
        val title = v["name"].string ?: return null
        val owner = v.at("ownerV2", "data")
        return ServicePlaylist(
            ref = "sppl:$id", title = title, owner = owner["name"].string ?: owner["username"].string ?: "",
            coverUrl = v.at("images", "items").items.firstNotNullOfOrNull { bestSource(it["sources"]) },
            trackCount = v.at("content", "totalCount").int ?: 0,
        )
    }

    /** Профиль + подписка (подписка не пришла — «не знаем»). */
    fun account(profile: JsonElement, account: JsonElement?): ServiceAccount {
        val p = profile.at("me", "profile")
        return ServiceAccount(
            name = p["name"].string ?: p["username"].string,
            avatarUrl = bestSource(p.at("avatar", "sources")),
            uid = p["username"].string,
            premium = account?.at("me", "account", "product")?.string?.let { it.lowercase() == "premium" },
        )
    }

    /** Страница: строки, сколько элементов было, всего. */
    class Page<T>(val rows: List<T>, val seen: Int, val total: Int?)

    private fun page(v: JsonElement): Pair<List<JsonElement>, Int?> = v["items"].items to v["totalCount"].int

    fun searchTracks(data: JsonElement): List<Track> =
        page(data.at("searchV2", "tracksV2")).first.mapNotNull { track(it.at("item", "data")) }

    class SearchMore(val artists: List<Artist>, val albums: List<Album>, val playlists: List<ServicePlaylist>)

    fun searchMore(data: JsonElement): SearchMore {
        val s = data["searchV2"]
        return SearchMore(
            artists = page(s["artists"]).first.mapNotNull { artist(it["data"]) },
            albums = page(s["albumsV2"]).first.mapNotNull { album(it["data"]) },
            playlists = page(s["playlists"]).first.mapNotNull { playlist(it["data"]) },
        )
    }

    fun libraryTracks(data: JsonElement): Page<Track> {
        val (items, total) = page(data.at("me", "library", "tracks"))
        return Page(items.mapNotNull { track(it.at("track", "data")) }, items.size, total)
    }

    fun libraryPlaylists(data: JsonElement): Page<ServicePlaylist> {
        val (items, total) = page(data.at("me", "libraryV3"))
        val lists = items.filter { it.at("item", "__typename").string == "PlaylistResponseWrapper" }
            .mapNotNull { playlist(it.at("item", "data")) }
        return Page(lists, items.size, total)
    }

    class PlaylistPage(val head: ServicePlaylist?, val page: Page<Track>)

    fun playlistPage(data: JsonElement): PlaylistPage {
        val p = data["playlistV2"]
        val (items, total) = page(p["content"])
        return PlaylistPage(playlist(p), Page(items.mapNotNull { track(it.at("itemV2", "data")) }, items.size, total))
    }

    class ArtistOverview(val artist: Artist, val top: List<Track>)

    fun artistOverview(data: JsonElement): ArtistOverview? {
        val a = data["artistUnion"]
        val head = artist(a) ?: return null
        return ArtistOverview(head, page(a.at("discography", "topTracks")).first.mapNotNull { track(it["track"]) })
    }

    /** Дискография (`all`); сборники мимо (как раньше `include_groups=album,single`). */
    fun discography(data: JsonElement, by: ArtistRef?): Page<Album> {
        val (groups, total) = page(data.at("artistUnion", "discography", "all"))
        val albums = groups.flatMap { page(it["releases"]).first }
            .filter { it["type"].string != "COMPILATION" }
            .mapNotNull { release ->
                val found = album(release) ?: return@mapNotNull null
                if (found.artists.isEmpty() && by != null) found.copy(artists = listOf(by), artist = by.name) else found
            }
        return Page(albums, groups.size, total)
    }

    class AlbumResult(val album: Album, val page: Page<Track>)

    fun albumPage(data: JsonElement): AlbumResult? {
        val u = data["albumUnion"]
        val head = album(u) ?: return null
        val ctx = AlbumCtx(head)
        val (items, total) = page(u["tracksV2"])
        return AlbumResult(head, Page(items.mapNotNull { track(it["track"], ctx) }, items.size, total))
    }

    /** Ответ → `data`; ошибки без данных — понятным текстом. */
    fun data(v: JsonElement): JsonElement {
        val data = v["data"]
        if (data.isObject) return data
        if (v.at("errors", 0, "message").string?.contains("not authorized") == true) throw ServiceError(Spotify.SP_DC_BAD)
        throw ServiceError(Spotify.BAD_REPLY)
    }

    private const val YEAR_LENGTH = 4
    private const val DAY_LENGTH = 10
}

/**
 * Текущие хэши операций (как `HASHES` в Rust): вшитые, пока веб-плеер не дал свежие. Один набор на приложение
 * ([shared]); тесты берут свой с адресом MockWebServer.
 */
class SpotifyHashes(
    private val webPlayerUrl: String = SpotifyGQL.WEB_PLAYER,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val map = HashMap<SpotifyGQL.Op, String>()
    private var scannedAt: Long? = null

    fun hash(op: SpotifyGQL.Op): String = synchronized(lock) { map[op] } ?: op.builtin

    /** Принять найденные хэши (чужие операции мимо); true — что-то сменилось. */
    fun adopt(found: Map<String, String>): Boolean = synchronized(lock) {
        var changed = false
        for (op in SpotifyGQL.Op.entries) {
            val fresh = found[op.operationName] ?: continue
            if ((map[op] ?: op.builtin) != fresh) {
                map[op] = fresh
                changed = true
            }
        }
        changed
    }

    /** Скачать веб-плеер и вынуть свежие хэши (не чаще `RESCAN_EVERY_MS`). true — хэш `op` сменился. */
    suspend fun refresh(op: SpotifyGQL.Op): Boolean {
        val before = hash(op)
        val now = nowMs()
        synchronized(lock) {
            scannedAt?.let { if (now - it < RESCAN_EVERY_MS) return false }
            scannedAt = now
        }
        val found = try {
            scanWebPlayer()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return false
        }
        adopt(found)
        return hash(op) != before
    }

    private suspend fun text(url: String): String =
        Http.data(Http.get(url, headers = mapOf("User-Agent" to Http.DESKTOP_AGENT))).decodeToString()

    private suspend fun scanWebPlayer(): Map<String, String> {
        val html = text(webPlayerUrl)
        val found = HashMap<String, String>()
        var main: Pair<String, String>? = null
        for (url in SpotifyGQL.scriptUrls(html)) {
            val js = text(url)
            found.putAll(SpotifyGQL.scan(js))
            if (url.contains("/web-player.")) main = url to js
        }
        val (mainUrl, mainJs) = main ?: return found
        val chunks = SpotifyGQL.Op.entries.mapNotNull { it.chunk }.distinct()
        for (name in chunks) {
            val url = SpotifyGQL.chunkUrl(mainUrl, mainJs, name) ?: continue
            found.putAll(SpotifyGQL.scan(text(url)))
        }
        return found
    }

    companion object {
        /** Перечитывать веб-плеер не чаще (скрипт ~5 МБ). */
        const val RESCAN_EVERY_MS = 10 * 60_000L

        val shared: SpotifyHashes by lazy { SpotifyHashes() }
    }
}
