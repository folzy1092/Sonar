package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServicePlaylist
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.int
import com.folzy.sonar.core.model.items
import com.folzy.sonar.core.model.array
import com.folzy.sonar.core.model.string
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlin.math.roundToLong

// Разбор ответов InnerTube YouTube Music (клиент WEB_REMIX) в модели Sonar — порт `ios/Sonar/Core/Providers/YouTubeParse.swift`
// (на ПК — `windows/src-tauri/src/providers/youtube/parse.rs`). **Менять во всех местах: iOS, Windows, Android.**
// Только чистые функции: на вход JSON ответа, на выход `Track` / `Album` / …; сеть — в `YouTube.kt`. Ответы глубоко вложены и
// меняют обёртки, поэтому нужные «рендереры» ищем рекурсивно по имени ключа. Ключи объекта обходим по алфавиту — как
// `serde_json` в Rust (BTreeMap) и `YTParse` на iPhone, чтобы все три платформы находили одно и то же.
// Формат ref: `yt:<videoId>`, `yta:<channelId>`, `ytalb:<browseId>`, `ytpl:<id>` / `ytpl:likes`. id из ответа проверяются по
// формату (`isVideoId`, `isBrowseId`): адрес собирается только из проверенного id, а трек с кривым id не берётся вовсе.

/** Что подставить треку, если в строке этого нет (на странице альбома у треков пусто). */
data class YtFallback(
    val artists: List<ArtistRef> = emptyList(),
    val album: AlbumRef? = null,
    val cover: String? = null,
)

/** Страница исполнителя: он сам, «Топ треков», альбомы и синглы, id плейлиста «все треки». */
data class YouTubeArtistPage(
    val artist: Artist,
    val top: List<Track>,
    val albums: List<Album>,
    /** Плейлист со всеми треками исполнителя (`OLAK5uy_…`, без `VL`) — для вкладки «Треки». */
    val allTracks: String?,
)

/** Плейлист: шапка, первые треки и токен продолжения. */
data class YouTubePlaylistPage(val playlist: ServicePlaylist, val tracks: List<Track>, val next: String?)

/** Продолжение списка: треки и токен следующей страницы. */
data class YouTubeContinuation(val tracks: List<Track>, val next: String?)

/** Аудиодорожка из ответа `player`. */
data class YtFormat(val itag: Int, val url: String, val mime: String, val bitrate: Int)

object YTParse {
    /** Сайт YouTube Music — для ссылок «Открыть в YouTube Music». */
    const val WEB = "https://music.youtube.com"

    /** Сторона обложки, до которой растягиваем картинки Google (самая крупная в ответах). */
    const val COVER_SIDE = 544

    /** «Понравившиеся» в browse — у нас это `ytpl:likes`. */
    const val LIKES_BROWSE_ID = "VLLM"

    /** AAC 256 — редко, только у части треков с YouTube Premium. */
    const val ITAG_AAC_256 = 141
    const val ITAG_AAC_128 = 140

    private const val DOT = " • "
    private const val EXPLICIT_BADGE = "MUSIC_EXPLICIT_BADGE"
    private const val GREY_OUT = "MUSIC_ITEM_RENDERER_DISPLAY_POLICY_GREY_OUT"
    private const val PAGE_ARTIST = "MUSIC_PAGE_TYPE_ARTIST"
    private const val PAGE_CHANNEL = "MUSIC_PAGE_TYPE_USER_CHANNEL"
    private const val PAGE_ALBUM = "MUSIC_PAGE_TYPE_ALBUM"
    private const val PAGE_PLAYLIST = "MUSIC_PAGE_TYPE_PLAYLIST"
    private const val MIN_YEAR = 1900
    private const val MAX_YEAR = 2100
    private const val YEAR_LENGTH = 4
    private const val MILLIS_IN_SECOND = 1000
    private const val SECONDS_IN_MINUTE = 60
    private const val BROWSE_ID_MAX = 128
    private const val STRIP_VL = 2
    private const val BYTES_IN_KBPS = 1000

    /** Первая часть строки, которая говорит о типе, а не об исполнителе. */
    private val typeWords = setOf("Песня", "Song", "Видео", "Video", "Трек", "Пісня", "Відео", "Episode")

    /** Слова, по которым часть строки — число треков. */
    private val countWords = listOf("трек", "track", "song", "песн", "пісн")

    private val videoIdPattern = Regex("^[A-Za-z0-9_-]{11}$")
    private val browseIdPattern = Regex("^[A-Za-z0-9_-]{1,$BROWSE_ID_MAX}$")
    private val sizePattern = Regex("=w\\d+-h\\d+")
    private val squarePattern = Regex("=s\\d+")
    private val nonDigits = Regex("[^0-9]+")

    // region Проверка id

    /** id видео YouTube — ровно 11 символов `[A-Za-z0-9_-]`. */
    fun isVideoId(id: String): Boolean = videoIdPattern.matches(id)

    /** id канала, альбома (`MPREb_…`), плейлиста: base64url без пробелов и слэшей, до 128 символов. */
    fun isBrowseId(id: String): Boolean = browseIdPattern.matches(id)

    // endregion

    // region Ссылки

    /** Ссылка на трек; кривой id — null (адрес из непроверенного id не собираем). */
    fun trackUrl(videoId: String): String? = if (isVideoId(videoId)) "$WEB/watch?v=$videoId" else null

    fun artistUrl(channelId: String): String? = if (isBrowseId(channelId)) "$WEB/channel/$channelId" else null

    fun albumUrl(browseId: String): String? = if (isBrowseId(browseId)) "$WEB/browse/$browseId" else null

    // endregion

    // region Общие помощники

    /** Текст поля: `runs` склеиваются, иначе `simpleText` или `content`. */
    fun text(v: JsonElement): String {
        v["runs"].array?.let { runs -> return runs.mapNotNull { it["text"].string }.joinToString("") }
        return v["simpleText"].string ?: v["content"].string ?: ""
    }

    /** Ключи по алфавиту (байты UTF-8, как BTreeMap). */
    private fun sortedPairs(obj: JsonObject): List<Pair<String, JsonElement>> =
        obj.keys.sorted().map { it to (obj[it] ?: JsonNull) }

    /** Все значения ключа на любой глубине, в порядке обхода. */
    fun findAll(v: JsonElement, key: String): List<JsonElement> = buildList { collect(v, key, this) }

    private fun collect(v: JsonElement, key: String, out: MutableList<JsonElement>) {
        when (v) {
            is JsonObject -> for ((k, child) in sortedPairs(v)) {
                if (k == key) out.add(child)
                collect(child, key, out)
            }
            is JsonArray -> for (child in v) collect(child, key, out)
            else -> Unit
        }
    }

    /** Ближайшее значение ключа: сначала на этом уровне, потом вглубь. */
    fun findFirst(v: JsonElement, key: String): JsonElement? {
        when (v) {
            is JsonObject -> {
                v[key]?.let { return it }
                for ((_, child) in sortedPairs(v)) findFirst(child, key)?.let { return it }
            }
            is JsonArray -> for (child in v) findFirst(child, key)?.let { return it }
            else -> Unit
        }
        return null
    }

    /** Самая крупная картинка из ближайшего `thumbnails`; картинки Google — до 544×544. */
    fun bestThumb(v: JsonElement): String? {
        val list = findFirst(v, "thumbnails")?.array?.takeIf { it.isNotEmpty() } ?: return null
        var best = list[0]
        for (thumb in list.drop(1)) {
            if ((thumb["width"].int ?: 0) >= (best["width"].int ?: 0)) best = thumb
        }
        val url = best["url"].string?.takeIf { it.isNotEmpty() } ?: return null
        return upscale(url)
    }

    /** `=w120-h120` → `=w544-h544`, `=s192` → `=s544` у картинок Google; превью `i.ytimg.com` — как есть. */
    fun upscale(url: String): String {
        if (!url.contains(".googleusercontent.com/") && !url.contains(".ggpht.com/")) return url
        return url
            .replaceFirst(sizePattern, "=w$COVER_SIDE-h$COVER_SIDE")
            .replaceFirst(squarePattern, "=s$COVER_SIDE")
    }

    /** «2:26» → 146 000 мс, «1:02:03» → 3 723 000 мс. */
    fun parseDuration(raw: String): Int? {
        val s = raw.trim()
        if (s.isEmpty() || !s.contains(":")) return null
        var total = 0L
        for (part in s.split(":")) {
            val n = part.trim().toIntOrNull()?.takeIf { it >= 0 } ?: return null
            total = total * SECONDS_IN_MINUTE + n
        }
        return (total * MILLIS_IN_SECOND).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private fun isAsciiDigit(c: Char) = c in '0'..'9'

    /** «1.2K plays» → 1200, «61,5 млн» → 61 500 000, «500 треков» → 500. */
    fun parseCount(raw: String): Int? {
        val s = raw.replace(' ', ' ')
        val start = s.indexOfFirst(::isAsciiDigit)
        if (start < 0) return null
        val rest = s.substring(start)
        val end = rest.indexOfFirst { !(isAsciiDigit(it) || it == '.' || it == ',') }.let { if (it < 0) rest.length else it }
        val num = rest.substring(0, end)
        val tail = rest.substring(end).dropWhile { it.isWhitespace() }.lowercase()
        val mult = when {
            tail.startsWith("млрд") || tail.startsWith("b") -> 1e9
            tail.startsWith("млн") || (tail.startsWith("m") && !tail.startsWith("min")) -> 1e6
            tail.startsWith("тыс") || tail.startsWith("k") -> 1e3
            else -> 1.0
        }
        val value: Double = if (mult > 1) {
            num.replace(',', '.').toDoubleOrNull()
        } else {
            num.filter { it != ',' && it != '.' }.toLongOrNull()?.toDouble()
        } ?: return null
        return (value * mult).roundToLong().coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
    }

    /** Последний год в строке («Сингл • 2015» → 2015). */
    fun lastYear(s: String): Int? = s.split(nonDigits)
        .filter { it.length == YEAR_LENGTH }
        .mapNotNull { it.toIntOrNull() }
        .lastOrNull { it in MIN_YEAR..MAX_YEAR }

    private fun pageType(run: JsonElement): String =
        run["navigationEndpoint"]["browseEndpoint"]["browseEndpointContextSupportedConfigs"]["browseEndpointContextMusicConfig"]["pageType"].string
            ?: ""

    private fun browseId(run: JsonElement): String? =
        run["navigationEndpoint"]["browseEndpoint"]["browseId"].string?.takeIf { it.isNotEmpty() }

    /** Части строки между « • ». */
    fun segments(runs: List<JsonElement>): List<List<JsonElement>> {
        val out = mutableListOf(mutableListOf<JsonElement>())
        for (run in runs) {
            if (run["text"].string == DOT) out.add(mutableListOf()) else out.last().add(run)
        }
        return out.filter { it.isNotEmpty() }
    }

    fun segText(seg: List<JsonElement>): String = seg.mapNotNull { it["text"].string }.joinToString("").trim()

    private fun flexRuns(item: JsonElement, col: Int): List<JsonElement> =
        item["flexColumns"][col]["musicResponsiveListItemFlexColumnRenderer"]["text"]["runs"].items

    private fun artistRef(run: JsonElement): ArtistRef? {
        val id = browseId(run) ?: return null
        val name = run["text"].string ?: return null
        return ArtistRef(ref = "yta:$id", name = name.trim())
    }

    private fun isArtistRun(run: JsonElement): Boolean {
        val kind = pageType(run)
        return kind == PAGE_ARTIST || kind == PAGE_CHANNEL
    }

    /** Исполнители из ссылок в строке (без повторов). */
    private fun artistsIn(runs: List<JsonElement>): List<ArtistRef> =
        runs.filter(::isArtistRun).mapNotNull(::artistRef).distinctBy { it.ref }

    private fun albumIn(runs: List<JsonElement>): AlbumRef? {
        val run = runs.firstOrNull { pageType(it) == PAGE_ALBUM } ?: return null
        val id = browseId(run) ?: return null
        val title = run["text"].string ?: return null
        return AlbumRef(ref = "ytalb:$id", title = title)
    }

    private fun hasExplicit(v: JsonElement): Boolean = findAll(v, "iconType").any { it.string == EXPLICIT_BADGE }

    private fun names(artists: List<ArtistRef>): String =
        artists.map { it.name.trim() }.filter { it.isNotEmpty() }.joinToString(", ")

    // endregion

    // region Треки

    /** Строка списка (`musicResponsiveListItemRenderer`) → трек. Не трек (артист, альбом) или кривой id — null. */
    fun track(item: JsonElement, fallback: YtFallback = YtFallback()): Track? {
        val col0 = flexRuns(item, 0)
        val videoId = item["playlistItemData"]["videoId"].string
            ?: col0.firstOrNull()?.get("navigationEndpoint")?.get("watchEndpoint")?.get("videoId")?.string
            ?: return null
        val url = trackUrl(videoId) ?: return null
        val title = col0.mapNotNull { it["text"].string }.joinToString("")
        val columns = item["flexColumns"].items.size
        val other = if (columns > 1) (1 until columns).flatMap { flexRuns(item, it) } else emptyList()
        val col1 = segments(flexRuns(item, 1))
        var artists = artistsIn(other)
        val first = col1.firstOrNull()?.let(::segText)?.takeUnless { it in typeWords }
        val firstText = first ?: if (col1.size > 1) segText(col1[1]) else null
        var artist = firstText?.takeIf { parseDuration(it) == null } ?: ""
        if (artists.isEmpty() && artist.isEmpty()) artists = fallback.artists
        if (artist.isEmpty()) artist = names(artists)
        val fixed = text(item["fixedColumns"][0]["musicResponsiveListItemFixedColumnRenderer"]["text"])
        val duration = parseDuration(fixed) ?: col1.reversed().firstNotNullOfOrNull { parseDuration(segText(it)) } ?: 0
        val plays = flexRuns(item, 2).firstOrNull()?.get("text")?.string?.let(::parseCount)
        return Track(
            ref = "yt:$videoId",
            title = title,
            artist = artist,
            artists = artists,
            album = albumIn(other) ?: fallback.album,
            durationMs = duration,
            coverUrl = bestThumb(item["thumbnail"]) ?: fallback.cover,
            url = url,
            explicit = hasExplicit(item),
            available = item["musicItemRendererDisplayPolicy"].string != GREY_OUT,
            plays = plays,
            tags = null,
        )
    }

    /** Трек очереди «Похожие» (`playlistPanelVideoRenderer`). */
    fun trackOfPanel(p: JsonElement): Track? {
        val videoId = p["videoId"].string ?: return null
        val url = trackUrl(videoId) ?: return null
        val byline = p["longBylineText"]["runs"].items
        val artists = artistsIn(byline)
        val first = segments(byline).firstOrNull()?.let(::segText) ?: ""
        return Track(
            ref = "yt:$videoId",
            title = text(p["title"]),
            artist = first.ifEmpty { names(artists) },
            artists = artists,
            album = albumIn(byline),
            durationMs = parseDuration(text(p["lengthText"])) ?: 0,
            coverUrl = bestThumb(p["thumbnail"]),
            url = url,
            explicit = hasExplicit(p),
            available = true,
        )
    }

    fun tracks(v: JsonElement, fallback: YtFallback = YtFallback()): List<Track> =
        findAll(v, "musicResponsiveListItemRenderer").mapNotNull { track(it, fallback) }

    /** Токен следующей страницы списка. */
    fun continuation(v: JsonElement): String? =
        findFirst(v, "continuationCommand")?.get("token")?.string
            ?: findFirst(v, "nextContinuationData")?.get("continuation")?.string

    /** Похожие треки (`next` с `RDAMVM<id>`), без самого трека. */
    fun nextTracks(v: JsonElement, seed: String): List<Track> =
        findAll(v, "playlistPanelVideoRenderer").mapNotNull(::trackOfPanel).filter { it.ref != "yt:$seed" }

    /** Продолжение списка: треки и токен следующей страницы. */
    fun continuationPage(v: JsonElement): YouTubeContinuation = YouTubeContinuation(tracks(v), continuation(v))

    // endregion

    // region Поиск

    private fun itemBrowse(item: JsonElement): Pair<String, String>? {
        val endpoint = item["navigationEndpoint"]["browseEndpoint"]
        val id = endpoint["browseId"].string ?: return null
        val kind = endpoint["browseEndpointContextSupportedConfigs"]["browseEndpointContextMusicConfig"]["pageType"].string ?: ""
        return id to kind
    }

    private fun listItems(v: JsonElement): List<JsonElement> = findAll(v, "musicResponsiveListItemRenderer")

    fun searchTracks(v: JsonElement): List<Track> = tracks(v)

    fun searchArtists(v: JsonElement): List<Artist> = listItems(v).mapNotNull { item ->
        val (id, kind) = itemBrowse(item) ?: return@mapNotNull null
        if (!(kind == PAGE_ARTIST || id.startsWith("UC")) || !isBrowseId(id)) return@mapNotNull null
        Artist(ref = "yta:$id", name = segText(flexRuns(item, 0)), avatarUrl = bestThumb(item["thumbnail"]), url = artistUrl(id))
    }

    fun searchAlbums(v: JsonElement): List<Album> = listItems(v).mapNotNull { item ->
        val (id, kind) = itemBrowse(item) ?: return@mapNotNull null
        if (kind != PAGE_ALBUM || !isBrowseId(id)) return@mapNotNull null
        val col1 = segments(flexRuns(item, 1))
        val artists = artistsIn(flexRuns(item, 1))
        // «Сингл • Lil Peep • 2015»: исполнители — вторая часть
        val second = if (col1.size > 1) segText(col1[1]) else null
        val artist = second?.takeIf { lastYear(it) == null } ?: names(artists)
        Album(
            ref = "ytalb:$id",
            title = segText(flexRuns(item, 0)),
            artist = artist,
            artists = artists,
            coverUrl = bestThumb(item["thumbnail"]),
            year = col1.lastOrNull()?.let { lastYear(segText(it)) },
            trackCount = 0,
            url = albumUrl(id),
        )
    }

    /** Число треков из строки вида «500 треков» / «12 songs». */
    fun trackCount(segments: List<String>): Int? = segments
        .firstOrNull { s -> countWords.any { s.lowercase().contains(it) } }
        ?.let(::parseCount)

    fun stripVL(id: String): String = if (id.startsWith("VL")) id.substring(STRIP_VL) else id

    fun searchPlaylists(v: JsonElement): List<ServicePlaylist> = listItems(v).mapNotNull { item ->
        val (id, kind) = itemBrowse(item) ?: return@mapNotNull null
        if (kind != PAGE_PLAYLIST || id == LIKES_BROWSE_ID || !isBrowseId(stripVL(id))) return@mapNotNull null
        val col1 = segments(flexRuns(item, 1)).map(::segText)
        ServicePlaylist(
            ref = "ytpl:${stripVL(id)}",
            title = segText(flexRuns(item, 0)),
            owner = col1.firstOrNull() ?: "",
            coverUrl = bestThumb(item["thumbnail"]),
            trackCount = trackCount(col1) ?: 0,
        )
    }

    // endregion

    // region Страницы

    fun artistPage(v: JsonElement, channelId: String): YouTubeArtistPage {
        val headers = v["header"] as? JsonObject
        val header = headers?.let { sortedPairs(it).firstOrNull()?.second }
            ?: throw ServiceError("YouTube Music: исполнитель не найден")
        val name = text(header["title"])
        val me = ArtistRef(ref = "yta:$channelId", name = name)
        val avatar = bestThumb(v["microformat"]) ?: bestThumb(header["thumbnail"])
        val shelf = findFirst(v, "musicShelfRenderer")
        val top = shelf?.let { tracks(it["contents"], YtFallback(artists = listOf(me))) } ?: emptyList()
        val allTracks = shelf?.let {
            it["bottomEndpoint"]["browseEndpoint"]["browseId"].string
                ?: it["title"]["runs"][0]["navigationEndpoint"]["browseEndpoint"]["browseId"].string
        }?.let(::stripVL)?.takeIf(::isBrowseId)
        val albums = mutableListOf<Album>()
        for (item in findAll(v, "musicTwoRowItemRenderer")) {
            val album = albumOfTwoRow(item, me) ?: continue
            if (albums.none { it.ref == album.ref }) albums.add(album)
        }
        val artist = Artist(ref = me.ref, name = name, avatarUrl = avatar, url = artistUrl(channelId))
        return YouTubeArtistPage(artist, top, albums, allTracks)
    }

    private fun albumOfTwoRow(item: JsonElement, me: ArtistRef): Album? {
        val run = item["title"]["runs"][0]
        if (pageType(run) != PAGE_ALBUM) return null
        val id = browseId(run)?.takeIf(::isBrowseId) ?: return null
        val title = run["text"].string ?: return null
        return Album(
            ref = "ytalb:$id",
            title = title,
            artist = me.name,
            artists = listOf(me),
            coverUrl = bestThumb(item["thumbnailRenderer"]),
            year = lastYear(text(item["subtitle"])),
            trackCount = 0,
            url = albumUrl(id),
        )
    }

    private fun header(v: JsonElement): JsonElement? =
        findFirst(v, "musicResponsiveHeaderRenderer") ?: findFirst(v, "musicDetailHeaderRenderer")

    fun albumPage(v: JsonElement, browseId: String): AlbumPage {
        val h = header(v) ?: throw ServiceError("YouTube Music: альбом не найден")
        val title = text(h["title"])
        val artists = artistsIn(h["straplineTextOne"]["runs"].items)
        val strap = text(h["straplineTextOne"])
        val cover = bestThumb(h["thumbnail"])
        val fallback = YtFallback(artists = artists, album = AlbumRef(ref = "ytalb:$browseId", title = title), cover = cover)
        val list = findAll(v, "musicShelfRenderer").flatMap { tracks(it["contents"], fallback) }
        val album = Album(
            ref = "ytalb:$browseId",
            title = title,
            artist = strap.ifEmpty { names(artists) },
            artists = artists,
            coverUrl = cover,
            year = lastYear(text(h["subtitle"])),
            trackCount = list.size,
            url = albumUrl(browseId),
        )
        return AlbumPage(album, list)
    }

    /** Плейлист: шапка, первые треки и токен продолжения. */
    fun playlistPage(v: JsonElement, listId: String): YouTubePlaylistPage {
        val shelf = findFirst(v, "musicPlaylistShelfRenderer") ?: findFirst(v, "musicShelfRenderer")
        val found = header(v)
        if (found == null && shelf == null) throw ServiceError("YouTube Music: плейлист не найден")
        val h = found ?: JsonNull
        val list = shelf?.let { tracks(it["contents"]) } ?: emptyList()
        val token = shelf?.let { continuation(it["contents"]) }
        val owner = h["facepile"]["avatarStackViewModel"]["text"]["content"].string ?: text(h["straplineTextOne"])
        val second = segments(h["secondSubtitle"]["runs"].items).map(::segText)
        val playlist = ServicePlaylist(
            ref = "ytpl:$listId",
            title = text(h["title"]),
            owner = owner,
            coverUrl = bestThumb(h["thumbnail"]) ?: list.firstOrNull()?.coverUrl,
            trackCount = trackCount(second) ?: list.size,
        )
        return YouTubePlaylistPage(playlist, list, token)
    }

    /** Плейлисты библиотеки (`FEmusic_liked_playlists`) без «Понравившихся» — те идут первой строкой. */
    fun libraryPlaylists(v: JsonElement): List<ServicePlaylist> {
        val out = mutableListOf<ServicePlaylist>()
        for (item in findAll(v, "musicTwoRowItemRenderer")) {
            val id = item["navigationEndpoint"]["browseEndpoint"]["browseId"].string ?: continue
            if (!id.startsWith("VL") || id == LIKES_BROWSE_ID || !isBrowseId(stripVL(id))) continue
            val runs = item["subtitle"]["runs"].items
            val owner = runs.firstOrNull(::isArtistRun)?.get("text")?.string ?: ""
            val playlist = ServicePlaylist(
                ref = "ytpl:${stripVL(id)}",
                title = text(item["title"]),
                owner = owner,
                coverUrl = bestThumb(item["thumbnailRenderer"]),
                trackCount = trackCount(segments(runs).map(::segText)) ?: 0,
            )
            if (out.none { it.ref == playlist.ref }) out.add(playlist)
        }
        return out
    }

    // endregion

    // region Аккаунт

    /** `account/account_menu` → имя и аватар. Нет шапки аккаунта — cookie не подошёл. */
    fun account(v: JsonElement): ServiceAccount {
        val h = findFirst(v, "activeAccountHeaderRenderer")
            ?: throw ServiceError("YouTube Music: cookie не подошёл или устарел — войди заново")
        val name = text(h["accountName"])
        return ServiceAccount(name = name.ifEmpty { null }, avatarUrl = bestThumb(h["accountPhoto"]), uid = null, premium = premium(v))
    }

    /** YouTube Premium по служебным параметрам ответа (`has_unlimited_entitlement`). Не сказано — null. */
    fun premium(v: JsonElement): Boolean? {
        for (service in v["responseContext"]["serviceTrackingParams"].items) {
            for (param in service["params"].items) {
                if (param["key"].string != "has_unlimited_entitlement") continue
                val value = param["value"].string
                return value == "True" || value == "true"
            }
        }
        return null
    }

    // endregion

    // region Поток

    /** Аудио с прямой ссылкой. Трек не играется — ошибка с причиной от YouTube. */
    fun playerFormats(v: JsonElement): List<YtFormat> {
        val status = v["playabilityStatus"]["status"].string ?: "UNKNOWN"
        if (status != "OK") {
            val reason = v["playabilityStatus"]["reason"].string ?: status
            throw ServiceError("YouTube Music: трек не играется ($reason)")
        }
        val formats = v["streamingData"]["adaptiveFormats"].items.mapNotNull { f ->
            val mime = f["mimeType"].string?.takeIf { it.startsWith("audio/") } ?: return@mapNotNull null
            val itag = f["itag"].int ?: return@mapNotNull null
            // ссылка на аудио — только https: чужой адрес из ответа плееру не отдаём
            val url = f["url"].string?.takeIf { it.startsWith("https://") } ?: return@mapNotNull null
            YtFormat(itag = itag, url = url, mime = mime, bitrate = f["bitrate"].int ?: 0)
        }
        if (formats.isEmpty()) throw ServiceError("YouTube Music: у трека нет аудио с прямой ссылкой")
        return formats
    }

    /**
     * ExoPlayer, как и AVPlayer, Opus в WebM у нас не берёт (паритет с iPhone), поэтому только AAC: «Высокое» — 256, если есть,
     * иначе 128; «Обычное» — 128. Нет нужной — самая плотная из AAC (`audio/mp4`).
     */
    fun pickFormat(formats: List<YtFormat>, high: Boolean): YtFormat? {
        val order = if (high) listOf(ITAG_AAC_256, ITAG_AAC_128) else listOf(ITAG_AAC_128)
        for (itag in order) formats.firstOrNull { it.itag == itag }?.let { return it }
        return formats.filter { it.mime.startsWith("audio/mp4") }.maxByOrNull { it.bitrate }
    }

    /** Плашка качества в плеере. */
    fun qualityLabel(f: YtFormat): String = when (f.itag) {
        ITAG_AAC_256 -> "AAC 256"
        ITAG_AAC_128 -> "AAC 128"
        else -> "AAC ${f.bitrate / BYTES_IN_KBPS}"
    }

    // endregion
}
